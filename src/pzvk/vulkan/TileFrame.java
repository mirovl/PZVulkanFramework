// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.MemoryUtil;

/** Native chunk cache coordinates. Row zero intentionally corresponds to GL's bottom row. */
public final class TileFrame implements AutoCloseable {
  public record State(
      boolean blend,
      int src,
      int dst,
      int srcA,
      int dstA,
      int equation,
      int colorMask,
      boolean depthTest,
      boolean depthWrite,
      int depthFunc,
      boolean alphaTest) {
    public State(
        boolean blend,
        int src,
        int dst,
        int srcA,
        int dstA,
        int equation,
        int colorMask,
        boolean depthTest,
        boolean depthWrite,
        int depthFunc) {
      this(
          blend, src, dst, srcA, dstA, equation, colorMask, depthTest, depthWrite, depthFunc, true);
    }
  }

  public record Draw(
      int first,
      int count,
      Object texture,
      Object depth,
      Object mask,
      State state,
      int shader,
      float z,
      float from,
      float to,
      float[] matrix) {
    public Draw(
        int first,
        int count,
        Object texture,
        Object depth,
        State state,
        int shader,
        float z,
        float from,
        float to,
        float[] matrix) {
      this(first, count, texture, depth, null, state, shader, z, from, to, matrix);
    }
  }

  public final List<Draw> draws = new ArrayList<>();
  public final Map<Object, UiFrame.TextureSource> textures = new LinkedHashMap<>();
  public final int width, height;
  public final ByteBuffer vertices;

  public TileFrame(int w, int h, int quads) {
    width = w;
    height = h;
    vertices =
        MemoryUtil.memAlloc(Math.multiplyExact(Math.max(quads, 1), 216))
            .order(ByteOrder.nativeOrder());
  }

  public void vertex(float x, float y, float u, float v, int rgba, float du, float dv) {
    vertex(x, y, u, v, rgba, du, dv, 0, 0);
  }

  public void vertex(
      float x, float y, float u, float v, int rgba, float du, float dv, float mu, float mv) {
    vertices
        .putFloat(x)
        .putFloat(y)
        .putFloat(u)
        .putFloat(v)
        .putInt(rgba)
        .putFloat(du)
        .putFloat(dv)
        .putFloat(mu)
        .putFloat(mv);
  }

  public void close() {
    MemoryUtil.memFree(vertices);
  }
}
