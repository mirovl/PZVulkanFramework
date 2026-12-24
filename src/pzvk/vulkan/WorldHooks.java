// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.List;

/** Public erasure boundary for advice; internal packet/raster types stay package private. */
public final class WorldHooks {
  private WorldHooks() {}

  @SuppressWarnings("unchecked")
  public static boolean chunks(Object slot, List draws, int x, int y, Object region) {
    return OwnedWorldSession.chunks(
        slot, (List<ChunkSceneGpu.Draw>) draws, x, y, (ChunkSceneRegion) region);
  }
}
