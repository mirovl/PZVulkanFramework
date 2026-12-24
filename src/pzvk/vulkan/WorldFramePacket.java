// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.*;

/** Bounded ordered world/model snapshots. Pins resident chunks until completion. */
final class WorldFramePacket implements AutoCloseable {
  record Contract(int framebuffer, int depthFormat, int width, int height) {
    Contract {
      if (width < 1 || height < 1 || !FullFrameMode.canvasBudget(width, height))
        throw new IllegalArgumentException("World canvas budget");
    }
  }

  record Op(
      boolean chunks,
      int first,
      int end,
      int vx,
      int vy,
      int vw,
      int vh,
      WorldD24ChunkPolicy.Proof depthProof) {
    Op(boolean chunks, int first, int end, int vx, int vy, int vw, int vh) {
      this(chunks, first, end, vx, vy, vw, vh, null);
    }
  }

  final Contract contract;
  final ActorBatchPacket actors;
  final List<WorldChunkRaster.Draw> chunks = new ArrayList<>();
  final List<Op> ops = new ArrayList<>();
  final Set<ChunkStore.Entry> pins = Collections.newSetFromMap(new IdentityHashMap<>());
  final Set<ChunkAssets.Asset> atlasPins = Collections.newSetFromMap(new IdentityHashMap<>());
  final Set<WorldBodyPair> bodyPins = Collections.newSetFromMap(new IdentityHashMap<>());
  boolean sealed, closed;
  int x = Integer.MAX_VALUE, y = Integer.MAX_VALUE, right, top;

  WorldFramePacket(Contract contract) {
    this.contract = contract;
    actors =
        new ActorBatchPacket(
            new ActorBatchPacket.Contract(
                contract.framebuffer,
                contract.depthFormat,
                contract.width,
                contract.height,
                0,
                0,
                contract.width,
                contract.height));
  }

  int vehicleLayers, wheelLayers;

  static void valid(ChunkStore.Entry e, FoundationDevice d) {
    if (e == null
        || !e.valid
        || e.color == null
        || e.depth == null
        || e.color.view == 0
        || e.color.sampledView == 0
        || e.depth.view == 0
        || e.color.context.device.address() != d.device.address()
        || e.color.context.queue.address() != d.queue.address())
      throw new IllegalArgumentException("Retired/foreign world chunk");
  }

  void bounds(int x, int y, int w, int h) {
    if (x < 0
        || y < 0
        || w < 1
        || h < 1
        || (long) x + w > contract.width
        || (long) y + h > contract.height)
      throw new IllegalArgumentException("World region bounds");
    this.x = Math.min(this.x, x);
    this.y = Math.min(this.y, y);
    right = Math.max(right, x + w);
    top = Math.max(top, y + h);
  }

  boolean fitsActors(ActorBatchPacket a) {
    return !closed
        && !sealed
        && ops.size() < 64
        && actors.layers.size() + a.layers.size() <= 32
        && (long) actors.bytes + a.bytes <= ActorBatchPacket.MAX_BYTES
        && actors.draws + a.draws <= 128
        && actors.sourcesFit(a.layers.stream().map(l -> l.textures).toList());
  }

  void addActors(ActorBatchPacket a) {
    if (!fitsActors(a)
        || a.layers.isEmpty()
        || a.contract.framebuffer() != contract.framebuffer
        || a.contract.depthFormat() != contract.depthFormat
        || a.contract.canvasW() != contract.width
        || a.contract.canvasH() != contract.height)
      throw new IllegalArgumentException("World actor budget/contract");
    for (var layer : a.layers)
      for (var texture : layer.textures.values()) ((ActorSceneImage) texture).valid();
    int first = actors.layers.size();
    bounds(a.x, a.y, a.width(), a.height());
    for (var layer : a.layers)
      for (var texture : layer.textures.values()) {
        var image = (ActorSceneImage) texture;
        if (image.atlas != null && atlasPins.add(image.atlas)) image.atlas.refs++;
        if (image.body != null) {
          image.body.valid(image.generation, image.contentVersion);
          if (bodyPins.add(image.body)) image.body.refs++;
        }
      }
    actors.layers.addAll(a.layers);
    actors.bytes += a.bytes;
    actors.draws += a.draws;
    actors.x = Math.min(actors.x, a.x);
    actors.y = Math.min(actors.y, a.y);
    actors.right = Math.max(actors.right, a.right);
    actors.top = Math.max(actors.top, a.top);
    ops.add(
        new Op(
            false,
            first,
            actors.layers.size(),
            a.contract.vx(),
            a.contract.vy(),
            a.contract.vw(),
            a.contract.vh()));
  }

  boolean fitsChunks(int count) {
    return !closed && !sealed && ops.size() < 64 && count > 0 && chunks.size() + count <= 128;
  }

  void addChunks(
      List<ChunkSceneGpu.Draw> list,
      int vw,
      int vh,
      ChunkSceneRegion region,
      FoundationDevice device) {
    if (!fitsChunks(list.size()) || vw < 1 || vh < 1 || vw > contract.width || vh > contract.height)
      throw new IllegalArgumentException("World chunk budget/viewport");
    var snapshot = new ArrayList<WorldChunkRaster.Draw>();
    for (var d : list) {
      valid(d.entry(), device);
      var q = d.quad();
      if (q.positions().length != 12
          || q.uvs().length != 12
          || q.colors().length != 6
          || d.matrix().length != 16
          || d.alphaFunc() < 512
          || d.alphaFunc() > 519
          || !Float.isFinite(d.alphaRef())) throw new IllegalArgumentException("World chunk input");
      for (float f : q.positions())
        if (!Float.isFinite(f)) throw new IllegalArgumentException("World chunk position");
      for (float f : q.uvs())
        if (!Float.isFinite(f)) throw new IllegalArgumentException("World chunk UV");
      if (!Float.isFinite(q.chunkDepth())) throw new IllegalArgumentException("World chunk depth");
      for (float f : d.matrix())
        if (!Float.isFinite(f)) throw new IllegalArgumentException("World chunk matrix");
      if (q.scissorX() < 0
          || q.scissorY() < 0
          || q.scissorW() < 0
          || q.scissorH() < 0
          || (long) q.scissorX() + q.scissorW() > contract.width
          || (long) q.scissorY() + q.scissorH() > contract.height)
        throw new IllegalArgumentException("World chunk scissor");
      snapshot.add(
          new WorldChunkRaster.Draw(
              d.entry(),
              new WorldTileDraw(
                  q.positions().clone(),
                  q.uvs().clone(),
                  q.colors().clone(),
                  q.chunkDepth(),
                  q.state(),
                  q.scissorX(),
                  q.scissorY(),
                  q.scissorW(),
                  q.scissorH(),
                  q.minLinear(),
                  q.magLinear(),
                  q.mipLinear()),
              d.matrix().clone(),
              d.alphaFunc(),
              d.alphaRef()));
    }
    var depthProof = contract.depthFormat == 35056 ? WorldD24ChunkPolicy.capture() : null;
    bounds(region.x(), region.y(), region.w(), region.h());
    int first = chunks.size();
    for (var d : snapshot) {
      if (pins.add(d.entry())) d.entry().refs++;
      chunks.add(d);
    }
    ops.add(new Op(true, first, chunks.size(), 0, 0, vw, vh, depthProof));
  }

  boolean usesStencil() {
    return actors.usesStencil();
  }

  int width() {
    return right - x;
  }

  int height() {
    return top - y;
  }

  boolean mixed() {
    return !chunks.isEmpty() && !actors.layers.isEmpty();
  }

  void seal() {
    if (closed || ops.isEmpty()) throw new IllegalStateException("Empty/closed world packet");
    sealed = true;
  }

  public void close() {
    if (closed) return;
    closed = true;
    actors.close();
    for (var e : pins) e.refs--;
    pins.clear();
    for (var asset : atlasPins) asset.refs--;
    atlasPins.clear();
    for (var pair : bodyPins) pair.refs--;
    bodyPins.clear();
    chunks.clear();
    ops.clear();
  }
}
