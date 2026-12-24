// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.List;

/**
 * Optional no-op elimination only. Does not resize the destination, alter a viewport, query
 * graphics state, sample alpha/depth, or admit resource owners. The caller must first retain the
 * existing WorldFramePacket.valid checks.
 */
final class WorldChunkVisibility {
  private WorldChunkVisibility() {}

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.skipOffscreenWorldChunks");
  }

  /** CPU/private-target overload where viewport and destination extents match. */
  static boolean culled(List<ChunkSceneGpu.Draw> draws, int width, int height) {
    return culled(draws, width, height, width, height);
  }

  static boolean culled(
      List<ChunkSceneGpu.Draw> draws, int width, int height, int canvasWidth, int canvasHeight) {
    if (!enabled() || !known(draws, width, height, canvasWidth, canvasHeight)) return false;
    // Reuse the existing affine XY/scissor proof including its two-pixel
    // rounding allowance and its full-frame fallback on projection uncertainty.
    // Only emptiness is consumed: the returned rectangle never replaces any
    // caller region, viewport, projection or native destination.
    return ChunkSceneRegion.bounds(draws, width, height).empty();
  }

  private static boolean blend(int value) {
    return value == 0 || value == 1 || value >= 768 && value <= 775;
  }

  private static boolean equation(int value) {
    return value == 32774 || value == 32775 || value == 32776 || value == 32778 || value == 32779;
  }

  private static boolean known(
      List<ChunkSceneGpu.Draw> draws, int width, int height, int canvasWidth, int canvasHeight) {
    if (draws == null
        || draws.isEmpty()
        || draws.size() > 128
        || width < 1
        || height < 1
        || canvasWidth < 1
        || canvasHeight < 1
        || width > canvasWidth
        || height > canvasHeight
        || (long) canvasWidth * canvasHeight > 4194304) return false;
    for (var draw : draws) {
      if (draw == null || draw.entry() == null || draw.quad() == null) return false;
      var q = draw.quad();
      var state = q.state();
      float[] positions = q.positions(), uvs = q.uvs(), matrix = draw.matrix();
      if (state == null
          || positions == null
          || positions.length != 12
          || uvs == null
          || uvs.length != 12
          || q.colors() == null
          || q.colors().length != 6
          || matrix == null
          || matrix.length != 16
          || draw.alphaFunc() < 512
          || draw.alphaFunc() > 519
          || !Float.isFinite(draw.alphaRef())
          || !Float.isFinite(q.chunkDepth())
          || state.depthFunc() < 512
          || state.depthFunc() > 519
          || state.colorMask() < 0
          || state.colorMask() > 15
          || !blend(state.src())
          || !blend(state.dst())
          || !blend(state.srcA())
          || !blend(state.dstA())
          || !equation(state.equation())
          || q.scissorX() < 0
          || q.scissorY() < 0
          || q.scissorW() < 0
          || q.scissorH() < 0
          || (long) q.scissorX() + q.scissorW() > canvasWidth
          || (long) q.scissorY() + q.scissorH() > canvasHeight) return false;
      for (float value : positions) if (!Float.isFinite(value)) return false;
      for (float value : uvs) if (!Float.isFinite(value)) return false;
      for (float value : matrix) if (!Float.isFinite(value)) return false;
      // Every non-affine XY projection is unknown, including W crossings.
      // Z does not enter the XY proof; it remains the original draw's state.
      if (matrix[3] != 0 || matrix[7] != 0 || matrix[15] <= 0) return false;
    }
    return true;
  }
}
