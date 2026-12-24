// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/**
 * Policy and evidence for durable deferred chunks only. No source pixels or GL calls.
 * Unknown/failed sources retain the separate legacy importer; only exact original packed CPU
 * generations may carry this provenance.
 */
final class CpuFirstDeferredSources {
  static long inspections, initialAdmissions, initialRejections, requests, waits, protectedMissing;
  static long directBatches,
      directSources,
      directUploads,
      directBytes,
      legacyBatches,
      legacySources;
  static long residentLeases, residentSourceUses, submissions, completions, publishes;

  private CpuFirstDeferredSources() {}

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.cpuFirstDeferredChunks")
        && ResidentChunkRaster.enabled()
        && DirectAssetSources.enabled();
  }

  private static void used(
      ChunkAssets.Lease lease, Object key, java.util.Set<ChunkAssets.Asset> used) {
    var asset = lease.pinned.get(key);
    if (asset != null && asset.cpuFirstDeferred) used.add(asset);
  }

  /** Actual resident preparation, not an allocation or publication certificate. */
  static int residentLease(ChunkAssets.Lease lease, TileFrame frame) {
    if (lease == null || lease.closed)
      throw new IllegalArgumentException("CPU-first resident lease closed");
    if (frame == null) throw new IllegalArgumentException("CPU-first resident frame absent");
    var used =
        java.util.Collections.newSetFromMap(
            new java.util.IdentityHashMap<ChunkAssets.Asset, Boolean>());
    for (var draw : frame.draws)
      if (draw.count() > 0) {
        used(lease, draw.texture(), used);
        if (draw.shader() != 0) used(lease, draw.depth(), used);
        if (draw.shader() == 3) used(lease, draw.mask(), used);
      }
    for (var asset : used) {
      if (!asset.ready || asset.pending || !asset.counted || !asset.currentSource())
        throw new IllegalArgumentException("CPU-first resident source revised");
    }
    int count = used.size();
    if (count > 0) {
      residentLeases++;
      residentSourceUses += count;
    }
    return count;
  }

  static void submitted(int sources) {
    if (sources > 0) submissions++;
  }

  static void completed(int sources) {
    if (sources > 0) completions++;
  }

  static void published(int sources) {
    if (sources > 0) publishes++;
  }

  static String stats() {
    return "cpuFirstChunkEnabled="
        + enabled()
        + " cpuFirstChunkInspections="
        + inspections
        + " cpuFirstChunkInitialAdmissions="
        + initialAdmissions
        + " cpuFirstChunkInitialRejections="
        + initialRejections
        + " cpuFirstChunkRequests="
        + requests
        + " cpuFirstChunkWaits="
        + waits
        + " cpuFirstChunkProtectedMissing="
        + protectedMissing
        + " cpuFirstChunkDirectBatches="
        + directBatches
        + " cpuFirstChunkDirectSources="
        + directSources
        + " cpuFirstChunkDirectUploads="
        + directUploads
        + " cpuFirstChunkDirectBytes="
        + directBytes
        + " cpuFirstChunkLegacyBatches="
        + legacyBatches
        + " cpuFirstChunkLegacySources="
        + legacySources
        + " cpuFirstChunkResidentLeases="
        + residentLeases
        + " cpuFirstChunkResidentSourceUses="
        + residentSourceUses
        + " cpuFirstChunkSubmissions="
        + submissions
        + " cpuFirstChunkCompletions="
        + completions
        + " cpuFirstChunkPublishes="
        + publishes;
  }
}
