// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.util.*;

/** Immutable bounded CPU snapshots. No mutable game objects or GL source images. */
final class ActorBatchPacket implements AutoCloseable {
  static final int MAX_LAYERS = 32, MAX_BYTES = 16 * 1024 * 1024;

  record Contract(
      int framebuffer, int depthFormat, int canvasW, int canvasH, int vx, int vy, int vw, int vh) {}

  static final class Layer {
    final byte[] mesh;
    final List<SceneFrame.Draw> draws;
    final Map<Object, UiFrame.TextureSource> textures;
    final int x, y, w, h, sx, sy, sw, sh;
    final boolean style;
    final WorldD24FloatProfile.DrawState floatDepthState;

    Layer(SceneFrame f, int x, int y, boolean style) {
      this(f, x, y, style, null);
    }

    Layer(
        SceneFrame f, int x, int y, boolean style, WorldD24FloatProfile.DrawState floatDepthState) {
      this.floatDepthState = floatDepthState;
      if (f.textures.size() > 127
          || f.vertices.remaining() > MAX_BYTES
          || f.draws.isEmpty()
          || f.draws.size() > 128) throw new IllegalArgumentException("Actor batch layer budget");
      f.validate();
      for (var image : f.textures.values()) {
        if (!(image instanceof ActorSceneImage own))
          throw new IllegalArgumentException("Actor batch requires owned Vulkan sources");
        own.valid();
      }
      this.x = x;
      this.y = y;
      w = f.width;
      h = f.height;
      sx = f.sx;
      sy = f.sy;
      sw = f.sw;
      sh = f.sh;
      this.style = style && (long) w * h <= 128L * 128;
      mesh = new byte[f.vertices.remaining()];
      f.vertices.duplicate().get(mesh);
      textures = Map.copyOf(f.textures);
      var list = new ArrayList<SceneFrame.Draw>();
      for (var d : f.draws) {
        if (d.texture() != null && !f.textures.containsKey(d.texture()))
          throw new IllegalArgumentException("Actor texture missing before admission");
        if (d.material().nativeProgram != null
            && (d.material().nativeTextures == null
                || d.material().nativeTextures.length != d.material().nativeProgram.samplers.size()
                || java.util.Arrays.stream(d.material().nativeTextures)
                    .anyMatch(k -> !f.textures.containsKey(k))))
          throw new IllegalArgumentException("Native samplers missing before admission");
        if ((d.material().nativeProgram != null && !WorldPrograms.owns(d.material().nativeProgram))
            || d.material().instanceData != null
            || d.material().instanceCount != 1)
          throw new IllegalArgumentException("Unsupported actor batch material");
        WorldStencil.valid(d.stencil());
        var m = new SceneFrame.Material();
        System.arraycopy(d.material().values, 0, m.values, 0, m.values.length);
        m.nativeProgram = d.material().nativeProgram;
        m.nativeTextures =
            d.material().nativeTextures == null ? null : d.material().nativeTextures.clone();
        list.add(
            new SceneFrame.Draw(
                d.first(),
                d.count(),
                d.texture(),
                d.state(),
                m,
                d.cull(),
                d.frontFace(),
                d.stencil(),
                d.sx(),
                d.sy(),
                d.sw(),
                d.sh()));
      }
      draws = List.copyOf(list);
    }
  }

  final Contract contract;
  final ArrayList<Layer> layers = new ArrayList<>();
  int bytes, draws, x = Integer.MAX_VALUE, y = Integer.MAX_VALUE, right, top;
  SceneFrame packed;
  boolean closed;

  ActorBatchPacket(Contract c) {
    contract = c;
    if (c.vw < 1
        || c.vh < 1
        || c.vw > 8192
        || c.vh > 8192
        || c.canvasW < 1
        || c.canvasH < 1
        || !FullFrameMode.canvasBudget(c.canvasW, c.canvasH))
      throw new IllegalArgumentException("Actor batch canvas budget");
  }

  boolean usesStencil() {
    return layers.stream().anyMatch(l -> l.draws.stream().anyMatch(d -> d.stencil() != null));
  }

  boolean fits(SceneFrame f) {
    return !closed
        && packed == null
        && layers.size() < MAX_LAYERS
        && bytes + (long) f.vertices.remaining() <= MAX_BYTES
        && draws + f.draws.size() <= 128
        && sourcesFit(java.util.List.of(f.textures));
  }

  boolean sourcesFit(java.util.List<java.util.Map<Object, UiFrame.TextureSource>> extra) {
    var all = new java.util.HashMap<Object, UiFrame.TextureSource>();
    for (var l : layers)
      for (var e : l.textures.entrySet()) {
        var old = all.putIfAbsent(e.getKey(), e.getValue());
        if (old != null && !same(old, e.getValue())) return false;
      }
    for (var map : extra)
      for (var e : map.entrySet()) {
        var old = all.putIfAbsent(e.getKey(), e.getValue());
        if (old != null && !same(old, e.getValue())) return false;
      }
    return all.size() <= 127;
  }

  void add(SceneFrame f, int x, int y, boolean style) {
    if (!fits(f)
        || x < 0
        || y < 0
        || (long) x + f.width > contract.canvasW
        || (long) y + f.height > contract.canvasH)
      throw new IllegalArgumentException("Actor batch packet bounds/budget");
    var layer =
        new Layer(
            f,
            x,
            y,
            style,
            contract.depthFormat == 35056 ? WorldD24FloatProfile.captureDrawState() : null);
    layers.add(layer);
    bytes += layer.mesh.length;
    draws += layer.draws.size();
    this.x = Math.min(this.x, x);
    this.y = Math.min(this.y, y);
    right = Math.max(right, x + f.width);
    top = Math.max(top, y + f.height);
  }

  int width() {
    return right - x;
  }

  int height() {
    return top - y;
  }

  SceneFrame pack() {
    if (closed) throw new IllegalStateException("Closed actor batch");
    if (packed != null) return packed;
    if (layers.isEmpty()) throw new IllegalArgumentException("Empty actor batch");
    var result = new SceneFrame(contract.canvasW, contract.canvasH, Math.max(1, bytes / 64));
    try {
      int first = 0;
      for (var l : layers) {
        result.vertices.put(l.mesh);
        for (var entry : l.textures.entrySet()) {
          var old = result.textures.putIfAbsent(entry.getKey(), entry.getValue());
          if (entry.getValue() instanceof ActorSceneImage own) own.valid();
          if (old != null && !same(old, entry.getValue()))
            throw new IllegalArgumentException("Texture generation changed within actor batch");
        }
        for (var d : l.draws) {
          int sx = d.hasScissor() ? d.sx() : l.sx,
              sy = d.hasScissor() ? d.sy() : l.sy,
              sw = d.hasScissor() ? d.sw() : l.sw,
              sh = d.hasScissor() ? d.sh() : l.sh;
          result.draws.add(
              new SceneFrame.Draw(
                  first + d.first(),
                  d.count(),
                  d.texture(),
                  d.state(),
                  d.material(),
                  d.cull(),
                  d.frontFace(),
                  d.stencil(),
                  l.x + sx,
                  l.y + sy,
                  sw,
                  sh));
        }
        first += l.mesh.length / 64;
      }
      result.vertices.flip();
      result.validate();
      packed = result;
      return result;
    } catch (Throwable e) {
      result.close();
      throw e;
    }
  }

  static boolean same(UiFrame.TextureSource a, UiFrame.TextureSource b) {
    return a == b
        || (a instanceof ActorSceneImage x
            && b instanceof ActorSceneImage y
            && x.view == y.view
            && x.generation == y.generation
            && x.body == y.body
            && x.depthPlane == y.depthPlane
            && x.contentVersion == y.contentVersion
            && x.layout == y.layout
            && x.linear == y.linear
            && x.repeat == y.repeat
            && x.minLinear == y.minLinear
            && x.mipLinear == y.mipLinear
            && x.levels == y.levels);
  }

  public void close() {
    closed = true;
    if (packed != null) {
      packed.close();
      packed = null;
    }
    layers.clear();
  }
}
