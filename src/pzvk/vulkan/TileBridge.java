// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.*;

import java.nio.*;
import java.util.*;
import zombie.core.Styles.*;
import zombie.core.textures.*;
import zombie.iso.fboRenderChunk.*;

/**
 * Native caches are immediately usable; at most one asynchronous Vulkan comparison is in flight.
 */
public final class TileBridge {
  public record Batch(TextureDraw[] sprites, Style[] styles, int count) {}

  private static final Map<FBORenderChunk, Long> generations = new WeakHashMap<>();
  private static final Map<Object, TileReadback.TextureCopy> textures = new IdentityHashMap<>();
  private static final Set<String> reasons = new HashSet<>();
  private static TileWorker worker;
  private static TileReadback readback;
  private static Ticket ticket;
  private static boolean reserved, closed;
  private static long nextCapture;
  private static final boolean STARTUP_NATIVE = Boolean.getBoolean("pz.vulkan.tilesNative");
  private static volatile boolean failed, redrawAfterFailure;
  private static volatile int mode = STARTUP_NATIVE ? 0 : 3, epoch;
  private static volatile long accepted, nativeCaches, tiles, compared, rejected, deferred, stale;
  private static volatile double lastMs, lastDifference, lastRenderMs, maxRenderMs;
  private static volatile String detail = "waiting for world", gpu = "";
  private static boolean keyDown, mouseDown, toggleIgnoredLogged;

  private TileBridge() {}

  public static void changed(FBORenderChunk chunk) {
    generations.put(chunk, generations.getOrDefault(chunk, 0L) + 1);
    DirectTiles.changed(chunk);
  }

  static long generation(FBORenderChunk chunk) {
    return generations.getOrDefault(chunk, 0L);
  }

  private static final class Ticket {
    final FBORenderChunk chunk;
    final Texture color, depth;
    final Object owner, levels;
    final int wx, wy, min, w, h, selectedMode, selectedEpoch, quads;
    final long generation;

    Ticket(FBORenderChunk c, int count, int m, int e) {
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
      selectedMode = m;
      selectedEpoch = e;
      quads = count;
      generation = generations.getOrDefault(c, 0L);
    }

    boolean valid() {
      return !closed
          && !failed
          && mode == selectedMode
          && epoch == selectedEpoch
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
          && color.getID() != -1
          && depth.getID() != -1
          && generations.getOrDefault(chunk, 0L) == generation;
    }
  }

  public static Batch instrument(TextureDraw[] sprites, Style[] styles, int count) {
    if (mode == 0 || failed || closed || !MenuBridge.ownsRenderer()) return null;
    if (mode >= 3) return DirectTiles.instrument(sprites, styles, count);
    if (reserved
        || readback != null
        || (worker != null && worker.busy())
        || System.nanoTime() < nextCapture) {
      deferred++;
      return null;
    }
    ArrayList<TextureDraw> out = new ArrayList<>(count + 8);
    ArrayList<Style> outStyle = new ArrayList<>(count + 8);
    boolean any = false;
    for (int i = 0; i < count; ) {
      TextureDraw d = sprites[i];
      int end = i + 1;
      if (any || d.type != TextureDraw.Type.FBORenderChunkStart) {
        out.add(d);
        outStyle.add(styles[i++]);
        continue;
      }
      while (end < count
          && sprites[end].type != TextureDraw.Type.FBORenderChunkEnd
          && sprites[end].type != TextureDraw.Type.FBORenderChunkStart) end++;
      if (end >= count || sprites[end].type != TextureDraw.Type.FBORenderChunkEnd) {
        out.add(d);
        outStyle.add(styles[i++]);
        continue;
      }
      String unsupported = d.b == 0 ? "partial cache update" : null;
      int quads = 0;
      for (int n = i + 1; n < end; n++) {
        var op = sprites[n];
        if (op.type == TextureDraw.Type.glDraw) {
          quads++;
          if (!(styles[n] instanceof TransparentStyle) || styles[n].getAlphaOp() != AlphaOp.KEEP)
            unsupported = "custom tile style";
        } else if (!safe(op))
          unsupported =
              "operation "
                  + op.type
                  + (op.drawer == null ? "" : " " + op.drawer.getClass().getName());
      }
      if (unsupported != null || quads == 0 || quads > 12000) {
        nativeCaches++;
        reason(unsupported == null ? "empty or oversized cache" : unsupported);
        while (i <= end) {
          out.add(sprites[i]);
          outStyle.add(styles[i++]);
        }
        continue;
      }
      Job job = new Job(d.a, quads, mode, epoch);
      reserved = true;
      nextCapture = System.nanoTime() + 100_000_000L;
      out.add(d);
      outStyle.add(styles[i++]);
      out.add(callback(job::begin));
      outStyle.add(TransparentStyle.instance);
      any = true;
      while (i < end) {
        if (sprites[i].type == TextureDraw.Type.glDraw) {
          int start = i;
          while (i < end && sprites[i].type == TextureDraw.Type.glDraw) i++;
          int stop = i;
          out.add(callback(() -> job.capture(sprites, start, stop)));
          outStyle.add(TransparentStyle.instance);
          for (int n = start; n < stop; n++) {
            out.add(sprites[n]);
            outStyle.add(styles[n]);
          }
        } else {
          out.add(sprites[i]);
          outStyle.add(styles[i++]);
        }
      }
      out.add(callback(job::finish));
      outStyle.add(TransparentStyle.instance);
      out.add(sprites[i]);
      outStyle.add(styles[i++]);
    }
    return any
        ? new Batch(out.toArray(TextureDraw[]::new), outStyle.toArray(Style[]::new), out.size())
        : null;
  }

  static boolean safe(TextureDraw d) {
    return switch (d.type) {
      case glDraw,
          StartShader,
          ShaderUpdate,
          glBlendFunc,
          glBlendFuncSeparate,
          glBlendEquation,
          glEnable,
          glDisable,
          glDepthMask,
          glDepthFunc,
          glColorMask,
          glAlphaFunc,
          glStencilFunc,
          glStencilOp,
          glStencilMask,
          BeginProfile,
          EndProfile,
          BindActiveTexture ->
          true;
      default -> false;
    };
  }

  static TextureDraw callback(Runnable action) {
    TextureDraw d = new TextureDraw();
    d.type = TextureDraw.Type.DrawModel;
    d.drawer =
        new TextureDraw.GenericDrawer() {
          public void render() {
            action.run();
          }
        };
    return d;
  }

  static int mode() {
    return mode;
  }

  private static void reason(String text) {
    detail = text;
    if (reasons.size() < 40 && reasons.add(text)) MenuBridge.log("Tile native fallback: " + text);
  }

  private static void renderCost(long start, String stage) {
    lastRenderMs = (System.nanoTime() - start) / 1e6;
    maxRenderMs = Math.max(maxRenderMs, lastRenderMs);
    if (lastRenderMs > 30)
      MenuBridge.log(
          String.format(
              Locale.ROOT,
              "Tile render-thread %s %.1f ms (no Vulkan fence wait)",
              stage,
              lastRenderMs));
  }

  private static void fail(Throwable e) {
    failed = true;
    redrawAfterFailure = true;
    detail = "tile backend disabled: " + e;
    MenuBridge.log(detail);
    e.printStackTrace();
  }

  private static final class Job {
    final int index, quads, selectedMode, selectedEpoch;
    TileFrame frame;
    Ticket stamp;
    String failure;
    long captureNs;

    Job(int i, int n, int m, int e) {
      index = i;
      quads = n;
      selectedMode = m;
      selectedEpoch = e;
    }

    void begin() {
      try {
        var c = FBORenderChunkManager.instance.renderThreadCurrent;
        if (c == null || c.index != index)
          throw new UnsupportedOperationException("cache not ready");
        stamp = new Ticket(c, quads, selectedMode, selectedEpoch);
        frame = new TileFrame(c.w, c.h, quads);
      } catch (Throwable e) {
        failure = e.toString();
      }
    }

    void capture(TextureDraw[] source, int from, int to) {
      if (failure == null) {
        long start = System.nanoTime();
        try {
          PzTileAdapter.capture(frame, source, from, to);
        } catch (Throwable e) {
          failure = e.toString();
        } finally {
          captureNs += System.nanoTime() - start;
        }
      }
    }

    void finish() {
      long start = System.nanoTime();
      try {
        if (failure != null) {
          nativeCaches++;
          reason(failure);
          return;
        }
        if (!stamp.valid()) {
          stale++;
          return;
        }
        frame.vertices.flip();
        readback = new TileReadback(frame, textures);
        ticket = stamp;
        frame = null;
        detail = "Native cache ready; Vulkan job pending";
      } catch (UnsupportedOperationException e) {
        nativeCaches++;
        reason(e.getMessage());
      } catch (Throwable e) {
        fail(e);
      } finally {
        reserved = false;
        if (frame != null) {
          frame.close();
          frame = null;
        }
        renderCost(start - captureNs, "capture/PBO enqueue");
      }
    }
  }

  /**
   * Render-thread pump. Polls are nonblocking; stale results never overwrite a newer native cache.
   */
  public static void poll() {
    if (closed || !MenuBridge.ownsRenderer()) return;
    long start = System.nanoTime();
    boolean work = false;
    try {
      if (readback != null) {
        if (!ticket.valid()) {
          readback.frame.close();
          readback.close();
          readback = null;
          ticket = null;
          stale++;
          return;
        }
        if (!readback.ready()) return;
        work = true;
        readback.collect(textures);
        if (worker == null) worker = new TileWorker();
        if (!worker.submit(readback.frame, readback.color, readback.depth, ticket.selectedMode))
          throw new IllegalStateException("bounded tile worker busy");
        readback.transferred();
        readback.close();
        readback = null;
      }
      if (worker == null) return;
      TileWorker.Result result = worker.poll();
      if (result == null) return;
      work = true;
      Ticket done = ticket;
      ticket = null;
      try (result) {
        lastMs = result.ms;
        if (result.failure != null) {
          fail(result.failure);
          return;
        }
        compared++;
        gpu = result.device;
        lastDifference = result.comparison.fraction();
        if (done == null || !done.valid()) {
          stale++;
          detail = "Newer native cache kept; old Vulkan result discarded";
          return;
        }
        if (!result.comparison.accepted()) {
          rejected++;
          nativeCaches++;
          reason(String.format(Locale.ROOT, "comparison mismatch %.3f%%", lastDifference * 100));
          return;
        }
        boolean mipmaps =
            zombie.debug.DebugOptions.instance.fboRenderChunk.mipMaps.getValue()
                && !done.chunk.highRes;
        try {
          upload(done.color, result.color, GL_RGBA, mipmaps);
          upload(done.depth, result.depth, GL_DEPTH_COMPONENT, false);
          int error = glGetError();
          if (error != GL_NO_ERROR)
            throw new IllegalStateException("cache upload GL error " + error);
        } catch (Throwable e) {
          upload(done.color, result.nativeColor, GL_RGBA, mipmaps);
          upload(done.depth, result.nativeDepth, GL_DEPTH_COMPONENT, false);
          throw e;
        }
        accepted++;
        tiles += done.quads;
        detail = "Vulkan cache displayed (background verification)";
        if (accepted <= 4 || accepted % 25 == 0)
          MenuBridge.log(
              "VULKAN TILES async accepted="
                  + accepted
                  + " quads="
                  + tiles
                  + " stale="
                  + stale
                  + " deferredBatches="
                  + deferred
                  + " mismatch="
                  + lastDifference
                  + " workerMs="
                  + lastMs
                  + " renderThreadMaxMs="
                  + maxRenderMs);
      }
    } catch (Throwable e) {
      if (readback != null) {
        readback.frame.close();
        readback.close();
        readback = null;
      }
      ticket = null;
      fail(e);
    } finally {
      if (work) renderCost(start, "collect/upload");
    }
  }

  static void uploadDepth16(Texture tex, ByteBuffer bytes) {
    upload(tex, bytes, GL_DEPTH_COMPONENT, false, GL_UNSIGNED_SHORT);
  }

  static void upload(Texture tex, ByteBuffer bytes, int format, boolean mipmaps) {
    upload(tex, bytes, format, mipmaps, format == GL_RGBA ? GL_UNSIGNED_BYTE : GL_FLOAT);
  }

  private static void upload(Texture tex, ByteBuffer bytes, int format, boolean mipmaps, int type) {
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int bound = glGetInteger(GL_TEXTURE_BINDING_2D), cached = Texture.lastTextureID;
    int pbo = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    int[]
        names =
            {
              GL_UNPACK_ALIGNMENT,
              GL_UNPACK_ROW_LENGTH,
              GL_UNPACK_SKIP_PIXELS,
              GL_UNPACK_SKIP_ROWS,
              GL_UNPACK_SWAP_BYTES
            },
        saved = new int[names.length];
    for (int i = 0; i < names.length; i++) saved[i] = glGetInteger(names[i]);
    try {
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 1 : 0);
      glBindTexture(GL_TEXTURE_2D, tex.getID());
      glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, tex.getWidth(), tex.getHeight(), format, type, bytes);
      if (mipmaps) org.lwjgl.opengl.GL30.glGenerateMipmap(GL_TEXTURE_2D);
    } finally {
      glBindTexture(GL_TEXTURE_2D, bound);
      Texture.lastTextureID = cached;
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], saved[i]);
      glActiveTexture(active);
    }
  }

  public static void hud() {
    if (!MenuBridge.ownsRenderer() || zombie.characters.IsoPlayer.getInstance() == null) return;
    if (redrawAfterFailure) {
      redrawAfterFailure = false;
      invalidateLoaded();
    }
    boolean down = zombie.input.GameKeyboard.isKeyDownRaw(68);
    boolean mouse = zombie.input.Mouse.isLeftDown();
    boolean click =
        mouse
            && !mouseDown
            && zombie.input.Mouse.getXA() >= 16
            && zombie.input.Mouse.getXA() < 640
            && zombie.input.Mouse.getYA() >= 80
            && zombie.input.Mouse.getYA() < 98;
    boolean locked = WorldSafetyPolicy.lockRuntimeNativeSwitch();
    if ((down && !keyDown) || click) {
      if (locked) {
        if (!toggleIgnoredLogged) {
          toggleIgnoredLogged = true;
          MenuBridge.log(
              "Ignoring F10/click tile mode change (world Vulkan path locked; use"
                  + " -Dpz.vulkan.tilesNative=true at startup for native tiles)");
        }
      } else {
        mode = (mode + 1) % 5;
        epoch++;
        DirectTiles.modeChanged();
        invalidateLoaded();
        detail = mode == 0 ? "Native tiles; previous counters retained" : "Tile mode changed";
        MenuBridge.log("Tile mode=" + mode + " epoch=" + epoch);
      }
    }
    keyDown = down;
    mouseDown = mouse;
    String hint = locked ? "" : " | F10 / click";
    if (mode >= 3) {
      var d = DirectTiles.status();
      var t = zombie.ui.TextManager.instance;
      t.DrawString(
          zombie.ui.UIFont.Small,
          16,
          80,
          "PZ Vulkan 0.23.11 | "
              + (d.failed()
                  ? "Native (direct stopped)"
                  : mode == 4 ? "Direct Vulkan GREEN" : "Direct Vulkan tiles")
              + hint,
          0.4,
          1,
          0.8,
          1);
      t.DrawString(
          zombie.ui.UIFont.Small,
          16,
          98,
          "target "
              + d.directTargetApplies()
              + " | transitional "
              + d.transitionalImports()
              + " | stale drops "
              + d.staleResultDrops()
              + " | pending "
              + d.pendingFallbacks(),
          1,
          1,
          1,
          1);
      t.DrawString(
          zombie.ui.UIFont.Small,
          16,
          116,
          String.format(
              Locale.ROOT,
              "VK job %.1f ms | GPU cache %d / CPU %d | routes %d | ref reads 0",
              d.workerMs(),
              d.gpuApplies(),
              d.cpuApplies(),
              d.routeActivations()),
          1,
          1,
          1,
          1);
      t.DrawString(zombie.ui.UIFont.Small, 16, 134, d.detail(), 1, 0.9, 0.6, 1);
      return;
    }
    String label =
        failed
            ? "Native tiles (Vulkan stopped)"
            : mode == 0
                ? "Native tiles"
                : mode == 1
                    ? "Vulkan tiles: background verification"
                    : "Vulkan tiles: GREEN coverage";
    int y = 80;
    var text = zombie.ui.TextManager.instance;
    text.DrawString(
        zombie.ui.UIFont.Small,
        16,
        y,
        "PZ Vulkan 0.23.11 | " + label + (locked ? "" : " | F10 / click: switch"),
        0.4,
        1,
        0.8,
        1);
    text.DrawString(
        zombie.ui.UIFont.Small,
        16,
        y + 18,
        "VK caches "
            + accepted
            + " / native "
            + nativeCaches
            + " | stale "
            + stale
            + " | busy batches "
            + deferred,
        1,
        1,
        1,
        1);
    text.DrawString(
        zombie.ui.UIFont.Small,
        16,
        y + 36,
        String.format(
            Locale.ROOT,
            "Worker %.1f ms | render step %.1f ms (max %.1f) | difference %.3f%%",
            lastMs,
            lastRenderMs,
            maxRenderMs,
            lastDifference * 100),
        1,
        1,
        1,
        1);
    text.DrawString(zombie.ui.UIFont.Small, 16, y + 54, detail, 1, 0.9, 0.6, 1);
  }

  private static void invalidateLoaded() {
    for (var chunk : FBORenderChunkManager.instance.chunkFullMap)
      for (int p = 0; p < 4; p++)
        chunk.getRenderLevels(p).invalidateAll(FBORenderChunk.DIRTY_REDRAW);
  }

  public record Status(
      int mode,
      boolean failed,
      String device,
      long accepted,
      long nativeCaches,
      long tileQuads,
      long compared,
      long rejected,
      double lastVerificationMs,
      double lastDifference,
      long stale,
      long deferredBatches,
      double lastRenderStepMs,
      double maxRenderStepMs) {}

  public static Status status() {
    return new Status(
        mode,
        failed,
        gpu,
        accepted,
        nativeCaches,
        tiles,
        compared,
        rejected,
        lastMs,
        lastDifference,
        stale,
        deferred,
        lastRenderMs,
        maxRenderMs);
  }

  public static void close() {
    if (closed) return;
    closed = true;
    epoch++;
    if (readback != null) {
      readback.frame.close();
      readback.close();
      readback = null;
    }
    Runnable cleanup =
        () -> {
          for (var t : textures.values()) t.close();
          textures.clear();
        };
    if (worker != null) worker.close(cleanup);
    else cleanup.run();
    generations.clear();
  }
}
