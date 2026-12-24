// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.util.*;
import org.lwjgl.opengl.GL11;
import org.lwjgl.system.MemoryUtil;

/**
 * Batches ordered same-destination DirectModels draws into one GL↔VK round-trip. Stays valid after
 * leaving the OpenGL hybrid: one SceneFrame submit, not per-mesh sync. Pending must never survive
 * past a failed flush while later draws (native or Vulkan) continue — a delayed body copyOut after
 * pants/hair already drew overwrites clothing and desyncs pose.
 */
final class ModelCompositor {
  static final int MAX_DRAWS = Math.max(1, Integer.getInteger("pz.vulkan.modelBatchDraws", 32));
  static final long MAX_AREA = 4_194_304L;
  static final int MAX_VERTICES =
      Math.max(3, Integer.getInteger("pz.vulkan.modelBatchVertices", 200_000));

  /**
   * Extra glFinish retries when a slot is busy so we do not reorder past native/Vulkan clothing.
   */
  static final int FLUSH_RETRIES =
      Math.max(1, Integer.getInteger("pz.vulkan.modelBatchFlushRetries", 32));

  static final ModelCompositor INSTANCE = new ModelCompositor();
  static final boolean MULTI_TEXTURE = !Boolean.getBoolean("pz.vulkan.modelMultiTextureOff");
  static final long MAX_TEXTURE_BYTES = 16L * 1024 * 1024;

  record Pass(int first, int end, int x, int y, int w, int h, boolean pixelize) {}

  private static final class Entry {
    final ByteBuffer mesh;
    final int count;
    final SceneFrame.Material material;
    final ModelRegion.Rect region;
    final int ox, oy, ow, oh, left, bottom, right, top, cull, frontFace, textureIndex;
    final TileFrame.State state;
    final SceneFrame.Stencil stencil;
    final boolean isStatic;

    Entry(
        ByteBuffer mesh,
        int count,
        SceneFrame.Material material,
        ModelRegion.Rect region,
        int ox,
        int oy,
        int ow,
        int oh,
        int left,
        int bottom,
        int right,
        int top,
        TileFrame.State state,
        int cull,
        int frontFace,
        SceneFrame.Stencil stencil,
        boolean isStatic,
        int textureIndex) {
      this.mesh = mesh;
      this.count = count;
      this.material = material;
      this.region = region;
      this.ox = ox;
      this.oy = oy;
      this.ow = ow;
      this.oh = oh;
      this.left = left;
      this.bottom = bottom;
      this.right = right;
      this.top = top;
      this.state = state;
      this.cull = cull;
      this.frontFace = frontFace;
      this.stencil = stencil;
      this.isStatic = isStatic;
      this.textureIndex = textureIndex;
    }
  }

  private final ArrayList<Entry> pending = new ArrayList<>(MAX_DRAWS);
  private final ArrayList<NativeModelTexture> textures = new ArrayList<>();
  private int destination = -1,
      depthFormat,
      depthW,
      depthH,
      source,
      tw,
      th,
      levels,
      pendingVerts,
      viewportW,
      viewportH;
  private boolean minLinear, magLinear, mipLinear, repeat;
  private long batches, batchedDraws, flushStalls, multiBatches, textureBoundariesSaved;

  private ModelCompositor() {}

  String status() {
    return "batches="
        + batches
        + " batchedDraws="
        + batchedDraws
        + " pending="
        + pending.size()
        + " flushStalls="
        + flushStalls
        + " multiBatches="
        + multiBatches
        + " textureBoundariesSaved="
        + textureBoundariesSaved;
  }

  boolean empty() {
    return pending.isEmpty();
  }

  void clear() {
    for (var e : pending) MemoryUtil.memFree(e.mesh);
    pending.clear();
    textures.clear();
    pendingVerts = 0;
    destination = -1;
  }

  /** true → skip native; false → caller falls back to GL. */
  boolean offer(
      ModelInterop context,
      int destination,
      int depthFormat,
      int depthW,
      int depthH,
      int source,
      int tw,
      int th,
      int levels,
      boolean minLinear,
      boolean magLinear,
      boolean mipLinear,
      boolean repeat,
      ByteBuffer meshData,
      int count,
      SceneFrame.Material uncropped,
      ModelRegion.Rect region,
      int ox,
      int oy,
      int ow,
      int oh,
      int left,
      int bottom,
      int right,
      int top,
      TileFrame.State state,
      int cull,
      int frontFace,
      SceneFrame.Stencil stencil,
      boolean isStatic,
      int viewportW,
      int viewportH) {
    if (count < 3 || count % 3 != 0 || meshData.remaining() != count * SceneFrame.STRIDE)
      return false;
    if ((long) region.width() * region.height() > MAX_AREA) return false;
    int clipL = Math.max(left, region.x()),
        clipB = Math.max(bottom, region.y()),
        clipR = Math.min(right, region.x() + region.width()),
        clipT = Math.min(top, region.y() + region.height());
    if (clipR <= clipL || clipT <= clipB) return false;
    var texture =
        new NativeModelTexture(source, tw, th, levels, minLinear, magLinear, mipLinear, repeat);
    if (!compatible(destination, depthFormat, depthW, depthH, texture, region)) {
      // Must finish the previous batch before this draw (or native fallback) continues.
      if (!flushBlocking(context)) return false;
    }
    if (pending.isEmpty() && !DirectModels.allowRoundTrip()) return false;
    if (!pending.isEmpty()
        && (pending.size() >= MAX_DRAWS || pendingVerts + count > MAX_VERTICES || !fits(region))) {
      if (!flushBlocking(context)) return false;
      if (!DirectModels.allowRoundTrip()) return false;
    }
    ByteBuffer copy = MemoryUtil.memAlloc(meshData.remaining()).order(ByteOrder.nativeOrder());
    MemoryUtil.memCopy(
        MemoryUtil.memAddress(meshData), MemoryUtil.memAddress(copy), meshData.remaining());
    copy.limit(meshData.remaining());
    int index = textures.indexOf(texture);
    if (index < 0) {
      index = textures.size();
      textures.add(texture);
    }
    pending.add(
        new Entry(
            copy, count, uncropped, region, ox, oy, ow, oh, left, bottom, right, top, state, cull,
            frontFace, stencil, isStatic, index));
    this.destination = destination;
    this.depthFormat = depthFormat;
    this.depthW = depthW;
    this.depthH = depthH;
    var first = textures.get(0);
    this.source = first.id();
    this.tw = first.width();
    this.th = first.height();
    this.levels = first.levels();
    this.minLinear = first.minLinear();
    this.magLinear = first.magLinear();
    this.mipLinear = first.mipLinear();
    this.repeat = first.repeat();
    this.viewportW = viewportW;
    this.viewportH = viewportH;
    pendingVerts += count;
    return true;
  }

  private boolean compatible(
      int destination,
      int depthFormat,
      int depthW,
      int depthH,
      NativeModelTexture texture,
      ModelRegion.Rect region) {
    if (pending.isEmpty()) return true;
    if (this.destination != destination
        || this.depthFormat != depthFormat
        || this.depthW != depthW
        || this.depthH != depthH) return false;
    if (textures.size() == 1 && textures.get(0).equals(texture)) return true;
    if (!MULTI_TEXTURE) return false;
    // Old texture-run boundaries survive as Vulkan subpasses, including their
    // individual pixelization coverage. Only cross-API transfers are combined.
    if (textures.contains(texture)) return true;
    if (textures.size() >= NativeModelTexture.KEYS.length) return false;
    long bytes = texture.bytes();
    for (var t : textures) bytes += t.bytes();
    return bytes <= MAX_TEXTURE_BYTES;
  }

  private boolean fits(ModelRegion.Rect region) {
    int minX = region.x(),
        minY = region.y(),
        maxX = region.x() + region.width(),
        maxY = region.y() + region.height();
    for (var e : pending) {
      minX = Math.min(minX, e.region.x());
      minY = Math.min(minY, e.region.y());
      maxX = Math.max(maxX, e.region.x() + e.region.width());
      maxY = Math.max(maxY, e.region.y() + e.region.height());
    }
    int w = maxX - minX, h = maxY - minY;
    return w >= 1 && h >= 1 && w <= 4096 && h <= 4096 && (long) w * h <= MAX_AREA;
  }

  private List<Pass> passes(int originX, int originY) {
    var result = new ArrayList<Pass>();
    for (int first = 0; first < pending.size(); ) {
      int end = first + 1, index = pending.get(first).textureIndex;
      while (end < pending.size() && pending.get(end).textureIndex == index) end++;
      int l = Integer.MAX_VALUE,
          b = Integer.MAX_VALUE,
          r = Integer.MIN_VALUE,
          t = Integer.MIN_VALUE;
      boolean opaqueMask = true;
      for (int i = first; i < end; i++) {
        var e = pending.get(i);
        l = Math.min(l, e.region.x());
        b = Math.min(b, e.region.y());
        r = Math.max(r, e.region.x() + e.region.width());
        t = Math.max(t, e.region.y() + e.region.height());
        opaqueMask &= e.state.colorMask() == 15;
      }
      result.add(
          new Pass(
              first,
              end,
              l - originX,
              b - originY,
              r - l,
              t - b,
              RenderSettings.pixelModels()
                  && opaqueMask
                  && (long) (r - l) * (t - b) <= 128L * 128L));
      first = end;
    }
    return result;
  }

  /** Flush with GPU sync retries so pending cannot reorder past later clothing/hair draws. */
  boolean flushBlocking(ModelInterop context) {
    if (pending.isEmpty()) return true;
    for (int attempt = 0; attempt < FLUSH_RETRIES; attempt++) {
      if (flush(context)) return true;
      if (pending.isEmpty()) return false; // hard failure already cleared
      flushStalls++;
      GL11.glFinish();
    }
    DirectModels.noteFallback("model batch flush stall");
    clear();
    return false;
  }

  /**
   * Submit pending draws as one round-trip. Keeps pending on slot miss so a later retry can
   * succeed.
   */
  boolean flush(ModelInterop context) {
    if (pending.isEmpty()) return true;
    if (context == null) {
      clear();
      return false;
    }
    // ModelInterop is bound to the GL RenderThread; UIManager/hud must not submit.
    if (context.owner != Thread.currentThread()) return false;
    try {
      int minX = Integer.MAX_VALUE,
          minY = Integer.MAX_VALUE,
          maxX = Integer.MIN_VALUE,
          maxY = Integer.MIN_VALUE,
          totalVerts = 0;
      for (var e : pending) {
        minX = Math.min(minX, e.region.x());
        minY = Math.min(minY, e.region.y());
        maxX = Math.max(maxX, e.region.x() + e.region.width());
        maxY = Math.max(maxY, e.region.y() + e.region.height());
        totalVerts += e.count;
      }
      int uw = maxX - minX, uh = maxY - minY;
      if (uw < 1 || uh < 1 || uw > 4096 || uh > 4096 || (long) uw * uh > MAX_AREA) {
        clear();
        return false;
      }
      var extra = textures.subList(1, textures.size()).toArray(NativeModelTexture[]::new);
      var slot = context.acquire(uw, uh, depthFormat, tw, th, levels, extra);
      if (slot == null) {
        GL11.glFinish();
        slot = context.acquire(uw, uh, depthFormat, tw, th, levels, extra);
      }
      if (slot == null) {
        DirectModels.noteBatchSlotMiss();
        return false;
      }
      ByteBuffer combined =
          MemoryUtil.memAlloc(totalVerts * SceneFrame.STRIDE).order(ByteOrder.nativeOrder());
      try (SceneFrame frame = new SceneFrame(uw, uh, combined)) {
        int first = 0, staticCount = 0, skinCount = 0;
        for (var e : pending) {
          MemoryUtil.memCopy(
              MemoryUtil.memAddress(e.mesh),
              MemoryUtil.memAddress(combined) + (long) first * SceneFrame.STRIDE,
              e.mesh.remaining());
          var material = copyMaterial(e.material);
          ModelRegion.crop(
              material, e.ox, e.oy, e.ow, e.oh, new ModelRegion.Rect(minX, minY, uw, uh));
          int left = Math.max(e.left, e.region.x()),
              bottom = Math.max(e.bottom, e.region.y()),
              right = Math.min(e.right, e.region.x() + e.region.width()),
              top = Math.min(e.top, e.region.y() + e.region.height());
          int sx = Math.max(0, left - minX),
              sy = Math.max(0, bottom - minY),
              sw = Math.max(0, Math.min(uw, right - minX) - sx),
              sh = Math.max(0, Math.min(uh, top - minY) - sy);
          if (sw > 0 && sh > 0) {
            frame.draws.add(
                new SceneFrame.Draw(
                    first,
                    e.count,
                    NativeModelTexture.KEYS[e.textureIndex],
                    e.state,
                    material,
                    e.cull,
                    e.frontFace,
                    e.stencil,
                    sx,
                    sy,
                    sw,
                    sh));
            if (e.isStatic) staticCount++;
            else skinCount++;
          }
          first += e.count;
        }
        if (frame.draws.isEmpty()) {
          clear();
          return true;
        }
        frame.vertices.position(0).limit(totalVerts * SceneFrame.STRIDE);
        frame.sx = 0;
        frame.sy = 0;
        frame.sw = uw;
        frame.sh = uh;
        slot.prepare(
            frame, depthFormat, tw, th, levels, minLinear, magLinear, mipLinear, repeat, extra);
        int output = WorldPresenter.modelDestination(destination, depthW, depthH, depthFormat);
        if (textures.size() > 1)
          slot.renderBatch(
              frame,
              output,
              source,
              minX,
              minY,
              Arrays.stream(extra).mapToInt(NativeModelTexture::id).toArray(),
              passes(minX, minY));
        else slot.render(frame, output, source, minX, minY);
        slot.target.copyOut(output, minX, minY);
        WorldPresenter.modelWritten(destination, output);
        DirectModels.noteRoundTrip();
        DirectModels.noteDrawn(staticCount, skinCount);
        int drawn = frame.draws.size();
        batches++;
        batchedDraws += drawn;
        if (textures.size() > 1) {
          multiBatches++;
          for (int i = 1; i < pending.size(); i++)
            if (pending.get(i - 1).textureIndex != pending.get(i).textureIndex)
              textureBoundariesSaved++;
        }
        DirectModels.noteSharedPixels(uw, uh, viewportW, viewportH);
        DirectModels.noteBatch(drawn);
      } finally {
        MemoryUtil.memFree(combined);
      }
      clear();
      DirectModels.markActive();
      return true;
    } catch (UnsupportedOperationException e) {
      DirectModels.noteFallback(e.getMessage());
      clear();
      return false;
    } catch (Throwable e) {
      DirectModels.fail("batch flush " + e);
      clear();
      return false;
    }
  }

  private static SceneFrame.Material copyMaterial(SceneFrame.Material src) {
    var m = new SceneFrame.Material();
    System.arraycopy(src.values, 0, m.values, 0, src.values.length);
    return m;
  }
}
