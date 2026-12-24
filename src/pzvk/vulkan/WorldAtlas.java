// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;

/** Borrow immutable original atlas generations; world packets pin them to their fence. */
final class WorldAtlas {
  private static Field field;
  static long hits, requests, sharedRequests, sharedHits, sharedMisses, sharedForeign;
  static long readyMipReuseRequests, readyMipReuseHits;

  private record View(Texture texture, long bytes) {}

  private static final LinkedHashMap<TextureID, View> views = new LinkedHashMap<>(16, .75f, true);
  private static long bytes;

  /**
   * Source adapter only: stock Texture(TextureID,...) acquires a legacy reference whose last
   * release can destroy a manager-owned packed page.
   */
  private static final class BorrowedTexture extends Texture {
    private final TextureID owner;

    BorrowedTexture(TextureID owner) {
      super();
      this.owner = java.util.Objects.requireNonNull(owner);
    }

    @Override
    public int getID() {
      return owner.getID();
    }

    @Override
    public TextureID getTextureId() {
      return owner;
    }

    // Pending imports can retain this immutable adapter after cache eviction.
    @Override
    public void destroy() {}
  }

  static boolean sharedEnabled() {
    return Boolean.getBoolean("pz.vulkan.sharedMipSources");
  }

  static boolean readyMipReuseEnabled() {
    return sharedEnabled() && Boolean.getBoolean("pz.vulkan.reuseReadyMipSources");
  }

  static ChunkRaster raster() {
    try {
      if (field == null) {
        field = OwnedChunks.class.getDeclaredField("raster");
        field.setAccessible(true);
      }
      return (ChunkRaster) field.get(null);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Resident atlas API changed", e);
    }
  }

  private static boolean sameOwner(ChunkRaster raster) {
    var gpu = LiveActorMaterials.gpu;
    return raster != null
        && gpu != null
        && gpu.device != null
        && gpu.queue != null
        && raster.context.device.address() == gpu.device.address()
        && raster.context.queue.address() == gpu.queue.address()
        && raster.context.family == gpu.family;
  }

  /** Admission/use path. A miss may enqueue a full original mip import. */
  static ActorSceneImage prepareShared(TextureID texture, NativeModelTexture shape) {
    if (shape != null) OwnedWorldSession.sourceRead(shape.id());
    OwnedChunks.pumpDeferred();
    if (!sharedEnabled() || !WorldMipAtlas.known(texture, shape)) return null;
    var raster = raster();
    if (!sameOwner(raster)) {
      if (raster != null) sharedForeign++;
      return null;
    }
    // Source feedback and deferred pumping above keep their original order.
    // A completed Foundation generation already has the original mip bytes;
    // use its existing packet/flush lifetime instead of importing it twice.
    // An existing ready shared generation still wins, including retirement.
    if (readyMipReuseEnabled() && raster.assets.readyMips(texture, shape) == null) {
      readyMipReuseRequests++;
      var image = WorldMipAtlas.reuseReady(texture, shape, raster.context);
      if (image != null) {
        readyMipReuseHits++;
        return image;
      }
    }
    if (raster.assets.readyMips(texture, shape) == null) {
      // ActorBatchPacket itself does not pin a borrowed atlas. Materialize
      // it into the world/fence path before poll/promotion can retire images.
      ActorBatchSession.resourceBoundary(OwnedWorldSession.ResourceBoundary.SHARED_MIP_ADMISSION);
      if (ActorBatchSession.busy || OwnedWorldSession.busy)
        throw new IllegalArgumentException("Shared mip source while world busy");
    }
    sharedRequests++;
    var asset = raster.assets.requestMips(texture, shape);
    if (asset == null) {
      sharedMisses++;
      return null;
    }
    sharedHits++;
    return new ActorSceneImage(asset, shape);
  }

  /** Pure current capability: no device start, polling, upload, GL bind or LRU touch. */
  static ActorSceneImage readyShared(TextureID texture, NativeModelTexture shape) {
    if (!sharedEnabled() || !WorldMipAtlas.known(texture, shape)) return null;
    var raster = raster();
    if (!sameOwner(raster)) return null;
    var asset = raster.assets.readyMips(texture, shape);
    return asset == null ? null : new ActorSceneImage(asset, shape);
  }

  /** Pure base-level view, including full allocations borrowed by ordinary chunk consumers. */
  static ActorSceneImage readyBase(TextureID texture, NativeModelTexture shape) {
    if (texture == null
        || shape == null
        || shape.array()
        || shape.layers() != 1
        || shape.levels() != 1
        || texture.getID() != shape.id()
        || !texture.isReady()) return null;
    var raster = raster();
    if (!sameOwner(raster)) return null;
    var asset = raster.assets.current.get(texture);
    if (asset == null
        || asset.r8Version != 0
        || !asset.ready
        || asset.pending
        || !asset.counted
        || asset.image == null
        || asset.image.image == 0
        || asset.image.view == 0
        || asset.stamp.glId() != shape.id()
        || asset.stamp.w() != shape.width()
        || asset.stamp.h() != shape.height()
        || asset.stamp.revision() != WorldMipAtlas.revision(texture)
        || !asset.currentSource()) return null;
    return new ActorSceneImage(asset, shape);
  }

  static ActorSceneImage image(TextureID texture, NativeModelTexture shape) {
    return image(texture, shape, NonpackedRehydration.eligible(texture, shape));
  }

  /** Eligibility is frozen before any pump/poll can finish a failed worker. */
  static ActorSceneImage image(
      TextureID texture, NativeModelTexture shape, boolean protectedNonpacked) {
    if (!protectedNonpacked) OwnedChunks.pumpDeferred();
    if (texture == null || shape == null || texture.getID() != shape.id()) return null;
    // New source admission is opportunistic. Unavailable and full-mip file
    // consumers keep their previous path and never gain certified provenance.
    if (DirectAssetSources.nonpackedEnabled() && shape.levels() == 1) {
      var ready = readyBase(texture, shape);
      if (protectedNonpacked
          || DirectAssetSources.availableNonpacked(texture)
          || ready != null && ready.atlas.directNonpacked) requireNonpackedSampling(texture, shape);
    }
    if (shape.levels() > 1) {
      // Only special-source admission starts a full import. Other consumers
      // may reuse a ready generation without growing another bank.
      if (readyShared(texture, shape) == null) return null;
      return prepareShared(texture, shape);
    }
    var raster = raster();
    if (raster == null) return null;
    LiveActorMaterials.start();
    if (!sameOwner(raster)) throw new IllegalArgumentException("Foreign resident atlas");
    var image = readyBase(texture, shape);
    if (image == null) {
      String path = WorldMipAtlas.path(texture);
      boolean packed = path != null && path.startsWith("@pack@/");
      boolean nonpacked = protectedNonpacked || DirectAssetSources.availableNonpacked(texture);
      if ((packed || nonpacked) && texture.isReady()) {
        View view = views.get(texture);
        if (view == null) {
          long need = (long) shape.width() * shape.height() * 4;
          while (!views.isEmpty() && (views.size() >= 16 || bytes + need > 32L * 1024 * 1024)) {
            var iterator = views.entrySet().iterator();
            var victim = iterator.next().getValue();
            iterator.remove();
            bytes -= victim.bytes;
            victim.texture.destroy();
          }
          if (need <= 32L * 1024 * 1024) {
            view = new View(new BorrowedTexture(texture), need);
            views.put(texture, view);
            bytes += need;
          }
        }
        if (view != null) {
          ActorBatchSession.resourceBoundary(
              OwnedWorldSession.ResourceBoundary.RESIDENT_ATLAS_ADMISSION);
          if (ActorBatchSession.busy || OwnedWorldSession.busy)
            throw new IllegalArgumentException("Resident atlas source while world busy");
          try (var frame = new TileFrame(1, 1, 1)) {
            frame.textures.put(texture, new PzUiAdapter.Source(view.texture));
            var lease =
                protectedNonpacked
                    ? raster.assets.requestRestoredNonpacked(frame, texture)
                    : raster.assets.request(frame);
            if (lease != null) lease.close();
            requests++;
          }
          image = readyBase(texture, shape);
          if (image == null) image = WorldVboSourceReady.await(raster, texture, shape);
        }
      }
    }
    if (image != null) {
      image.atlas.lastUse = ++raster.assets.clock;
      hits++;
    }
    return image;
  }

  /**
   * The first nonpacked consumer supports the stock, non-mip L0 sampler. A zero native maximum LOD
   * changes MIN/MAG selection; do not silently map that unsupported state to the positive Vulkan
   * single-level LOD interval. This admission check reads metadata only and restores raw GL
   * bindings.
   */
  static void requireNonpackedSampling(TextureID texture, NativeModelTexture shape) {
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int bound = glGetInteger(GL_TEXTURE_BINDING_2D);
    try {
      glBindTexture(GL_TEXTURE_2D, texture.getID());
      int min = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER),
          mag = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER);
      float low = glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_MIN_LOD),
          high = glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_MAX_LOD);
      if (shape.levels() != 1
          || (min != GL_NEAREST && min != GL_LINEAR)
          || (mag != GL_NEAREST && mag != GL_LINEAR)
          || shape.minLinear() != (min == GL_LINEAR)
          || shape.magLinear() != (mag == GL_LINEAR)
          || !Float.isFinite(low)
          || !Float.isFinite(high)
          || low > 0
          || high <= 0)
        throw new UnsupportedOperationException("Nonpacked base sampler/LOD contract");
    } finally {
      glBindTexture(GL_TEXTURE_2D, bound);
      glActiveTexture(active);
    }
  }

  static String sharedStats() {
    var raster = raster();
    var bank = raster == null ? null : raster.assets;
    return "sharedMipRequests="
        + sharedRequests
        + " sharedMipHits="
        + sharedHits
        + " sharedMipMisses="
        + sharedMisses
        + " sharedMipForeign="
        + sharedForeign
        + " readyMipReuseRequests="
        + readyMipReuseRequests
        + " readyMipReuseHits="
        + readyMipReuseHits
        + " sharedMipImports="
        + (bank == null ? 0 : bank.mipImports)
        + " sharedMipImportedBytes="
        + (bank == null ? 0 : bank.mipImportedBytes)
        + " sharedMipBankHits="
        + (bank == null ? 0 : bank.mipHits)
        + " sharedMipPromotions="
        + (bank == null ? 0 : bank.mipPromotions)
        + " sharedMipRejected="
        + (bank == null ? 0 : bank.mipRejected)
        + " sharedMipCancelled="
        + (bank == null ? 0 : bank.mipCancelled)
        + " sharedMipBankBytes="
        + (bank == null ? 0 : bank.bytes)
        + " sharedMipBankBudget="
        + ChunkAssets.BUDGET
        + " directAssetUploads="
        + (bank == null ? 0 : bank.directUploads)
        + " directAssetBytes="
        + (bank == null ? 0 : bank.directUploadedBytes)
        + " directAssetSourceReadsAvoided="
        + (bank == null ? 0 : bank.directSourceReadsAvoided)
        + " directAssetBaseUploads="
        + (bank == null ? 0 : bank.directBaseUploads)
        + " directAssetMipUploads="
        + (bank == null ? 0 : bank.directMipUploads)
        + " nonpackedAssetUploads="
        + (bank == null ? 0 : bank.nonpackedUploads)
        + " nonpackedAssetBytes="
        + (bank == null ? 0 : bank.nonpackedUploadedBytes)
        + " nonpackedAssetSourceReadsAvoided="
        + (bank == null ? 0 : bank.nonpackedSourceReadsAvoided)
        + " typedR8Uploads="
        + (bank == null ? 0 : bank.r8Uploads)
        + " typedR8Bytes="
        + (bank == null ? 0 : bank.r8UploadedBytes)
        + " typedR8Hits="
        + (bank == null ? 0 : bank.r8Hits)
        + " typedR8GpuBytes="
        + (bank == null ? 0 : bank.r8Bytes)
        + " typedR8Cancelled="
        + (bank == null ? 0 : bank.r8Cancelled)
        + " typedR8Evictions="
        + (bank == null ? 0 : bank.r8Evictions)
        + " typedR8GpuBudget="
        + ChunkAssets.R8_BUDGET
        + " nativeBlockedByR8="
        + (bank == null ? 0 : bank.nativeBlockedByR8)
        + " nativeBlockedByRgba="
        + (bank == null ? 0 : bank.nativeBlockedByRgba)
        + " nativeColdOwnBatch="
        + (bank == null ? 0 : bank.nativeColdOwnBatch)
        + " nativeColdCpuDeferred="
        + (bank == null ? 0 : bank.nativeColdCpuDeferred)
        + " nativeDemandRemembered="
        + (bank == null ? 0 : bank.nativeDemandRemembered)
        + " nativeDemandKept="
        + (bank == null ? 0 : bank.nativeDemandKept)
        + " nativeDemandRejected="
        + (bank == null ? 0 : bank.nativeDemandRejected)
        + " nativeDemandServed="
        + (bank == null ? 0 : bank.nativeDemandServed)
        + " nativeDemandStale="
        + (bank == null ? 0 : bank.nativeDemandStale)
        + " nativeDemandQueued="
        + (bank == null ? 0 : bank.nativeDemandQueued)
        + " nativeDemandDeferred="
        + (bank == null ? 0 : bank.nativeDemandDeferred)
        + " nativeDemandReady="
        + (bank == null ? 0 : bank.nativeDemandReady)
        + " nativeDemandR8Yields="
        + (bank == null ? 0 : bank.nativeDemandR8Yields)
        + " nativeCpuPboBatches="
        + (bank == null ? 0 : bank.nativeCpuPboBatches)
        + " nativeCpuPboQueuedSources="
        + (bank == null ? 0 : bank.nativeCpuPboQueuedSources)
        + " nativeCpuPboUploads="
        + (bank == null ? 0 : bank.nativeCpuPboUploads)
        + " nativeCpuPboBytes="
        + (bank == null ? 0 : bank.nativeCpuPboBytes)
        + " nativeCpuPboCancelled="
        + (bank == null ? 0 : bank.nativeCpuPboCancelled)
        + " nativeCpuPboUnknownSources="
        + (bank == null ? 0 : bank.nativeCpuPboUnknownSources)
        + " nativeDemandPending="
        + (bank == null || bank.nativeDemand == null ? 0 : bank.nativeDemand.sources().size())
        + " "
        + OwnedChunks.deferredStats()
        + " "
        + WorldVboSourceReady.stats();
  }

  static void close() {
    for (var view : views.values()) view.texture.destroy();
    views.clear();
    bytes = 0;
  }
}
