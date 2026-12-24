// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;

import java.util.*;
import zombie.core.Styles.*;
import zombie.core.textures.*;
import zombie.iso.fboRenderChunk.FBORenderChunk;
import zombie.iso.fboRenderChunk.FBORenderChunkManager;

/**
 * Complete-cache replacement plus Phase 3 direct composition into the Vulkan-owned world target.
 */
public final class DirectTiles {
  private static DirectTileWorker worker;
  private static final DirectAtlas atlases = new DirectAtlas();
  private static final DirectTileCache ready = new DirectTileCache();
  private static final LinkedHashMap<FBORenderChunk, Route> routes =
      new LinkedHashMap<>(16, .75f, true);
  private static final IdentityHashMap<Texture, Route> textureRoutes = new IdentityHashMap<>();
  private static final int MAX_ROUTES = 16;
  private static Pending pending;
  private static boolean closed, failed, suppressCache, suppressComposite;
  private static Thread renderThread;
  private static Object cacheOwner;
  private static long next,
      accepted,
      skippedDraws,
      quads,
      nativeFallbacks,
      pendingFallbacks,
      completedJobs,
      gpuApplies,
      cpuApplies,
      earlyApplies;
  private static long directTargetApplies, transitionalImports, staleResultDrops, routeActivations;
  private static double workerMs, stepMs, maxStepMs;
  private static String detail = "waiting for simple cache", device = "";
  private static final Set<String> reasons = new HashSet<>();

  public record Status(
      boolean failed,
      long caches,
      long quads,
      long skippedNativeDraws,
      long fallbacks,
      long pendingFallbacks,
      long completedJobs,
      long atlasBytes,
      long gpuApplies,
      long cpuApplies,
      long earlyApplies,
      long directTargetApplies,
      long transitionalImports,
      long staleResultDrops,
      long routeActivations,
      double workerMs,
      double renderStepMs,
      double maxRenderStepMs,
      String device,
      String detail) {}

  public static Status status() {
    return OwnedChunks.decorate(
        new Status(
            failed,
            accepted,
            quads,
            skippedDraws,
            nativeFallbacks,
            pendingFallbacks,
            completedJobs,
            atlases.importedBytes,
            gpuApplies,
            cpuApplies,
            earlyApplies,
            directTargetApplies,
            transitionalImports,
            staleResultDrops,
            routeActivations,
            workerMs,
            stepMs,
            maxStepMs,
            device,
            detail));
  }

  private static final class Stamp {
    final FBORenderChunk chunk;
    final Texture color, depth;
    final Object owner, levels;
    final int wx, wy, min, w, h;
    final long generation, submittedFrame;

    Stamp(FBORenderChunk c) {
      chunk = c;
      color = c.tex;
      depth = c.depth;
      owner = c.chunk;
      levels = c.getRenderLevels();
      wx = c.chunk.wx;
      wy = c.chunk.wy;
      min = c.minLevel;
      w = c.w;
      h = c.h;
      generation = TileBridge.generation(c);
      submittedFrame = WorldPresenter.frameRevision();
    }

    boolean valid() {
      return !closed
          && chunk.isInit
          && chunk.chunk == owner
          && chunk.getRenderLevels() == levels
          && chunk.chunk.wx == wx
          && chunk.chunk.wy == wy
          && chunk.minLevel == min
          && chunk.w == w
          && chunk.h == h
          && chunk.tex == color
          && chunk.depth == depth
          && TileBridge.generation(chunk) == generation;
    }
  }

  private static final class Pending {
    final TileContentKey key;
    final Stamp stamp;
    final int renderedQuads;

    Pending(TileContentKey key, Stamp stamp, int renderedQuads) {
      this.key = key;
      this.stamp = stamp;
      this.renderedQuads = renderedQuads;
    }
  }

  private static final class Route {
    final Stamp stamp;
    final DirectTileWorker.Result result;
    final int renderedQuads;
    final boolean mipmaps;
    boolean nativeReady;

    Route(Stamp stamp, DirectTileWorker.Result result, int renderedQuads, boolean nativeReady) {
      this.stamp = stamp;
      this.result = result.retain();
      this.renderedQuads = renderedQuads;
      this.nativeReady = nativeReady;
      mipmaps =
          zombie.debug.DebugOptions.instance.fboRenderChunk.mipMaps.getValue()
              && !stamp.chunk.highRes;
    }

    boolean valid() {
      return stamp.valid() && TileBridge.mode() >= 3 && TileBridge.mode() != 4;
    }

    void close() {
      result.close();
    }
  }

  static TileBridge.Batch instrument(TextureDraw[] sprites, Style[] styles, int count) {
    if (OwnedChunks.enabled()) return OwnedChunks.instrument(sprites, styles, count);
    if (closed || failed) return null;
    TileBridge.Batch cache =
        System.nanoTime() < next ? null : instrumentCache(sprites, styles, count);
    if (cache != null) {
      sprites = cache.sprites();
      styles = cache.styles();
      count = cache.count();
    }
    TileBridge.Batch composites = instrumentComposites(sprites, styles, count);
    return composites != null ? composites : cache;
  }

  private static TileBridge.Batch instrumentCache(
      TextureDraw[] sprites, Style[] styles, int count) {
    for (int start = 0; start < count; start++) {
      if (sprites[start].type != TextureDraw.Type.FBORenderChunkStart || sprites[start].b == 0)
        continue;
      int end = start + 1;
      while (end < count
          && sprites[end].type != TextureDraw.Type.FBORenderChunkEnd
          && sprites[end].type != TextureDraw.Type.FBORenderChunkStart) end++;
      if (end == count || sprites[end].type != TextureDraw.Type.FBORenderChunkEnd) continue;
      int from = start + 1, to = end, drawCount = 0;
      boolean allowed = true;
      for (int i = start + 1; i < end; i++) {
        var d = sprites[i];
        if (d.type == TextureDraw.Type.glDraw) {
          drawCount++;
          if (!(styles[i] instanceof TransparentStyle) || styles[i].getAlphaOp() != AlphaOp.KEEP) {
            allowed = false;
            break;
          }
        } else if (!TileBridge.safe(d)) {
          allowed = false;
          break;
        }
      }
      if (!allowed || drawCount == 0 || drawCount > 12000 || to - from > 65536) {
        nativeFallbacks++;
        reason("cache has unsupported operations or exceeds geometry budget");
        continue;
      }
      final int first = from, last = to, selectedMode = TileBridge.mode();
      TextureDraw[] out = new TextureDraw[count + 2];
      Style[] outStyle = new Style[count + 2];
      System.arraycopy(sprites, 0, out, 0, first);
      System.arraycopy(styles, 0, outStyle, 0, first);
      out[first] = TileBridge.callback(() -> attempt(sprites, first, last, selectedMode));
      outStyle[first] = TransparentStyle.instance;
      System.arraycopy(sprites, first, out, first + 1, last - first);
      System.arraycopy(styles, first, outStyle, first + 1, last - first);
      out[last + 1] = TileBridge.callback(DirectTiles::endGroup);
      outStyle[last + 1] = TransparentStyle.instance;
      System.arraycopy(sprites, last, out, last + 2, count - last);
      System.arraycopy(styles, last, outStyle, last + 2, count - last);
      return new TileBridge.Batch(out, outStyle, count + 2);
    }
    return null;
  }

  private static TileBridge.Batch instrumentComposites(
      TextureDraw[] sprites, Style[] styles, int count) {
    if (!WorldPresenter.targetTilesRequested()) return null;
    IdentityHashMap<Texture, FBORenderChunk> known = new IdentityHashMap<>();
    for (Route route : routes.values())
      if (route.stamp.color != null) known.put(route.stamp.color, route.stamp.chunk);
    for (int i = 0; i < count; i++)
      if (sprites[i].type == TextureDraw.Type.FBORenderChunkStart) {
        FBORenderChunk chunk = FBORenderChunkManager.instance.chunks.get(sprites[i].a);
        if (chunk != null && chunk.tex != null) known.put(chunk.tex, chunk);
      }
    if (known.isEmpty()) return null;
    ArrayList<TextureDraw> out = null;
    ArrayList<Style> outStyle = null;
    int groupDepth = 0;
    boolean potentialOpen = false;
    long frame = WorldPresenter.frameRevision();
    for (int i = 0; i < count; i++) {
      TextureDraw draw = sprites[i];
      if (draw.type == TextureDraw.Type.FBORenderChunkStart) groupDepth++;
      Route route =
          groupDepth == 0 && draw.type == TextureDraw.Type.glDraw
              ? textureRoutes.get(draw.tex)
              : null;
      if (route != null && !route.valid()) {
        removeRoute(route.stamp.chunk);
        staleResultDrops++;
        route = null;
      }
      FBORenderChunk knownChunk =
          groupDepth == 0 && draw.type == TextureDraw.Type.glDraw ? known.get(draw.tex) : null;
      boolean routed = route != null || knownChunk != null;
      Texture expectedDepth =
          route != null ? route.stamp.depth : knownChunk == null ? null : knownChunk.depth;
      boolean directCandidate =
          routed
              && draw.tex1 == expectedDepth
              && draw.tex2 == null
              && draw.useAttribArray == -1
              && styles[i] instanceof TransparentStyle
              && styles[i].getAlphaOp() == AlphaOp.KEEP;
      boolean barrier =
          potentialOpen
              && ((routed && !directCandidate)
                  || (!routed && draw.type == TextureDraw.Type.glDraw)
                  || draw.type == TextureDraw.Type.DrawModel
                  || draw.type == TextureDraw.Type.FBORenderChunkStart
                  || draw.type == TextureDraw.Type.FBORenderChunkEnd
                  || draw.type == TextureDraw.Type.glBindFramebuffer
                  || draw.type == TextureDraw.Type.glClear);
      if (barrier) {
        out.add(TileBridge.callback(WorldPresenter::flushTiles));
        outStyle.add(TransparentStyle.instance);
        potentialOpen = false;
      }
      if (routed) {
        if (out == null) {
          out = new ArrayList<>(count + 8);
          outStyle = new ArrayList<>(count + 8);
          for (int n = 0; n < i; n++) {
            out.add(sprites[n]);
            outStyle.add(styles[n]);
          }
        }
        Route selected = route;
        FBORenderChunk selectedChunk = route != null ? route.stamp.chunk : knownChunk;
        TextureDraw selectedDraw = draw;
        boolean selectedDirect = directCandidate;
        out.add(
            TileBridge.callback(
                () ->
                    beginComposite(selectedChunk, selected, selectedDraw, frame, selectedDirect)));
        outStyle.add(TransparentStyle.instance);
        out.add(draw);
        outStyle.add(styles[i]);
        out.add(TileBridge.callback(DirectTiles::endComposite));
        outStyle.add(TransparentStyle.instance);
        if (directCandidate) potentialOpen = true;
      } else if (out != null) {
        out.add(draw);
        outStyle.add(styles[i]);
      }
      if (draw.type == TextureDraw.Type.FBORenderChunkEnd && groupDepth > 0) groupDepth--;
    }
    if (out != null && potentialOpen) {
      out.add(TileBridge.callback(WorldPresenter::flushTiles));
      outStyle.add(TransparentStyle.instance);
    }
    return out == null
        ? null
        : new TileBridge.Batch(
            out.toArray(TextureDraw[]::new), outStyle.toArray(Style[]::new), out.size());
  }

  private static void reason(String why) {
    detail = why;
    if (reasons.size() < 40 && reasons.add(why)) MenuBridge.log("Direct tile fallback: " + why);
  }

  private static void attempt(TextureDraw[] source, int from, int to, int selectedMode) {
    endGroup();
    if (closed || failed || selectedMode != TileBridge.mode() || selectedMode < 3) return;
    if (System.nanoTime() < next) return;
    next = System.nanoTime() + 50_000_000L;
    long begin = System.nanoTime();
    TileFrame frame = null;
    try {
      var cache = FBORenderChunkManager.instance.renderThreadCurrent;
      if (cache == null || !cache.isInit || (long) cache.w * cache.h > 2_097_152)
        throw new UnsupportedOperationException("cache size/not ready");
      removeInvalidRoute(cache);
      frame = new TileFrame(cache.w, cache.h, to - from);
      new PzTileCommands(frame).capture(frame, source, from, to);
      int renderedQuads = frame.draws.size();
      frame.vertices.flip();
      if (!atlases.bind(frame)) {
        nativeFallbacks++;
        reason("source atlas import pending (no reference framebuffer read)");
        return;
      }
      var key = new TileContentKey(frame);
      var result = ready.get(key);
      var stamp = new Stamp(cache);
      if (result == null) {
        if (worker == null) worker = new DirectTileWorker();
        if (worker.submit(frame)) {
          pending = new Pending(key, stamp, renderedQuads);
          frame = null;
        }
        pendingFallbacks++;
        nativeFallbacks++;
        reason(
            "matching Vulkan result not ready; native revision " + stamp.generation + " retained");
        return;
      }
      if (selectedMode != 4 && WorldPresenter.targetTilesRequested() && result.shared != null)
        activateRoute(stamp, result, renderedQuads, false, true);
      else applyLegacy(cache, result, selectedMode, renderedQuads, false);
    } catch (UnsupportedOperationException e) {
      nativeFallbacks++;
      reason(e.getMessage());
    } catch (Throwable e) {
      failed = true;
      nativeFallbacks++;
      reason("disabled after error: " + e);
      e.printStackTrace();
    } finally {
      if (frame != null) frame.close();
      stepMs = (System.nanoTime() - begin) / 1e6;
      maxStepMs = Math.max(maxStepMs, stepMs);
    }
  }

  private static void activateRoute(
      Stamp stamp,
      DirectTileWorker.Result result,
      int renderedQuads,
      boolean nativeReady,
      boolean suppressPopulation) {
    if (!stamp.valid())
      throw new UnsupportedOperationException("cache revision changed before route activation");
    removeRoute(stamp.chunk);
    while (routes.size() >= MAX_ROUTES) {
      Route victim = routes.entrySet().iterator().next().getValue();
      try {
        ensureNative(victim);
      } catch (Throwable e) {
        victim.stamp.chunk.getRenderLevels().invalidateAll(FBORenderChunk.DIRTY_REDRAW);
        reason("route eviction fallback failed: " + e);
      }
      removeRoute(victim.stamp.chunk);
    }
    Route route = new Route(stamp, result, renderedQuads, nativeReady);
    routes.put(stamp.chunk, route);
    textureRoutes.put(stamp.color, route);
    routeActivations++;
    if (suppressPopulation) {
      renderThread = Thread.currentThread();
      cacheOwner = stamp.chunk;
      suppressCache = true;
      accepted++;
      quads += renderedQuads;
    }
    detail =
        "Phase 3 route revision "
            + stamp.generation
            + " ready; Vulkan target composite"
            + (nativeReady ? " (native fallback retained)" : " (native populate suppressed)");
    if (routeActivations <= 5 || routeActivations % 25 == 0)
      MenuBridge.log(
          "DIRECT VULKAN TILES route "
              + status()
              + "; reference framebuffer readbacks=0; assets="
              + VulkanAssets.status());
  }

  private static void applyLegacy(
      FBORenderChunk cache,
      DirectTileWorker.Result result,
      int selectedMode,
      int renderedQuads,
      boolean early) {
    if (selectedMode != TileBridge.mode() || closed) return;
    java.nio.ByteBuffer tint = null;
    try {
      boolean mipmaps =
          zombie.debug.DebugOptions.instance.fboRenderChunk.mipMaps.getValue() && !cache.highRes;
      if (selectedMode == 4) {
        if (result.color == null)
          throw new UnsupportedOperationException("green coverage needs CPU tile pixels");
        tint = org.lwjgl.system.MemoryUtil.memAlloc(result.color.remaining());
        org.lwjgl.system.MemoryUtil.memCopy(
            org.lwjgl.system.MemoryUtil.memAddress(result.color),
            org.lwjgl.system.MemoryUtil.memAddress(tint),
            result.color.remaining());
        green(tint);
        TileBridge.upload(cache.tex, tint, GL_RGBA, mipmaps);
        TileBridge.uploadDepth16(cache.depth, result.depth);
        cpuApplies++;
      } else if (result.shared != null) {
        result.shared.apply(cache.tex, cache.depth, mipmaps);
        gpuApplies++;
      } else {
        TileBridge.upload(cache.tex, result.color, GL_RGBA, mipmaps);
        TileBridge.uploadDepth16(cache.depth, result.depth);
        cpuApplies++;
      }
      int error = glGetError();
      if (error != GL_NO_ERROR) throw new IllegalStateException("direct upload GL error " + error);
    } catch (Throwable e) {
      clearTarget();
      throw e;
    } finally {
      if (tint != null) org.lwjgl.system.MemoryUtil.memFree(tint);
    }
    renderThread = Thread.currentThread();
    cacheOwner = cache;
    suppressCache = true;
    accepted++;
    quads += renderedQuads;
    if (early) earlyApplies++;
    detail =
        result.shared != null
            ? "Direct Vulkan cache (GPU-shared legacy apply); native tile draw suppressed"
            : "Direct Vulkan cache; native tile draw suppressed";
  }

  private static void beginComposite(
      FBORenderChunk chunk, Route route, TextureDraw draw, long frame, boolean directCandidate) {
    endComposite();
    renderThread = Thread.currentThread();
    Route current = textureRoutes.get(draw.tex);
    if (current != null) route = current;
    if (route == null || route.stamp.chunk != chunk) return;
    if (closed || failed || !route.valid() || frame != WorldPresenter.frameRevision()) {
      WorldPresenter.flushTiles();
      staleResultDrops++;
      return;
    }
    try {
      if (!directCandidate) {
        WorldPresenter.flushTiles();
        ensureNative(route);
        reason("chunk composite shader/style uses transitional cache");
        return;
      }
      if (route.result.shared != null
          && WorldPresenter.applyTile(route.result.shared, draw, route.stamp.color, frame)) {
        suppressComposite = true;
        directTargetApplies++;
        detail = "Direct-to-WorldTarget apply revision " + route.stamp.generation;
        return;
      }
      ensureNative(route);
    } catch (Throwable e) {
      WorldPresenter.flushTiles();
      nativeFallbacks++;
      reason("transitional tile import failed: " + e);
      route.stamp.chunk.getRenderLevels().invalidateAll(FBORenderChunk.DIRTY_REDRAW);
      // Never draw an older cache revision over newer world content.
      suppressComposite = true;
      staleResultDrops++;
      removeRoute(route.stamp.chunk);
    }
  }

  private static void ensureNative(Route route) {
    if (route.nativeReady) return;
    if (!route.valid()) throw new UnsupportedOperationException("stale route cannot be imported");
    if (route.result.shared != null) {
      route.result.shared.apply(route.stamp.color, route.stamp.depth, route.mipmaps);
      gpuApplies++;
    } else if (route.result.color != null) {
      TileBridge.upload(route.stamp.color, route.result.color, GL_RGBA, route.mipmaps);
      TileBridge.uploadDepth16(route.stamp.depth, route.result.depth);
      cpuApplies++;
    } else throw new UnsupportedOperationException("route has no transitional result");
    int error = glGetError();
    if (error != GL_NO_ERROR)
      throw new IllegalStateException("transitional tile import GL error " + error);
    route.nativeReady = true;
    transitionalImports++;
    nativeFallbacks++;
    detail = "Phase 3 transitional chunk import revision " + route.stamp.generation;
  }

  private static void green(java.nio.ByteBuffer b) {
    for (int p = 0; p < b.remaining(); p += 4)
      if ((b.get(p + 3) & 255) > 0) {
        b.put(p, (byte) ((b.get(p) & 255) / 3));
        b.put(p + 1, (byte) Math.max(b.get(p + 1) & 255, (b.get(p + 3) & 255) * 3 / 4));
      }
  }

  /**
   * In failure recovery only: restore the initially empty cache target before native population
   * runs.
   */
  private static void clearTarget() {
    glPushAttrib(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_SCISSOR_BIT);
    try {
      glDisable(GL_SCISSOR_TEST);
      glColorMask(true, true, true, true);
      glDepthMask(true);
      glClearColor(0, 0, 0, 0);
      glClearDepth(1);
      glClear(GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT);
    } finally {
      glPopAttrib();
    }
  }

  public static boolean skipNativeDraw() {
    if (OwnedChunks.skipDraw()) return true;
    boolean cache =
        suppressCache
            && !closed
            && Thread.currentThread() == renderThread
            && FBORenderChunkManager.instance.renderThreadCurrent == cacheOwner;
    boolean composite = suppressComposite && !closed && Thread.currentThread() == renderThread;
    boolean skip = cache || composite;
    if (skip) skippedDraws++;
    return skip;
  }

  static void endGroup() {
    suppressCache = false;
    cacheOwner = null;
    if (!suppressComposite) renderThread = null;
  }

  private static void endComposite() {
    suppressComposite = false;
    if (!suppressCache) renderThread = null;
  }

  static void changed(FBORenderChunk chunk) {
    removeInvalidRoute(chunk);
  }

  private static void removeInvalidRoute(FBORenderChunk chunk) {
    Route route = routes.get(chunk);
    if (route != null && !route.valid()) removeRoute(chunk);
  }

  private static void removeRoute(FBORenderChunk chunk) {
    Route old = routes.remove(chunk);
    if (old == null) return;
    if (textureRoutes.get(old.stamp.color) == old) textureRoutes.remove(old.stamp.color);
    old.close();
  }

  private static void clearRoutes() {
    for (Route route : new ArrayList<>(routes.values())) route.close();
    routes.clear();
    textureRoutes.clear();
  }

  public static void poll() {
    if (OwnedChunks.enabled()) {
      OwnedChunks.poll();
      return;
    }
    endGroup();
    endComposite();
    if (closed || failed) return;
    try {
      if (worker != null) {
        var result = worker.await(0);
        if (result != null) {
          completedJobs++;
          workerMs = result.ms;
          device = result.device;
          Pending done = pending;
          pending = null;
          if (result.failure != null) {
            result.close();
            throw new IllegalStateException(result.failure);
          }
          if (done == null) {
            result.close();
            staleResultDrops++;
            throw new IllegalStateException("tile result without revision ticket");
          }
          ready.put(done.key, result);
          if (done.stamp.valid() && TileBridge.mode() >= 3 && TileBridge.mode() != 4) {
            if (WorldPresenter.targetTilesRequested() && result.shared != null) {
              activateRoute(done.stamp, result, done.renderedQuads, true, false);
              earlyApplies++;
              detail = "Revision-safe early route activation after native populate";
            } else {
              try {
                applyLegacy(done.stamp.chunk, result, TileBridge.mode(), done.renderedQuads, true);
              } catch (Throwable e) {
                MenuBridge.log("direct early legacy apply skipped: " + e);
              }
            }
          } else {
            staleResultDrops++;
            detail =
                "Stale Vulkan tile result dropped: submitted generation "
                    + done.stamp.generation
                    + ", current "
                    + TileBridge.generation(done.stamp.chunk);
          }
        }
        if (worker.busy()) return;
      }
      atlases.poll();
    } catch (Throwable e) {
      failed = true;
      reason("direct backend stopped: " + e);
      e.printStackTrace();
    }
  }

  static void modeChanged() {
    clearRoutes();
  }

  public static void close() {
    OwnedChunks.close();
    if (closed) return;
    closed = true;
    endGroup();
    endComposite();
    pending = null;
    clearRoutes();
    ready.close();
    atlases.closePending();
    if (worker != null) worker.close(atlases::closeSnapshots);
    else atlases.closeSnapshots();
  }

  private DirectTiles() {}
}
