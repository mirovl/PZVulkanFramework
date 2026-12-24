// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;
import zombie.core.SpriteRenderer;
import zombie.core.Styles.AlphaOp;
import zombie.core.Styles.Style;
import zombie.core.Styles.TransparentStyle;
import zombie.core.opengl.GLStateRenderThread;
import zombie.core.skinnedmodel.model.IsoObjectModelDrawer;
import zombie.core.textures.TextureDraw;
import zombie.debug.DebugOptions;
import zombie.iso.fboRenderChunk.FBORenderChunk;
import zombie.iso.fboRenderChunk.FBORenderChunkManager;

public final class OwnedChunks {
  private static final boolean ENABLED = ChunkSettings.load();
  private static final boolean SCENE_ENABLED = ChunkSettings.loadScene();
  private static ChunkRaster raster;
  private static ChunkScene scene;
  private static Ticket armed;
  private static FBORenderChunk owner;
  private static Thread thread;
  private static boolean failed;
  private static boolean closed;
  private static long accepted;
  private static long fallbacks;
  private static long skipped;
  private static long quads;
  private static long prepareNs;
  private static long copyNs;
  private static long attemptNs;
  private static long cold;
  private static long busy;
  private static long unsupported;
  private static String detail;
  private static String device;
  private static final Set<String> reasons;
  static final int DEFERRED_LIMIT = 8;
  static final int FULL_FRAME_DEFERRED_LIMIT = 64;
  static final long DEFERRED_GEOMETRY_LIMIT = 16L * 1024 * 1024,
      DEFERRED_JOB_LIMIT = 4L * 1024 * 1024;
  static final LinkedHashMap<Object, DeferredSnapshot> deferred = new LinkedHashMap<>();
  static long deferredBytes,
      deferredCaptured,
      deferredSubmitted,
      deferredCompleted,
      deferredPublished,
      deferredStale,
      deferredRejected,
      deferredEvicted,
      deferredPending,
      deferredBusy,
      deferredPumpAttempts,
      deferredUnsafe,
      deferredPeakBytes;
  private static boolean deferredPumping;
  private static ResidentChunkRaster residentRaster;
  private static Ticket mixedTicket;
  private static MixedChunkCapture mixed;
  private static long mixedQueued, mixedPublished, mixedRejected;
  private static final Set<String> mixedReasons = new HashSet<>();

  record DeferredSource(
      zombie.core.textures.TextureID owner,
      PzUiAdapter.Source source,
      ChunkAssets.Stamp stamp,
      long epoch) {}

  static final class DeferredSnapshot implements AutoCloseable {
    final Object owner;
    final ChunkStore.Identity identity;
    final int index;
    final long geometryBytes;
    final TileFrame frame;
    final List<DeferredSource> sources;
    final ChunkFingerprint fingerprint;
    final ChunkRaster origin;
    final List<ChunkModelReplay.Draw> models;
    boolean closed;
    ChunkRaster.Slot submittedSlot;
    ResidentChunkRaster.Slot residentSlot;
    ChunkStore.Entry target;
    long slotUse;
    int cpuFirstSourceUses;

    DeferredSnapshot(
        Object owner,
        ChunkStore.Identity identity,
        int index,
        TileFrame frame,
        long geometryBytes,
        List<DeferredSource> sources,
        List<ChunkModelReplay.Draw> models) {
      this.owner = owner;
      this.identity = identity;
      this.index = index;
      this.frame = frame;
      this.geometryBytes = geometryBytes;
      this.sources = List.copyOf(sources);
      this.origin = raster;
      this.fingerprint = new ChunkFingerprint(frame);
      this.models = List.copyOf(models);
    }

    boolean current(Object owner, ChunkStore.Identity identity, int index) {
      if (closed || owner != this.owner || index != this.index || !this.identity.same(identity))
        return false;
      for (var entry : sources) {
        var s = entry.source;
        var id = entry.owner;
        if (!id.isReady()
            || s.texture.getTextureId() != id
            || id.getID() != entry.stamp.glId()
            || s.w != entry.stamp.w()
            || s.h != entry.stamp.h()
            || s.linear != entry.stamp.linear()
            || s.repeat != entry.stamp.repeat()
            || s.revision() != entry.stamp.revision()
            || entry.epoch != 0 && !DirectAssetSources.current(id, entry.epoch)) return false;
      }
      for (var draw : models) {
        var model = draw.snapshot();
        var id = model.texture;
        if (model.selectedTexture.getTextureId() != id
            || id.getID() != model.sampling.id()
            || !id.isReady()
            || WorldMipAtlas.revision(id) != model.textureRevision
            || DirectAssetSources.currentEpoch(id) != model.textureEpoch) return false;
      }
      return true;
    }

    public void close() {
      if (closed) return;
      closed = true;
      if (target != null) {
        target.refs--;
        target = null;
      }
      frame.close();
    }
  }

  /** Exact CPU geometry only; no frame/source GL calls or source pixel copy. */
  static DeferredSnapshot captureDeferred(
      Object owner, ChunkStore.Identity identity, int index, TileFrame source) {
    return captureDeferredInternal(owner, identity, index, source, List.of(), 0);
  }

  private static DeferredSnapshot captureDeferredInternal(
      Object owner,
      ChunkStore.Identity identity,
      int index,
      TileFrame source,
      List<ChunkModelReplay.Draw> models,
      long modelBytes) {
    if (!WorldSpriteDepth.typedEnabled()) return null;
    if (owner == null
        || identity == null
        || source == null
        || source.draws.isEmpty()
        || source.textures.size() > 2048
        || source.width != identity.w()
        || source.height != identity.h())
      throw new IllegalArgumentException("Deferred chunk snapshot identity");
    int n = source.vertices.remaining();
    long geometry = ((n + 215L) / 216) * 216 + 64L * source.draws.size() + modelBytes;
    if (source.vertices.position() != 0
        || n < 1
        || n % 36 != 0
        || source.draws.size() > 12000
        || geometry > DEFERRED_JOB_LIMIT)
      throw new IllegalArgumentException("Deferred chunk geometry budget");
    var metadata = new ArrayList<DeferredSource>();
    long sourceBytes = 0;
    for (var entry : source.textures.entrySet()) {
      if (!(entry.getKey() instanceof zombie.core.textures.TextureID id)
          || !(entry.getValue() instanceof PzUiAdapter.Source s)
          || s.texture.getTextureId() != id
          || !id.isReady()
          || id.getID() <= 0
          || s.dynamic()
          || s.w < 1
          || s.h < 1
          || s.w > ChunkAssets.BATCH / 4 / s.h)
        throw new IllegalArgumentException("Deferred chunk source identity");
      long count = 4L * s.w * s.h;
      sourceBytes += count;
      if (sourceBytes > ChunkAssets.BUDGET - 4096)
        throw new IllegalArgumentException("Deferred chunk source budget");
      var copy = new PzUiAdapter.Source(s.texture);
      copy.w = s.w;
      copy.h = s.h;
      copy.linear = s.linear;
      copy.repeat = s.repeat;
      var stamp = new ChunkAssets.Stamp(s.w, s.h, s.linear, s.repeat, s.revision(), id.getID());
      metadata.add(new DeferredSource(id, copy, stamp, DirectAssetSources.currentEpoch(id)));
    }
    var copy = new TileFrame(source.width, source.height, (n + 215) / 216);
    try {
      copy.vertices.put(source.vertices.duplicate()).flip();
      for (var draw : source.draws) {
        if (draw.first() < 0
            || draw.count() < 0
            || (long) draw.first() + draw.count() > n / 36
            || draw.matrix() == null
            || draw.matrix().length != 16)
          throw new IllegalArgumentException("Deferred chunk draw range");
        copy.draws.add(
            new TileFrame.Draw(
                draw.first(),
                draw.count(),
                draw.texture(),
                draw.depth(),
                draw.mask(),
                draw.state(),
                draw.shader(),
                draw.z(),
                draw.from(),
                draw.to(),
                draw.matrix().clone()));
      }
      for (var entry : metadata) copy.textures.put(entry.owner, entry.source);
      return new DeferredSnapshot(owner, identity, index, copy, geometry, metadata, models);
    } catch (Throwable error) {
      copy.close();
      throw error;
    }
  }

  static boolean rememberDeferred(
      Object owner, ChunkStore.Identity identity, int index, TileFrame frame) {
    return enqueueDeferred(owner, identity, index, frame, List.of(), 0);
  }

  private static boolean enqueueDeferred(
      Object owner,
      ChunkStore.Identity identity,
      int index,
      TileFrame frame,
      List<ChunkModelReplay.Draw> models,
      long modelBytes) {
    if (!WorldSpriteDepth.typedEnabled()) return false;
    // A cold world can record dozens of distinct chunks before the atlas is
    // ready. Full-frame composition depends on the resulting resident cache.
    int limit = deferredLimit();
    long incoming =
        frame == null
            ? DEFERRED_JOB_LIMIT + 1
            : ((frame.vertices.remaining() + 215L) / 216) * 216
                + 64L * frame.draws.size()
                + modelBytes;
    var prior = deferred.get(owner);
    long retained = deferredBytes - (prior == null ? 0 : prior.geometryBytes);
    if ((prior == null && deferred.size() >= limit)
        || incoming > DEFERRED_JOB_LIMIT
        || retained + incoming > DEFERRED_GEOMETRY_LIMIT) {
      deferredRejected++;
      return false;
    }
    // A same-owner native replacement supersedes the old generation before
    // allocating its replacement, so even temporary retained geometry stays bounded.
    discardDeferred(owner);
    DeferredSnapshot job;
    try {
      job =
          models.isEmpty()
              ? captureDeferred(owner, identity, index, frame)
              : captureDeferredInternal(owner, identity, index, frame, models, modelBytes);
    } catch (IllegalArgumentException | UnsupportedOperationException error) {
      deferredRejected++;
      return false;
    }
    if (job == null) return false;
    if (deferred.size() >= limit || deferredBytes + job.geometryBytes > DEFERRED_GEOMETRY_LIMIT) {
      job.close();
      deferredRejected++;
      return false;
    }
    deferred.put(owner, job);
    deferredBytes += job.geometryBytes;
    deferredPeakBytes = Math.max(deferredPeakBytes, deferredBytes);
    deferredCaptured++;
    return true;
  }

  private static void discardDeferred(Object owner) {
    var old = deferred.remove(owner);
    if (old != null) {
      deferredBytes -= old.geometryBytes;
      old.close();
    }
  }

  /**
   * Every native begin, including incremental !clear/ticket-null updates, revokes a queued
   * generation before it can mutate the unchanged FBO identity.
   */
  static void invalidateDeferred(Object owner) {
    discardDeferred(owner);
  }

  static void clearDeferred() {
    for (var job : deferred.values()) job.close();
    deferred.clear();
    deferredBytes = 0;
  }

  private static int deferredLimit() {
    return FullFrameMode.enabled() ? FULL_FRAME_DEFERRED_LIMIT : DEFERRED_LIMIT;
  }

  static String deferredStats() {
    return "deferredChunkCaptured="
        + deferredCaptured
        + " deferredChunkSubmitted="
        + deferredSubmitted
        + " deferredChunkCompleted="
        + deferredCompleted
        + " deferredChunkPublished="
        + deferredPublished
        + " deferredChunkStale="
        + deferredStale
        + " deferredChunkRejected="
        + deferredRejected
        + " deferredChunkEvicted="
        + deferredEvicted
        + " deferredChunkPending="
        + deferredPending
        + " deferredChunkBusy="
        + deferredBusy
        + " deferredChunkPumpAttempts="
        + deferredPumpAttempts
        + " deferredChunkUnsafe="
        + deferredUnsafe
        + " deferredChunkJobs="
        + deferred.size()
        + " deferredChunkGeometryBytes="
        + deferredBytes
        + " deferredChunkPeakGeometryBytes="
        + deferredPeakBytes
        + " deferredChunkJobLimit="
        + deferredLimit()
        + " deferredChunkGeometryLimit="
        + DEFERRED_GEOMETRY_LIMIT
        + " deferredChunkSingleJobLimit="
        + DEFERRED_JOB_LIMIT
        + " mixedChunkQueued="
        + mixedQueued
        + " mixedChunkPublished="
        + mixedPublished
        + " mixedChunkRejected="
        + mixedRejected
        + " residentChunkEnabled="
        + ResidentChunkRaster.enabled()
        + " residentChunkSubmissions="
        + (residentRaster == null ? 0 : residentRaster.submissions)
        + " residentChunkCompletions="
        + (residentRaster == null ? 0 : residentRaster.completions)
        + " residentChunkPublishes="
        + (residentRaster == null ? 0 : residentRaster.publishes)
        + " residentChunkSlots="
        + (residentRaster == null ? 0 : residentRaster.slots.size())
        + " residentChunkSlotLimit="
        + ResidentChunkRaster.LIMIT
        + " residentChunkVertexBytes="
        + (residentRaster == null ? 0 : residentRaster.vertexBytes)
        + " residentChunkPeakVertexBytes="
        + (residentRaster == null ? 0 : residentRaster.peakVertexBytes)
        + " residentChunkVertexBudget="
        + ResidentChunkRaster.VERTEX_BUDGET
        + " residentChunkAvoidedExportBytes="
        + (residentRaster == null ? 0 : residentRaster.avoidedExportBytes)
        + " "
        + CpuFirstDeferredSources.stats();
  }

  private static void closeResidentAfterIdle() {
    // The existing raster.close has just proven device idle and released its
    // own reference. The resident owner keeps that same device alive here.
    if (residentRaster != null) {
      residentRaster.closeAfterIdle();
      residentRaster = null;
    }
  }

  private static ChunkStore.Identity deferredIdentity(FBORenderChunk chunk) {
    if (!chunk.isInit || chunk.tex == null || chunk.depth == null) return null;
    return new ChunkStore.Identity(
        chunk.chunk,
        chunk.getRenderLevels(),
        chunk.tex,
        chunk.depth,
        chunk.tex.getID(),
        chunk.depth.getID(),
        chunk.w,
        chunk.h,
        DebugOptions.instance.fboRenderChunk.mipMaps.getValue() && !chunk.highRes);
  }

  private static void rotateDeferred(DeferredSnapshot job) {
    deferred.remove(job.owner);
    deferred.put(job.owner, job);
  }

  /** One bounded render-owner attempt. Native texture cache remains untouched. */
  static void pumpDeferred() {
    if (deferredPumping
        || deferred.isEmpty()
        || raster != null && Thread.currentThread() != raster.context.owner) return;
    if (!WorldSpriteDepth.typedEnabled() || closed || failed) {
      clearDeferred();
      return;
    }
    if (owner != null
        || armed != null
        || ActorBatchSession.busy
        || OwnedWorldSession.busy
        || FBORenderChunkManager.instance.renderThreadCurrent != null) {
      deferredUnsafe++;
      return;
    }
    deferredPumping = true;
    deferredPumpAttempts++;
    try {
      if (!ensureRaster() || Thread.currentThread() != raster.context.owner) return;
      ActorBatchSession.boundary("deferred native chunk source admission");
      var job = deferred.values().iterator().next();
      if (!(job.owner instanceof FBORenderChunk chunk)
          || job.origin != raster && (job.origin != null || job.models.isEmpty())) {
        deferredStale++;
        discardDeferred(job.owner);
        return;
      }
      var identity = deferredIdentity(chunk);
      boolean hasModels = !job.models.isEmpty();
      if (hasModels && !mixedEnabled()) {
        discardDeferred(chunk);
        return;
      }
      if (job.submittedSlot != null || job.residentSlot != null) {
        // Reuse of this slot is itself proof that its previous fence was
        // observed complete by ChunkRaster.acquire; the job separately pins its target.
        boolean pending =
            job.residentSlot != null
                ? job.residentSlot.lastUse == job.slotUse && !job.residentSlot.ready()
                : job.submittedSlot.lastUse == job.slotUse && !job.submittedSlot.ready();
        if (pending) {
          deferredBusy++;
          rotateDeferred(job);
          return;
        }
        deferredCompleted++;
        CpuFirstDeferredSources.completed(job.cpuFirstSourceUses);
        if (job.current(chunk, identity, chunk.index)
            && job.fingerprint.same(new ChunkFingerprint(job.frame))
            && raster.store.entries.get(chunk) == job.target
            && job.target.identity.same(identity)) {
          if (hasModels) publishMixed(job.target, job.fingerprint, job.models.size());
          else {
            job.target.fingerprint = job.fingerprint;
            job.target.valid = true;
          }
          deferredPublished++;
          if (job.residentSlot != null) residentRaster.publishes++;
          CpuFirstDeferredSources.published(job.cpuFirstSourceUses);
        } else {
          if (raster.store.entries.get(chunk) == job.target) raster.store.invalidate(chunk);
          deferredStale++;
        }
        discardDeferred(chunk);
        return;
      }
      if (!job.current(chunk, identity, chunk.index)) {
        deferredStale++;
        discardDeferred(chunk);
        return;
      }
      if (!hasModels && raster.store.reuse(chunk, identity, job.fingerprint)) {
        discardDeferred(chunk);
        return;
      }
      if (ResidentChunkRaster.enabled()) {
        if (hasModels && !prepareMixedSources(job)) {
          deferredPending++;
          rotateDeferred(job);
          return;
        }
        var lease =
            CpuFirstDeferredSources.enabled()
                ? raster.assets.requestDeferredSources(job.frame)
                : raster.assets.request(job.frame);
        if (lease == null) {
          deferredPending++;
          rotateDeferred(job);
          return;
        }
        ResidentChunkRaster.Slot slot;
        try {
          if (residentRaster == null) residentRaster = new ResidentChunkRaster(raster);
          if (residentRaster.source != raster)
            throw new IllegalArgumentException("Resident chunk producer owner changed");
          slot = residentRaster.acquire(job.frame.width, job.frame.height);
        } catch (Throwable error) {
          lease.close();
          throw error;
        }
        if (slot == null) {
          lease.close();
          deferredBusy++;
          rotateDeferred(job);
          return;
        }
        ChunkStore.Entry entry;
        try {
          entry = raster.store.acquire(chunk, identity, slot.gpu.renderPass());
        } catch (Throwable error) {
          lease.close();
          throw error;
        }
        if (entry == null) {
          lease.close();
          deferredBusy++;
          rotateDeferred(job);
          return;
        }
        if (!job.current(chunk, deferredIdentity(chunk), chunk.index)) {
          lease.close();
          deferredStale++;
          discardDeferred(chunk);
          return;
        }
        int cpuFirstSources;
        SceneFrame models = null;
        try {
          if (hasModels) {
            if (!pinMixedSources(job, lease)) {
              lease.close();
              deferredPending++;
              rotateDeferred(job);
              return;
            }
            models = ChunkModelReplay.prepare(job.frame, job.models, lease);
            if (models == null) {
              lease.close();
              deferredPending++;
              rotateDeferred(job);
              return;
            }
          }
          cpuFirstSources =
              CpuFirstDeferredSources.enabled()
                  ? CpuFirstDeferredSources.residentLease(lease, job.frame)
                  : 0;
          slot.prepare(job.frame, entry, lease);
        } catch (RuntimeException error) {
          if (models != null) models.close();
          lease.close();
          if (hasModels)
            throw new UnsupportedOperationException("model prepare: " + error.getMessage(), error);
          throw error;
        }
        if (models == null) slot.submit(job.frame);
        else
          try (var modelFrame = models) {
            slot.submitMixed(job.frame, modelFrame, ChunkModelReplay.spans(job.models));
          } catch (IllegalArgumentException error) {
            if (slot.inFlight) throw error;
            throw new UnsupportedOperationException(
                "model raster validation: " + error.getMessage(), error);
          }
        entry.refs++;
        job.target = entry;
        job.residentSlot = slot;
        job.slotUse = slot.lastUse;
        job.cpuFirstSourceUses = cpuFirstSources;
        CpuFirstDeferredSources.submitted(cpuFirstSources);
        deferredSubmitted++;
        rotateDeferred(job);
        return;
      }
      var slot = raster.acquire(job.frame.width, job.frame.height);
      if (slot == null) {
        deferredBusy++;
        rotateDeferred(job);
        return;
      }
      var lease = raster.assets.request(job.frame);
      if (lease == null) {
        deferredPending++;
        rotateDeferred(job);
        return;
      }
      ChunkStore.Entry entry;
      try {
        entry = raster.store.acquire(chunk, identity, slot.gpu.renderPass);
      } catch (Throwable error) {
        lease.close();
        throw error;
      }
      if (entry == null) {
        lease.close();
        deferredBusy++;
        rotateDeferred(job);
        return;
      }
      if (!job.current(chunk, deferredIdentity(chunk), chunk.index)) {
        lease.close();
        deferredStale++;
        discardDeferred(chunk);
        return;
      }
      slot.prepare(job.frame, entry, lease);
      slot.submit(job.frame);
      slot.consumed();
      // Return the existing export-buffer ownership without output.apply.
      // Only the private Vulkan entry is built; native GL already rendered.
      entry.refs++;
      job.target = entry;
      job.submittedSlot = slot;
      job.slotUse = slot.lastUse;
      deferredSubmitted++;
      rotateDeferred(job);
    } catch (UnsupportedOperationException error) {
      deferredRejected++;
      if (!deferred.isEmpty()) {
        var rejected = deferred.values().iterator().next();
        if (!rejected.models.isEmpty())
          mixedReject((FBORenderChunk) rejected.owner, error.getMessage());
        discardDeferred(rejected.owner);
      }
    } catch (Throwable error) {
      failed = true;
      clearDeferred();
      reason("deferred chunk producer disabled: " + error);
      error.printStackTrace();
    } finally {
      deferredPumping = false;
    }
  }

  static void publishMixed(ChunkStore.Entry entry, ChunkFingerprint fingerprint, int models) {
    entry.mixedModels = models;
    entry.fingerprint = fingerprint;
    entry.valid = true;
    mixedPublished++;
  }

  private static boolean prepareMixedSources(DeferredSnapshot job) {
    if (!raster.context.device.getCapabilities().VK_EXT_depth_clip_control)
      throw new UnsupportedOperationException("native clip depth control unavailable");
    for (var draw : job.models) {
      var model = draw.snapshot();
      if (!ChunkModelReplay.ready(model)) return false;
      try {
        if (model.sampling.levels() > 1
            && raster.assets.requestMips(model.texture, model.sampling) == null) return false;
      } catch (IllegalArgumentException error) {
        throw new UnsupportedOperationException("model source: " + error.getMessage(), error);
      }
    }
    return true;
  }

  private static boolean pinMixedSources(DeferredSnapshot job, ChunkAssets.Lease lease) {
    for (var draw : job.models) {
      var model = draw.snapshot();
      if (model.sampling.levels() == 1) continue;
      var ready = raster.assets.readyMips(model.texture, model.sampling);
      if (ready == null) return false;
      lease.pinModel(model.texture, ready);
    }
    return true;
  }

  private static boolean ensureRaster() {
    if (raster != null) return true;
    var shared = ModelInterop.sharedContext();
    if (shared == null
        || shared.owner != Thread.currentThread()
        || !WorldPresenter.sharedDeviceCreationAllowed()) return false;
    var context = ModelInterop.acquireShared();
    try {
      raster = new ChunkRaster(context, true);
    } catch (Throwable error) {
      context.close();
      throw error;
    }
    device = context.name;
    return true;
  }

  private static boolean mixedEnabled() {
    return FullFrameMode.enabled()
        && ResidentChunkRaster.enabled()
        && !"false".equalsIgnoreCase(System.getProperty("pz.vulkan.mixedModelChunks"));
  }

  private static void mixedReject(FBORenderChunk chunk, String why) {
    mixedRejected++;
    String coordinates =
        chunk == null || chunk.chunk == null ? "unknown" : chunk.chunk.wx + "," + chunk.chunk.wy;
    String message = "mixed chunk " + coordinates + ": " + why;
    if (mixedReasons.size() < 32 && mixedReasons.add(message)) MenuBridge.log(message);
  }

  private static void startMixed(Ticket ticket) {
    if (mixedTicket != ticket) return;
    var chunk = FBORenderChunkManager.instance.renderThreadCurrent;
    if (chunk == null || chunk.index != ticket.index) return;
    try {
      var identity = deferredIdentity(chunk);
      if (identity == null
          || identity.w() < 1
          || identity.h() < 1
          || (long) identity.w() * identity.h() > 0x200000L)
        throw new UnsupportedOperationException("mixed chunk dimensions");
      mixed = new MixedChunkCapture(chunk, identity, ticket.quads, ticket.models);
    } catch (RuntimeException error) {
      mixedReject(chunk, error.getMessage());
    }
  }

  private static void captureMixedTiles(Ticket ticket, int first, int end) {
    if (mixedTicket == ticket && mixed != null) mixed.tiles(ticket.source, first, end);
  }

  private static void finishMixed(Ticket ticket) {
    if (mixedTicket != ticket) return;
    try {
      if (mixed == null) return;
      var chunk = mixed.chunk;
      if (!mixed.complete()
          || FBORenderChunkManager.instance.renderThreadCurrent != null
          || !mixed.identity.same(deferredIdentity(chunk))) {
        mixedReject(
            chunk,
            mixed.rejection != null ? mixed.rejection : "mixed chunk incomplete or replaced");
        return;
      }
      for (var draw : mixed.models) {
        var model = draw.snapshot();
        var source = new PzUiAdapter.Source(model.selectedTexture);
        source.w = model.sampling.width();
        source.h = model.sampling.height();
        source.linear = model.sampling.magLinear();
        source.repeat = model.sampling.repeat();
        var old = mixed.tiles.textures.putIfAbsent(model.texture, source);
        if (old != null && !ChunkAssets.Stamp.of(old).equals(ChunkAssets.Stamp.of(source))) {
          mixedReject(chunk, "mixed chunk model and tile texture metadata differ");
          return;
        }
      }
      for (var source : mixed.tiles.textures.values()) ChunkAssets.Stamp.of(source);
      mixed.tiles.vertices.flip();
      if (enqueueDeferred(
          chunk, mixed.identity, chunk.index, mixed.tiles, mixed.models, mixed.modelBytes)) {
        mixedQueued++;
        if (mixedQueued <= 8 || mixedQueued % 200 == 0)
          MenuBridge.log(
              "mixed chunk queued owner="
                  + chunk.chunk.wx
                  + ","
                  + chunk.chunk.wy
                  + " models="
                  + mixed.models.size()
                  + " tiles="
                  + mixed.tiles.draws.size()
                  + " modelMipLevels="
                  + mixed.models.get(0).snapshot().sampling.levels());
      } else mixedReject(chunk, "deferred geometry or source budget");
    } catch (RuntimeException error) {
      mixedReject(mixed == null ? null : mixed.chunk, error.getMessage());
    } finally {
      end();
    }
  }

  public static boolean enabled() {
    return ENABLED && TileBridge.mode() == 3 && !WorldPresenter.targetTilesRequested();
  }

  static TileBridge.Batch instrument(TextureDraw[] sprites, Style[] styles, int count) {
    int start;
    if (closed || failed) {
      return null;
    }
    ArrayList<TextureDraw> commands = null;
    ArrayList<Style> outputStyles = null;
    int copiedThrough = 0;
    for (start = 0; start < count; ++start) {
      int cursor;
      int stop;
      if (sprites[start].type != TextureDraw.Type.FBORenderChunkStart || sprites[start].b == 0)
        continue;
      for (stop = start + 1;
          stop < count
              && sprites[stop].type != TextureDraw.Type.FBORenderChunkEnd
              && sprites[stop].type != TextureDraw.Type.FBORenderChunkStart;
          ++stop) {}
      if (stop == count || sprites[stop].type != TextureDraw.Type.FBORenderChunkEnd) continue;
      int drawCount = 0;
      boolean compatible = true;
      String rejection = null;
      var models = new ArrayList<IsoObjectModelDrawer>();
      for (cursor = start + 1; cursor < stop; ++cursor) {
        if (sprites[cursor].type == TextureDraw.Type.glDraw) {
          ++drawCount;
          if (styles[cursor] instanceof TransparentStyle
              && styles[cursor].getAlphaOp() == AlphaOp.KEEP) continue;
          compatible = false;
          rejection =
              "style " + (styles[cursor] == null ? "null" : styles[cursor].getClass().getName());
          break;
        }
        if (TileBridge.safe(sprites[cursor])) continue;
        var draw = sprites[cursor];
        if (draw.type == TextureDraw.Type.DrawModel
            && draw.drawer instanceof IsoObjectModelDrawer model
            && mixedEnabled()
            && models.size() < MixedChunkCapture.MAX_MODELS) {
          models.add(model);
          continue;
        }
        compatible = false;
        var command = sprites[cursor];
        rejection =
            "command "
                + command.type
                + (command.drawer == null ? "" : "/" + command.drawer.getClass().getName());
        break;
      }
      if (!compatible || drawCount == 0 || drawCount > 12000 || stop - start > 65536) {
        ++unsupported;
        if (FullFrameMode.requested() && reasons.size() < 32) {
          int index = sprites[start].a;
          var chunk =
              SpriteRenderer.instance.getRenderingState().cachedRenderChunkIndexMap.get(index);
          String coordinates =
              chunk == null || chunk.chunk == null
                  ? ""
                  : " wx=" + chunk.chunk.wx + " wy=" + chunk.chunk.wy;
          reason(
              "chunk prefilter "
                  + (rejection != null ? rejection : drawCount == 0 ? "empty" : "size")
                  + " index="
                  + index
                  + coordinates);
        }
        continue;
      }
      if (commands == null) {
        commands = new ArrayList<TextureDraw>(count + 8);
        outputStyles = new ArrayList<Style>(count + 8);
      }
      for (cursor = copiedThrough; cursor < start; ++cursor) {
        commands.add(sprites[cursor]);
        outputStyles.add(styles[cursor]);
      }
      Ticket ticket =
          new Ticket(
              sprites,
              start + 1,
              stop,
              sprites[start].a,
              TileBridge.mode(),
              drawCount,
              List.copyOf(models));
      commands.add(TileBridge.callback(() -> OwnedChunks.arm(ticket)));
      outputStyles.add(TransparentStyle.instance);
      for (int i = start; i <= stop; ++i) {
        if (!models.isEmpty()
            && sprites[i].type == TextureDraw.Type.glDraw
            && sprites[i - 1].type != TextureDraw.Type.glDraw) {
          int first = i, last = i + 1;
          while (last < stop && sprites[last].type == TextureDraw.Type.glDraw) last++;
          int end = last;
          commands.add(TileBridge.callback(() -> captureMixedTiles(ticket, first, end)));
          outputStyles.add(TransparentStyle.instance);
        }
        commands.add(sprites[i]);
        outputStyles.add(styles[i]);
        if (i == start && !models.isEmpty()) {
          commands.add(TileBridge.callback(() -> startMixed(ticket)));
          outputStyles.add(TransparentStyle.instance);
        }
      }
      commands.add(
          TileBridge.callback(models.isEmpty() ? OwnedChunks::end : () -> finishMixed(ticket)));
      outputStyles.add(TransparentStyle.instance);
      copiedThrough = stop + 1;
      start = stop;
    }
    if (commands == null) {
      return OwnedChunks.instrumentScene(sprites, styles, count, null);
    }
    for (start = copiedThrough; start < count; ++start) {
      commands.add(sprites[start]);
      outputStyles.add(styles[start]);
    }
    TileBridge.Batch batch =
        new TileBridge.Batch(
            (TextureDraw[]) commands.toArray(TextureDraw[]::new),
            (Style[]) outputStyles.toArray(Style[]::new),
            commands.size());
    return OwnedChunks.instrumentScene(batch.sprites(), batch.styles(), batch.count(), batch);
  }

  private static TileBridge.Batch instrumentScene(
      TextureDraw[] sprites, Style[] styles, int count, TileBridge.Batch batch) {
    TileBridge.Batch processed;
    pumpDeferred();
    if (raster == null || !SCENE_ENABLED) {
      return batch;
    }
    if (scene == null) {
      scene = new ChunkScene(raster);
    }
    return (processed = scene.instrument(sprites, styles, count)) == null ? batch : processed;
  }

  private static void arm(Ticket ticket) {
    OwnedChunks.end();
    armed = ticket;
    thread = Thread.currentThread();
  }

  public static boolean begin(FBORenderChunk chunk, boolean compatible) {
    Ticket ticket = armed;
    armed = null;
    owner = null;
    if (WorldSpriteDepth.typedEnabled()) invalidateDeferred(chunk);
    if (!OwnedChunks.enabled()
        || closed
        || failed
        || ticket == null
        || !compatible
        || chunk.index != ticket.index
        || ticket.mode != TileBridge.mode()
        || thread != Thread.currentThread()) {
      if (raster != null) {
        OwnedChunks.raster.store.invalidate(chunk);
      }
      return false;
    }
    if (!ticket.models.isEmpty()) {
      if (raster != null) raster.store.invalidate(chunk);
      if (mixedEnabled()) mixedTicket = ticket;
      return false;
    }
    long started = System.nanoTime();
    try {
      if ((long) chunk.w * chunk.h > 0x200000L) {
        fallbacks++;
        unsupported++;
        reason("chunk dimensions");
        return false;
      }
      if (ModelInterop.sharedContext() == null || !WorldPresenter.sharedDeviceCreationAllowed()) {
        fallbacks++;
        return false;
      }
      if (!chunk.isInit) chunk.init();
      GLStateRenderThread.DepthFunc.restore();
      GLStateRenderThread.DepthMask.restore();
      GLStateRenderThread.DepthTest.restore();
      try (TileFrame tileFrame = new TileFrame(chunk.w, chunk.h, ticket.last - ticket.first)) {
        ChunkStore.Identity key;
        ChunkFingerprint fingerprint;
        try {
          var target = chunk.fbo;
          boolean knownTarget =
              target != null
                  && target.getTexture() == chunk.tex
                  && target.getDepthTexture() == chunk.depth;
          var commands =
              knownTarget
                  ? new PzTileCommands(
                      tileFrame, target.getBufferId(), chunk.tex.getID(), chunk.depth.getID())
                  : new PzTileCommands(tileFrame);
          commands.capture(tileFrame, ticket.source, ticket.first, ticket.last);
          tileFrame.vertices.flip();
          if (raster == null) {

            ModelInterop shared = ModelInterop.acquireShared();
            try {
              raster = new ChunkRaster(shared, true);
            } catch (Throwable error) {
              shared.close();
              throw error;
            }
            device = shared.name;
          }
          key =
              new ChunkStore.Identity(
                  chunk.chunk,
                  chunk.getRenderLevels(),
                  chunk.tex,
                  chunk.depth,
                  chunk.tex.getID(),
                  chunk.depth.getID(),
                  chunk.w,
                  chunk.h,
                  DebugOptions.instance.fboRenderChunk.mipMaps.getValue() && !chunk.highRes);
          fingerprint = new ChunkFingerprint(tileFrame);
          if (raster.store.reuse(chunk, key, fingerprint)) {
            owner = chunk;
            accepted++;
            quads += tileFrame.draws.size();
            detail = "Vulkan resident chunk reused: no raster or compatibility copy";
            return true;
          }
        } catch (UnsupportedOperationException rejected) {
          fallbacks++;
          unsupported++;
          reason(rejected.getMessage());
          return false;
        } catch (Throwable error) {
          failed = true;
          fallbacks++;
          reason("chunk producer disabled: " + error);
          error.printStackTrace();
          return false;
        }
        ChunkRaster.Slot slot = raster.acquire(tileFrame.width, tileFrame.height);
        if (slot == null) {
          busy++;
          fallbacks++;
          detail = "native producer: Vulkan slots busy";
          return false;
        }
        boolean cpuFirst = false;
        if (CpuFirstDeferredSources.enabled() && !raster.assets.inspectDeferredSources(tileFrame)) {
          cpuFirst = rememberDeferred(chunk, key, chunk.index, tileFrame);
          if (cpuFirst) CpuFirstDeferredSources.initialAdmissions++;
          else CpuFirstDeferredSources.initialRejections++;
        }
        ChunkAssets.Lease lease =
            cpuFirst
                ? raster.assets.requestDeferredSources(tileFrame)
                : raster.assets.request(tileFrame);
        if (lease == null) {
          if (WorldSpriteDepth.typedEnabled() && !cpuFirst)
            rememberDeferred(chunk, key, chunk.index, tileFrame);
          cold++;
          fallbacks++;
          detail = "native producer: GPU atlas pending";
          return false;
        }
        if (cpuFirst) discardDeferred(chunk);
        ChunkStore.Entry entry;
        try {
          entry = raster.store.acquire(chunk, key, slot.gpu.renderPass);
        } catch (Throwable error) {
          lease.close();
          throw error;
        }
        if (entry == null) {
          lease.close();
          busy++;
          fallbacks++;
          detail = "native producer: resident cache busy";
          return false;
        }
        // The slot owns the lease from prepare through GPU completion.
        slot.prepare(tileFrame, entry, lease);
        prepareNs += System.nanoTime() - started;
        long submitStart = System.nanoTime();
        slot.submit(tileFrame);
        try {
          slot.output.apply(
              chunk.tex,
              chunk.depth,
              DebugOptions.instance.fboRenderChunk.mipMaps.getValue() && !chunk.highRes);
        } finally {
          slot.consumed();
        }
        copyNs += System.nanoTime() - submitStart;
        entry.fingerprint = fingerprint;
        entry.valid = true;
        owner = chunk;
        quads += tileFrame.draws.size();
        detail = "Vulkan chunk producer: native clear/draw skipped; GPU scene adapter";
        if (++accepted == 1 || accepted % 200 == 0) MenuBridge.log(summary());
        return true;
      }
    } finally {
      if (owner != chunk && raster != null) raster.store.invalidate(chunk);
      attemptNs += System.nanoTime() - started;
    }
  }

  public static boolean skipDraw() {
    if (scene != null && OwnedChunks.scene.suppress) {
      return true;
    }
    if (owner == null
        || thread != Thread.currentThread()
        || FBORenderChunkManager.instance.renderThreadCurrent != owner) {
      return false;
    }
    ++skipped;
    return true;
  }

  public static boolean skipEnd(FBORenderChunk chunk) {
    return owner == chunk && thread == Thread.currentThread();
  }

  private static void end() {
    if (mixed != null) {
      mixed.close();
      mixed = null;
    }
    mixedTicket = null;
    owner = null;
    armed = null;
    thread = null;
  }

  public static void poll() {
    OwnedChunks.end();
    if (closed || failed) {
      return;
    }
    try {
      if (scene != null) {
        scene.poll();
      }
      if (raster != null) {
        OwnedChunks.raster.assets.poll();
        for (ChunkRaster.Slot slot : OwnedChunks.raster.slots) {
          slot.ready();
        }
        if (residentRaster != null) residentRaster.poll();
        pumpDeferred();
      }
    } catch (Throwable throwable) {
      failed = true;
      OwnedChunks.reason("atlas import failed: " + String.valueOf(throwable));
    }
  }

  private static void reason(String string) {
    detail = string;
    if (reasons.size() < 32 && reasons.add(string)) {
      MenuBridge.log("Chunk producer fallback: " + string);
    }
  }

  public static String summary() {
    return "CHUNK PRODUCER enabled="
        + ENABLED
        + " accepted="
        + accepted
        + " nativeFallback="
        + fallbacks
        + " coldAtlas="
        + cold
        + " busy="
        + busy
        + " unsupported="
        + unsupported
        + " skippedDraws="
        + skipped
        + " quads="
        + quads
        + " slots="
        + (raster == null ? 0 : OwnedChunks.raster.slots.size())
        + " allocations="
        + (raster == null ? 0L : OwnedChunks.raster.allocations)
        + " prepareMs="
        + (double) prepareNs / 1000000.0
        + " submitAdapterMs="
        + (double) copyNs / 1000000.0
        + " allAttemptMs="
        + (double) attemptNs / 1000000.0
        + " atlasImportMiB="
        + (double) OwnedChunks.atlasBytes() / 1048576.0
        + " lateJobs="
        + (WorldSpriteDepth.typedEnabled() ? deferred.size() : 0)
        + " hostCachePixels=0 hostAtlasBytes=0 forcedRebuilds=0 "
        + deferredStats()
        + OwnedChunks.resources();
  }

  public static DirectTiles.Status decorate(DirectTiles.Status status) {
    if (!OwnedChunks.enabled()) {
      return status;
    }
    return new DirectTiles.Status(
        failed,
        accepted,
        quads,
        skipped,
        fallbacks,
        0L,
        accepted,
        OwnedChunks.atlasBytes(),
        accepted,
        0L,
        0L,
        0L,
        0L,
        0L,
        accepted,
        0.0,
        0.0,
        0.0,
        device,
        detail);
  }

  public static void close() {
    if (closed) {
      return;
    }
    closed = true;
    clearDeferred();
    OwnedChunks.end();
    MenuBridge.log(OwnedChunks.summary());
    if (scene != null) {
      scene.close();
      scene = null;
    }
    if (raster != null) {
      raster.close();
      closeResidentAfterIdle();
      raster = null;
    }
  }

  private static long atlasBytes() {
    return raster == null ? 0L : OwnedChunks.raster.assets.importedBytes;
  }

  private static String resources() {
    return raster == null
        ? ""
        : " atlasResidentMiB="
            + (double) OwnedChunks.raster.assets.bytes / 1048576.0
            + " atlasAllocations="
            + OwnedChunks.raster.assets.allocations
            + " atlasHits="
            + OwnedChunks.raster.assets.hits
            + " atlasEvictions="
            + OwnedChunks.raster.assets.evictions
            + " chunkResidentMiB="
            + (double) OwnedChunks.raster.store.bytes / 1048576.0
            + " chunkEntries="
            + OwnedChunks.raster.store.entries.size()
            + " chunkHits="
            + OwnedChunks.raster.store.hits
            + " chunkEvictions="
            + OwnedChunks.raster.store.evictions
            + " chunkInvalidations="
            + OwnedChunks.raster.store.invalidations
            + (String) (scene == null ? "" : " " + scene.summary());
  }

  private OwnedChunks() {}

  static {
    detail = "waiting for supported chunk";
    device = "";
    reasons = new HashSet<String>();
  }

  private record Ticket(
      TextureDraw[] source,
      int first,
      int last,
      int index,
      int mode,
      int quads,
      List<IsoObjectModelDrawer> models) {}
}
