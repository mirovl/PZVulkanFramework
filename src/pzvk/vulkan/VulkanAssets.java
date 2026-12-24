// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/**
 * Process-wide Vulkan-owned GPU asset ledger for migrated paths (tiles, models, composition,
 * effects).
 */
public final class VulkanAssets {
  private static long tileSharedBytes,
      tileSharedCount,
      tileAtlasCpuBytes,
      tileAtlasHits,
      tileAtlasMisses;
  private static long modelTargetBytes, compositionBuffers, effectBuffers;

  private VulkanAssets() {}

  public record Status(
      long tileSharedBytes,
      long tileSharedResults,
      long tileAtlasCpuBytes,
      long tileAtlasHits,
      long tileAtlasMisses,
      long modelTargetBytes,
      long compositionBuffers,
      long effectBuffers) {}

  public static Status status() {
    return new Status(
        tileSharedBytes,
        tileSharedCount,
        tileAtlasCpuBytes,
        tileAtlasHits,
        tileAtlasMisses,
        modelTargetBytes,
        compositionBuffers,
        effectBuffers);
  }

  static synchronized void acquireTileShared(long bytes) {
    tileSharedCount++;
    tileSharedBytes += bytes;
  }

  static synchronized void releaseTileShared(long bytes) {
    tileSharedCount = Math.max(0, tileSharedCount - 1);
    tileSharedBytes = Math.max(0, tileSharedBytes - bytes);
  }

  static synchronized void atlasCpu(long bytes, boolean hit) {
    if (hit) tileAtlasHits++;
    else {
      tileAtlasMisses++;
      tileAtlasCpuBytes += bytes;
    }
  }

  static synchronized void modelTargets(long bytes) {
    modelTargetBytes = bytes;
  }

  static synchronized void composition(long count) {
    compositionBuffers = count;
  }

  static synchronized void effects(long count) {
    effectBuffers = count;
  }
}
