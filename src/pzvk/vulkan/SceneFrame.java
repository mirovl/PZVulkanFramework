// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.MemoryUtil;

/** Internal 3D submission packet. Owned by one job, never references a mutable game model. */
public final class SceneFrame implements AutoCloseable {
  public static final int STRIDE = 64, PARAM_FLOATS = 1052, PARAM_BYTES = PARAM_FLOATS * 4;

  public static final class Material {
    public final float[] values = new float[PARAM_FLOATS];
    NativeModelProgram nativeProgram;
    Object[] nativeTextures;
    ByteBuffer instanceData;
    int instanceCount = 1;

    public Material() {
      identity(0);
      identity(16);
      for (int i = 0; i < 60; i++) identity(32 + 16 * i);
      Arrays.fill(values, 992, 1000, 1);
      values[1040] = 1;
      values[1041] = .5f;
      values[1044] = values[1045] = 1;
      values[1048] = 519;
    }

    private void identity(int at) {
      for (int i = 0; i < 4; i++) values[at + i * 5] = 1;
    }

    public Material tint(float r, float g, float b, float a) {
      values[992] = r;
      values[993] = g;
      values[994] = b;
      values[995] = a;
      return this;
    }

    public Material ambient(float r, float g, float b) {
      values[996] = r;
      values[997] = g;
      values[998] = b;
      return this;
    }

    public Material unlit() {
      values[1046] = 1;
      return this;
    }

    public Material skinned() {
      values[1043] = 1;
      return this;
    }
  }

  public record StencilFace(
      int func, int ref, int compareMask, int writeMask, int fail, int depthFail, int pass) {}

  public record Stencil(StencilFace front, StencilFace back) {}

  /** Per-draw scissor (sx/sy/sw/sh). sw&lt;0 means use the frame scissor. */
  public record Draw(
      int first,
      int count,
      Object texture,
      TileFrame.State state,
      Material material,
      int cull,
      int frontFace,
      Stencil stencil,
      int sx,
      int sy,
      int sw,
      int sh) {
    public Draw(
        int first,
        int count,
        Object texture,
        TileFrame.State state,
        Material material,
        int cull,
        int frontFace,
        Stencil stencil) {
      this(first, count, texture, state, material, cull, frontFace, stencil, -1, -1, -1, -1);
    }

    public Draw(
        int first,
        int count,
        Object texture,
        TileFrame.State state,
        Material material,
        int cull,
        int frontFace) {
      this(first, count, texture, state, material, cull, frontFace, null);
    }

    public boolean hasScissor() {
      return sw >= 0;
    }
  }

  public final List<Draw> draws = new ArrayList<>();
  public final Map<Object, UiFrame.TextureSource> textures = new LinkedHashMap<>();
  public int sx, sy, sw, sh;
  public final int width, height;
  public final ByteBuffer vertices;
  private boolean borrowed;

  public SceneFrame(int w, int h, int vertexCount) {
    if (w < 1 || h < 1 || w > 4096 || h > 4096 || vertexCount < 1 || vertexCount > 1_000_000)
      throw new IllegalArgumentException("Scene budget");
    width = w;
    height = h;
    sw = w;
    sh = h;
    vertices =
        MemoryUtil.memAlloc(Math.multiplyExact(vertexCount, STRIDE)).order(ByteOrder.nativeOrder());
  }

  SceneFrame(int w, int h, ByteBuffer mesh) {
    width = w;
    height = h;
    sw = w;
    sh = h;
    vertices = mesh.duplicate().order(ByteOrder.nativeOrder());
    borrowed = true;
  }

  public void vertex(float x, float y, float z, float nx, float ny, float nz, float u, float v) {
    vertices
        .putFloat(x)
        .putFloat(y)
        .putFloat(z)
        .putFloat(nx)
        .putFloat(ny)
        .putFloat(nz)
        .putFloat(u)
        .putFloat(v);
    vertices
        .putFloat(1)
        .putFloat(0)
        .putFloat(0)
        .putFloat(0)
        .putFloat(0)
        .putFloat(0)
        .putFloat(0)
        .putFloat(0);
  }

  public void validate() {
    if (sx < 0 || sy < 0 || sw < 0 || sh < 0 || (long) sx + sw > width || (long) sy + sh > height)
      throw new IllegalArgumentException("Scene scissor");
    if (vertices.remaining() % STRIDE != 0)
      throw new IllegalArgumentException("3D vertex alignment");
    int n = vertices.remaining() / STRIDE;
    BitSet rawExtraUv = new BitSet(n), boneRequired = new BitSet(n);
    for (var d : draws) {
      if (d.first() < 0 || d.count() < 0 || d.count() % 3 != 0 || (long) d.first() + d.count() > n)
        throw new IllegalArgumentException("3D draw range");
      if (d.hasScissor()
          && (d.sx() < 0
              || d.sy() < 0
              || d.sw() < 0
              || d.sh() < 0
              || (long) d.sx() + d.sw() > width
              || (long) d.sy() + d.sh() > height))
        throw new IllegalArgumentException("3D draw scissor");
      (WorldPrograms.rawExtraUv(d.material().nativeProgram) ? rawExtraUv : boneRequired)
          .set(d.first(), d.first() + d.count());
      for (float f : d.material().values)
        if (!Float.isFinite(f)) throw new IllegalArgumentException("Nonfinite 3D material");
    }
    for (int at = vertices.position(); at < vertices.limit(); at += STRIDE) {
      for (int f = 0; f < 16; f++) {
        float value = vertices.getFloat(at + f * 4);
        if (!Float.isFinite(value)) throw new IllegalArgumentException("Nonfinite 3D vertex");
        if (f >= 12
            && (!rawExtraUv.get((at - vertices.position()) / STRIDE)
                || boneRequired.get((at - vertices.position()) / STRIDE))
            && (value < 0 || value >= 60 || value != (int) value))
          throw new IllegalArgumentException("Bone index outside palette");
      }
    }
  }

  public void close() {
    if (!borrowed) MemoryUtil.memFree(vertices);
  }
}
