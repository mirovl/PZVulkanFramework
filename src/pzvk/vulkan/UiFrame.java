// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.MemoryUtil;

/**
 * Backend input, independent of PZ and OpenGL. Packed RGBA vertices use top-left pixel coordinates.
 */
public final class UiFrame implements AutoCloseable {
  public record State(
      boolean blend,
      int src,
      int dst,
      int srcA,
      int dstA,
      int equation,
      int colorMask,
      boolean stencil,
      int compare,
      int fail,
      int depthFail,
      int pass,
      int reference,
      int compareMask,
      int writeMask,
      int alphaFunc,
      float alphaRef) {}

  public record Draw(
      int first,
      int count,
      Object texture,
      State state,
      int clear,
      float r,
      float g,
      float b,
      float a) {}

  public final List<Draw> draws = new ArrayList<>();
  public final LinkedHashMap<Object, TextureSource> textures = new LinkedHashMap<>();

  public interface TextureSource {
    int width();

    int height();

    boolean linear();

    boolean repeat();

    boolean dynamic();

    default long revision() {
      return 0;
    }

    void read(ByteBuffer destination);
  }

  public final int width, height;
  public final ByteBuffer vertices;

  public UiFrame(int width, int height, int maxQuads) {
    this.width = width;
    this.height = height;
    vertices =
        MemoryUtil.memAlloc(Math.multiplyExact(Math.max(1, maxQuads), 120))
            .order(ByteOrder.nativeOrder());
  }

  public void vertex(float x, float y, float u, float v, int rgba) {
    vertices.putFloat(x).putFloat(y).putFloat(u).putFloat(v).putInt(rgba);
  }

  public void close() {
    MemoryUtil.memFree(vertices);
  }
}
