// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.ByteBuffer;
import zombie.core.textures.TextureDraw;

/** Immutable chunk-composite command captured before the native GL draw can run. */
record WorldTileDraw(
    float[] positions,
    float[] uvs,
    int[] colors,
    float chunkDepth,
    TileFrame.State state,
    int scissorX,
    int scissorY,
    int scissorW,
    int scissorH,
    boolean minLinear,
    boolean magLinear,
    boolean mipLinear) {
  static WorldTileDraw capture(
      TextureDraw draw,
      TileFrame.State state,
      int sx,
      int sy,
      int sw,
      int sh,
      boolean minLinear,
      boolean magLinear,
      boolean mipLinear) {
    int[] order =
        draw.getColor(0) == draw.getColor(2)
            ? new int[] {0, 1, 2, 0, 2, 3}
            : new int[] {1, 2, 3, 1, 3, 0};
    float[] x = {draw.x0, draw.x1, draw.x2, draw.x3}, y = {draw.y0, draw.y1, draw.y2, draw.y3};
    float[] u = {draw.u0, draw.u1, draw.u2, draw.u3}, v = {draw.v0, draw.v1, draw.v2, draw.v3};
    float[] positions = new float[12], uvs = new float[12];
    int[] colors = new int[6];
    for (int i = 0; i < 6; i++) {
      int n = order[i], un = draw.flipped ? n ^ 1 : n;
      positions[i * 2] = x[n];
      positions[i * 2 + 1] = y[n];
      uvs[i * 2] = u[un];
      uvs[i * 2 + 1] = v[n];
      colors[i] = draw.getColor(n);
    }
    return new WorldTileDraw(
        positions,
        uvs,
        colors,
        draw.chunkDepth,
        state,
        sx,
        sy,
        sw,
        sh,
        minLinear,
        magLinear,
        mipLinear);
  }

  void writeVertices(ByteBuffer out) {
    out.clear();
    for (int i = 0; i < 6; i++)
      out.putFloat(positions[i * 2])
          .putFloat(positions[i * 2 + 1])
          .putFloat(uvs[i * 2])
          .putFloat(uvs[i * 2 + 1])
          .putInt(colors[i]);
    out.flip();
  }
}
