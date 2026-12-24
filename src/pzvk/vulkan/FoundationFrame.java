// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.util.*;

/** Immutable CPU input. Identifiers belong to the asset system, never to OpenGL. */
public final class FoundationFrame {
  public static final int STRIDE = 64, PARAM_FLOATS = 1052, MAX_DRAWS = 128;
  public static final int MAX_UPLOAD = 16 * 1024 * 1024;

  public enum Kind {
    TEXTURE,
    MESH,
    TARGET
  }

  public record Ref(Kind kind, String asset, long generation) {
    public Ref {
      Objects.requireNonNull(kind);
      if (asset == null || asset.isBlank() || asset.length() > 256 || generation < 1)
        throw new IllegalArgumentException("Invalid asset reference");
    }

    String key() {
      return kind + ":" + asset;
    }
  }

  public sealed interface Change permits Texture, Mesh, Target, Delete {
    Ref ref();

    int bytes();
  }

  public static final class Texture implements Change {
    public final Ref ref;
    public final int width, height;
    public final boolean linear, repeat;
    private final List<byte[]> levels;
    final boolean binaryAlpha;

    public Texture(Ref ref, int w, int h, boolean linear, boolean repeat, List<byte[]> mipLevels) {
      requireKind(ref, Kind.TEXTURE);
      dimensions(w, h);
      Objects.requireNonNull(mipLevels);
      if (mipLevels.isEmpty()
          || mipLevels.size() > 1 + (31 - Integer.numberOfLeadingZeros(Math.max(w, h))))
        throw new IllegalArgumentException("Invalid mip count");
      long total = 0;
      int mw = w, mh = h;
      for (byte[] level : mipLevels) {
        if (level == null || level.length != (long) mw * mh * 4)
          throw new IllegalArgumentException("RGBA mip size");
        total += level.length;
        mw = Math.max(1, mw / 2);
        mh = Math.max(1, mh / 2);
      }
      if (total > MAX_UPLOAD) throw new IllegalArgumentException("Texture upload budget");
      this.ref = ref;
      width = w;
      height = h;
      this.linear = linear;
      this.repeat = repeat;
      levels = mipLevels.stream().map(byte[]::clone).toList();
      boolean binary = true;
      for (byte[] level : levels)
        for (int i = 3; i < level.length; i += 4)
          if (level[i] != 0 && level[i] != (byte) 255) {
            binary = false;
            break;
          }
      binaryAlpha = binary;
    }

    public Ref ref() {
      return ref;
    }

    public int bytes() {
      return levels.stream().mapToInt(a -> a.length).sum();
    }

    int levelCount() {
      return levels.size();
    }

    void copyTo(ByteBuffer dest) {
      for (byte[] b : levels) dest.put(b);
    }
  }

  public static final class Mesh implements Change {
    public final Ref ref;
    public final int vertices;
    private final byte[] data;

    public Mesh(Ref ref, ByteBuffer source) {
      requireKind(ref, Kind.MESH);
      Objects.requireNonNull(source);
      int n = source.remaining();
      if (n == 0 || n % STRIDE != 0 || n > MAX_UPLOAD)
        throw new IllegalArgumentException("Mesh size");
      ByteBuffer b = source.duplicate().order(ByteOrder.nativeOrder());
      for (int at = b.position(); at < b.limit(); at += STRIDE)
        for (int f = 0; f < 16; f++) {
          float v = b.getFloat(at + f * 4);
          if (!Float.isFinite(v) || (f >= 12 && (v < 0 || v >= 60 || v != (int) v)))
            throw new IllegalArgumentException("Mesh component / bone index");
        }
      this.ref = ref;
      vertices = n / STRIDE;
      data = new byte[n];
      b.get(data);
    }

    public Ref ref() {
      return ref;
    }

    public int bytes() {
      return data.length;
    }

    void copyTo(ByteBuffer dest) {
      dest.put(data);
    }
  }

  public record Target(Ref ref, int width, int height, boolean linear) implements Change {
    public Target(Ref ref, int width, int height) {
      this(ref, width, height, false);
    }

    public Target {
      requireKind(ref, Kind.TARGET);
      dimensions(width, height);
    }

    public int bytes() {
      return 0;
    }
  }

  public record Delete(Ref ref) implements Change {
    public Delete {
      Objects.requireNonNull(ref);
    }

    public int bytes() {
      return 0;
    }
  }

  /** Exact shader ABI shared with scene.vert/frag. Copy once, never retain game-owned arrays. */
  public static final class Material {
    private final float[] values;

    public Material(float[] values) {
      if (values.length != PARAM_FLOATS) throw new IllegalArgumentException("Material layout");
      for (float f : values)
        if (!Float.isFinite(f)) throw new IllegalArgumentException("Nonfinite material");
      this.values = values.clone();
    }

    public static float[] defaults() {
      float[] v = new float[PARAM_FLOATS];
      for (int m = 0; m < 62; m++) for (int i = 0; i < 4; i++) v[m * 16 + i * 5] = 1;
      Arrays.fill(v, 992, 1000, 1);
      v[1040] = 1;
      v[1041] = .5f;
      v[1044] = v[1045] = 1;
      v[1048] = 519;
      return v;
    }

    void copyTo(ByteBuffer dest, int offset) {
      for (int i = 0; i < values.length; i++) dest.putFloat(offset + i * 4, values[i]);
    }

    boolean opaqueAlpha() {
      return values[995] == 1f;
    }
  }

  public enum Stencil {
    OFF,
    WRITE_ONE,
    TEST_ONE
  }

  public enum Composite {
    NONE,
    BLIT,
    OVERLAY,
    TINT,
    HUE,
    DIRT,
    BODY_MASK,
    BODY_MASK_HUE,
    BODY_MASK_TINT,
    ADD_HOLE,
    REMOVE_HOLE,
    BLOOD;

    public boolean masked() {
      return this == OVERLAY || ordinal() >= DIRT.ordinal();
    }

    public boolean overlay() {
      return this == OVERLAY || this == DIRT || this == BLOOD;
    }
  }

  public enum Cull {
    NONE,
    FRONT,
    BACK
  }

  /** Native Vulkan comparison numbering; no GL constants or GL state queries. */
  public record State(
      boolean blend,
      boolean depthTest,
      boolean depthWrite,
      Stencil stencil,
      boolean straightAlpha,
      boolean strictDepth,
      boolean copyTexture,
      Composite composite,
      Cull cull) {
    public State(
        boolean blend,
        boolean depthTest,
        boolean depthWrite,
        Stencil stencil,
        boolean straightAlpha,
        boolean strictDepth,
        boolean copyTexture,
        Composite composite) {
      this(
          blend,
          depthTest,
          depthWrite,
          stencil,
          straightAlpha,
          strictDepth,
          copyTexture,
          composite,
          Cull.NONE);
    }

    public State(
        boolean blend,
        boolean depthTest,
        boolean depthWrite,
        Stencil stencil,
        boolean straightAlpha,
        boolean strictDepth,
        boolean copyTexture) {
      this(
          blend,
          depthTest,
          depthWrite,
          stencil,
          straightAlpha,
          strictDepth,
          copyTexture,
          Composite.NONE);
    }

    public State(boolean blend, boolean depthTest, boolean depthWrite, Stencil stencil) {
      this(blend, depthTest, depthWrite, stencil, false, false, false);
    }

    public State(
        boolean blend,
        boolean depthTest,
        boolean depthWrite,
        Stencil stencil,
        boolean straightAlpha,
        boolean strictDepth) {
      this(blend, depthTest, depthWrite, stencil, straightAlpha, strictDepth, false);
    }

    public State {
      Objects.requireNonNull(stencil);
      Objects.requireNonNull(composite);
      Objects.requireNonNull(cull);
      if (composite != Composite.NONE
          && (depthTest
              || depthWrite
              || stencil != Stencil.OFF
              || copyTexture
              || !blend
              || cull != Cull.NONE)) throw new IllegalArgumentException("Invalid compositor state");
    }

    public static final State OPAQUE = new State(false, true, true, Stencil.OFF);
    public static final State COPY =
        new State(false, false, false, Stencil.OFF, false, false, true);

    public static State composite(Composite c) {
      if (c == Composite.NONE) throw new IllegalArgumentException("Composition required");
      return new State(true, false, false, Stencil.OFF, false, false, false, c);
    }
  }

  public record Draw(
      Ref mesh, Ref image, int first, int count, Material material, State state, Ref mask) {
    public Draw(Ref mesh, Ref image, int first, int count, Material material, State state) {
      this(mesh, image, first, count, material, state, null);
    }

    public Draw {
      requireKind(mesh, Kind.MESH);
      Objects.requireNonNull(material);
      Objects.requireNonNull(state);
      if (image == null || (image.kind() != Kind.TEXTURE && image.kind() != Kind.TARGET))
        throw new IllegalArgumentException("Explicit texture or target required");
      if (mask != null && mask.kind() != Kind.TEXTURE && mask.kind() != Kind.TARGET)
        throw new IllegalArgumentException("Invalid mask resource");
      if (state.composite().masked() && mask == null)
        throw new IllegalArgumentException("Overlay mask required");
      if (first < 0 || count < 1 || count % 3 != 0 || (long) first + count > MAX_UPLOAD / STRIDE)
        throw new IllegalArgumentException("Draw range");
    }
  }

  public record Viewport(int x, int y, int width, int height) {
    public Viewport {
      dimensions(width, height);
      if (x < -4096 || y < -4096 || x > 4096 || y > 4096)
        throw new IllegalArgumentException("Viewport offset");
    }
  }

  /** Copy a complete destination from a source target region, including depth/stencil. */
  public record Crop(Ref source, int x, int y) {
    public Crop {
      requireKind(source, Kind.TARGET);
      if (x < 0 || y < 0 || x > 4096 || y > 4096) throw new IllegalArgumentException("Crop origin");
    }
  }

  /** One exact screen-space image, with per-pixel depth; no resampling or alpha flattening. */
  public record Sprite(Ref source, int x, int y) {
    public Sprite {
      requireKind(source, Kind.TARGET);
      if (x < -4096 || y < -4096 || x > 4096 || y > 4096)
        throw new IllegalArgumentException("Sprite origin");
    }
  }

  public record Pass(
      Ref target, List<Draw> draws, Viewport viewport, Crop crop, Sprite sprite, boolean load) {
    public Pass(Ref target, List<Draw> draws, Viewport viewport, Crop crop) {
      this(target, draws, viewport, crop, null, false);
    }

    public Pass(Ref target, List<Draw> draws, Viewport viewport) {
      this(target, draws, viewport, null);
    }

    public Pass(Ref target, List<Draw> draws) {
      this(target, draws, null);
    }

    public static Pass crop(Ref target, Ref source, int x, int y) {
      return new Pass(target, List.of(), null, new Crop(source, x, y));
    }

    public static Pass load(Ref target, List<Draw> draws, Viewport viewport) {
      return new Pass(target, draws, viewport, null, null, true);
    }

    static Pass sprite(Ref target, Ref source, int x, int y) {
      return new Pass(target, List.of(), null, null, new Sprite(source, x, y), true);
    }

    public Pass {
      requireKind(target, Kind.TARGET);
      draws = List.copyOf(draws);
      if (draws.size() > MAX_DRAWS) throw new IllegalArgumentException("Pass draw budget");
      if (crop != null
          && (!draws.isEmpty()
              || viewport != null
              || target.equals(crop.source())
              || load
              || sprite != null)) throw new IllegalArgumentException("Invalid crop pass");
      if (sprite != null
          && (!draws.isEmpty() || viewport != null || !load || target.equals(sprite.source())))
        throw new IllegalArgumentException("Invalid sprite pass");
    }
  }

  public final List<Change> changes;
  public final List<Pass> passes;
  public final int uploadBytes, drawCount;

  public FoundationFrame(List<Change> changes, List<Pass> passes) {
    this.changes = List.copyOf(changes);
    this.passes = List.copyOf(passes);
    if (changes.size() > 128 || passes.size() > 16)
      throw new IllegalArgumentException("Command budget");
    long bytes = changes.stream().mapToLong(Change::bytes).sum();
    int draws = passes.stream().mapToInt(p -> p.draws.size() + (p.sprite != null ? 1 : 0)).sum();
    if (bytes > MAX_UPLOAD || draws > MAX_DRAWS) throw new IllegalArgumentException("Frame budget");
    uploadBytes = (int) bytes;
    drawCount = draws;
  }

  static void requireKind(Ref r, Kind k) {
    if (r == null || r.kind() != k) throw new IllegalArgumentException("Expected " + k);
  }

  static void dimensions(int w, int h) {
    if (w < 1 || h < 1 || w > 4096 || h > 4096)
      throw new IllegalArgumentException("Dimensions outside 1..4096");
  }
}
