// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import zombie.core.textures.*;

/** Snapshot the exact CPU mip chain BEFORE the game releases it. No GL source image reads. */
public final class WorldSources {
  record Cpu(long version, int w, int h, List<byte[]> levels, int bytes) {}

  record Resident(Cpu source, Ref ref, int bytes) {}

  static final LinkedHashMap<TextureID, Cpu> cpu = new LinkedHashMap<>(64, .75f, true);
  static final LinkedHashMap<TextureID, Resident> resident = new LinkedHashMap<>(64, .75f, true);
  static final Set<TextureID> changed = Collections.newSetFromMap(new WeakHashMap<>());
  static long sequence, cpuBytes, gpuBytes, captures, hits, uploads, misses;
  static final long CPU_LIMIT = 64L * 1024 * 1024, GPU_LIMIT = 64L * 1024 * 1024;

  public static synchronized void capture(TextureID id, boolean pixels) {
    if (!Boolean.getBoolean("pz.vulkan.worldConsumers") || !pixels) return;
    if (DirectAssetSources.anyEnabled()) {
      String path = WorldMipAtlas.path(id);
      if (DirectAssetSources.enabled() && path != null && path.startsWith("@pack@/")
          || DirectAssetSources.nonpackedEnabled()
              && DirectAssetSources.eligibleNonpackedPath(path)) return;
    }
    try {
      var image = (ImageData) ItemCpuAssets.field(id, "data");
      if (image == null) return;
      int flags = id.assetParams == null ? 0 : (int) ItemCpuAssets.field(id.assetParams, "flags");
      boolean mips = (flags & 64) != 0 && (flags & 16) == 0;
      var levels = new ArrayList<byte[]>();
      int bytes = 0;
      for (int i = 0; i < (mips ? image.getMipMapCount() : 1); i++) {
        var mip = mips ? image.getMipMapData(i) : image.getData();
        int size = Math.multiplyExact(Math.multiplyExact(mip.width, mip.height), 4);
        if ((long) bytes + size > MAX_UPLOAD) return;
        var data = new byte[size];
        mip.getBuffer().duplicate().position(0).get(data);
        levels.add(data);
        bytes += size;
      }
      store(id, image.getWidthHW(), image.getHeightHW(), levels, bytes);
      changed.remove(id);
      captures++;
    } catch (IllegalArgumentException e) {
      misses++;
    }
  }

  /** Shared CPU retention: direct reservations and retired leased snapshots use this same 64MiB. */
  static synchronized void detachCpu(TextureID id, Cpu source) {
    if (!DirectAssetSources.anyEnabled() && DirectAssetSources.liveBytes() == 0) return;
    var gpu = resident.get(id);
    if (gpu != null && gpu.source == source)
      resident.put(
          id,
          new Resident(
              new Cpu(source.version, source.w, source.h, List.of(), source.bytes),
              gpu.ref,
              gpu.bytes));
  }

  static synchronized void detachUncachedCpu() {
    if (!DirectAssetSources.anyEnabled() && DirectAssetSources.liveBytes() == 0) return;
    for (var entry : new ArrayList<>(resident.entrySet())) {
      Cpu retained = null;
      for (var cached : cpu.entrySet())
        if (cached.getKey() == entry.getKey()) {
          retained = cached.getValue();
          break;
        }
      if (retained != entry.getValue().source) detachCpu(entry.getKey(), entry.getValue().source);
    }
  }

  static synchronized boolean evictCpu() {
    if (cpu.isEmpty()) return false;
    var it = cpu.entrySet().iterator();
    var entry = it.next();
    Cpu source = entry.getValue();
    cpuBytes -= source.bytes;
    it.remove();
    detachCpu(entry.getKey(), source);
    return true;
  }

  static synchronized void store(TextureID id, int w, int h, List<byte[]> levels, int bytes) {
    var old = cpu.remove(id);
    if (old != null) {
      cpuBytes -= old.bytes;
      detachCpu(id, old);
    }
    while (!cpu.isEmpty() && (cpuBytes + bytes > CPU_LIMIT || cpu.size() >= 256)) evictCpu();
    if ((DirectAssetSources.anyEnabled() || DirectAssetSources.liveBytes() != 0)
        && !DirectAssetSources.reserveGeneric(bytes))
      throw new IllegalArgumentException("World CPU shared retention budget");
    cpu.put(id, new Cpu(++sequence, w, h, levels.stream().map(byte[]::clone).toList(), bytes));
    cpuBytes += bytes;
  }

  public static synchronized void updated(TextureID id, ByteBuffer input) {
    if (!Boolean.getBoolean("pz.vulkan.worldConsumers") || input == null) return;
    changed(id);
    int w = (int) ItemCpuAssets.field(id, "widthHw"), h = (int) ItemCpuAssets.field(id, "heightHw");
    long bytes = (long) w * h * 4;
    if (bytes < 1 || bytes > MAX_UPLOAD || input.remaining() < bytes) return;
    var data = new byte[(int) bytes];
    input.duplicate().get(data);
    store(id, w, h, List.of(data), data.length);
    changed.remove(id);
  }

  static synchronized TextureID find(int id) {
    var body = OwnedBodyAtlas.find(id);
    if (body != null) return body;
    for (var t : cpu.keySet()) if (t.getID() == id) return t;
    for (var t : resident.keySet()) if (t.getID() == id) return t;
    return DirectAssetSources.findNonpacked(id);
  }

  public static synchronized void changed(TextureID id) {
    changed.add(id);
    var old = cpu.remove(id);
    if (old != null) {
      cpuBytes -= old.bytes;
      detachCpu(id, old);
    }
  }

  static synchronized Cpu decoded(TextureID id, NativeModelTexture shape) throws Exception {
    var src = cpu.get(id);
    if (src != null) return src;
    if (changed.contains(id))
      throw new IllegalArgumentException("CPU source revision requires importer snapshot");
    String file = id.getPathFileName();
    if (file == null && id.getPath() != null) file = id.getPath().getPath();
    if (file == null || !file.toLowerCase(java.util.Locale.ROOT).endsWith(".png"))
      throw new IllegalArgumentException("CPU source absent: " + file);
    Path path = Path.of(zombie.ZomboidFileSystem.instance.getString(file));
    if (Files.size(path) > 64L * 1024 * 1024)
      throw new IllegalArgumentException("World PNG size budget");
    ImageData image = null;
    try (var in = Files.newInputStream(path)) {
      image = new ImageData(in, false);
      if (image.getWidthHW() != shape.width() || image.getHeightHW() != shape.height())
        throw new IllegalArgumentException("World PNG reduction requires importer snapshot");
      var levels = new ArrayList<byte[]>();
      int bytes = 0;
      for (int i = 0; i < shape.levels(); i++) {
        var mip = shape.levels() > 1 ? image.getMipMapData(i) : image.getData();
        var data = new byte[mip.width * mip.height * 4];
        mip.getBuffer().duplicate().position(0).get(data);
        levels.add(data);
        bytes += data.length;
      }
      store(id, image.getWidthHW(), image.getHeightHW(), levels, bytes);
      return cpu.get(id);
    } finally {
      if (image != null) image.dispose();
    }
  }

  static ActorSceneImage image(TextureID id, NativeModelTexture shape) throws Exception {
    if (shape != null) OwnedWorldSession.sourceRead(shape.id());
    boolean protectedNonpacked = NonpackedRehydration.eligible(id, shape),
        failedNonpacked = NonpackedRehydration.failed(id, shape);
    if (protectedNonpacked) NonpackedRehydration.eligibleAttempts++;
    var body = OwnedBodyAtlas.image(id, shape);
    if (body != null) return body;
    var sky = WorldSky.image(id, shape);
    if (sky != null) return sky;
    var atlas = WorldAtlas.image(id, shape, protectedNonpacked);
    if (atlas != null) return atlas;
    if (protectedNonpacked) {
      NonpackedRehydration.waits++;
      throw new IllegalArgumentException(
          "Certified nonpacked source awaiting asynchronous Vulkan admission");
    }
    if (failedNonpacked)
      throw new IllegalArgumentException(
          "Certified nonpacked restoration failed; native source fallback required");
    if (id == null || id.getID() != shape.id() || shape.array())
      throw new IllegalArgumentException("World source identity/array");
    Cpu source = decoded(id, shape);
    if (source.w != shape.width()
        || source.h != shape.height()
        || source.levels.size() < shape.levels())
      throw new IllegalArgumentException("World CPU source shape/mip mismatch");
    var found = resident.get(id);
    if (found == null || found.source != source) {
      ActorBatchSession.resourceBoundary(OwnedWorldSession.ResourceBoundary.SOURCE_REVISION);
      LiveActorMaterials.start();
      var changes = new ArrayList<Change>();
      if (found != null) {
        resident.remove(id);
        gpuBytes -= found.bytes;
        changes.add(new Delete(found.ref));
      }
      while (!resident.isEmpty()
          && (gpuBytes + source.bytes > GPU_LIMIT || resident.size() >= 64)) {
        var it = resident.entrySet().iterator();
        var old = it.next().getValue();
        it.remove();
        gpuBytes -= old.bytes;
        changes.add(new Delete(old.ref));
      }
      var ref = new Ref(Kind.TEXTURE, "world-cpu-" + source.version, 1);
      var data =
          new FoundationFrame.Texture(
              ref, source.w, source.h, shape.magLinear(), shape.repeat(), source.levels);
      changes.add(data);
      var ticket = LiveActorMaterials.queue.submit(new FoundationFrame(changes, List.of()));
      if (ticket == null) throw new IllegalArgumentException("World source upload queue full");
      LiveActorMaterials.gpu.pump();
      LiveActorMaterials.gpu.awaitIdle();
      if (ticket.status != FoundationQueue.Status.COMPLETE)
        throw new IllegalStateException("World source upload failed: " + ticket.error);
      found = new Resident(source, ref, source.bytes);
      resident.put(id, found);
      gpuBytes += source.bytes;
      uploads++;
    } else hits++;
    var owner = (FoundationResources.Sampled) LiveActorMaterials.gpu.resources.get(found.ref.key());
    if (owner == null) throw new IllegalArgumentException("World source retired");
    return new ActorSceneImage(
        owner,
        shape.magLinear(),
        shape.repeat(),
        shape.minLinear(),
        shape.mipLinear(),
        shape.levels());
  }

  static String stats() {
    return "sourceCaptures="
        + captures
        + " sourceHits="
        + hits
        + " sourceUploads="
        + uploads
        + " sourceCpuBytes="
        + cpuBytes
        + " sourceGpuBytes="
        + gpuBytes
        + " sourceMisses="
        + misses
        + " residentAtlasHits="
        + WorldAtlas.hits
        + " atlasSourceRequests="
        + WorldAtlas.requests
        + " "
        + WorldAtlas.sharedStats()
        + " "
        + DirectAssetSources.stats();
  }

  static FoundationResources.Sampled white;

  static ActorSceneImage white() {
    LiveActorMaterials.start();
    if (white == null || white.d != LiveActorMaterials.gpu) {
      var ref = new Ref(Kind.TEXTURE, "world-sprite-white", 1);
      var ticket =
          LiveActorMaterials.queue.submit(
              new FoundationFrame(
                  List.of(
                      new FoundationFrame.Texture(
                          ref, 1, 1, false, false, List.of(new byte[] {-1, -1, -1, -1}))),
                  List.of()));
      if (ticket == null) throw new IllegalArgumentException("Sprite white queue budget");
      LiveActorMaterials.gpu.pump();
      LiveActorMaterials.gpu.awaitIdle();
      if (ticket.status != FoundationQueue.Status.COMPLETE)
        throw new IllegalStateException("Sprite white upload failed");
      white = (FoundationResources.Sampled) LiveActorMaterials.gpu.resources.get(ref.key());
    }
    return new ActorSceneImage(white, false, false);
  }

  static synchronized void close() {
    white = null;
    cpu.clear();
    resident.clear();
    changed.clear();
    cpuBytes = gpuBytes = 0;
    DirectAssetSources.close();
  }
}
