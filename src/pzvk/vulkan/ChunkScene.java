// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.lang.reflect.Field;
import java.util.*;
import org.lwjgl.opengl.GL32;
import org.lwjgl.system.MemoryStack;
import zombie.core.SceneShaderStore;
import zombie.core.Styles.*;
import zombie.core.textures.*;
import zombie.iso.fboRenderChunk.FBORenderChunk;

/**
 * Ordered resident-cache runs. Unknown/native draws remain at their original positions. Two bounded
 * slots; busy or unsupported work selects GL before any output is changed.
 */
final class ChunkScene implements AutoCloseable {
  static final long BUDGET = 256L * 1024 * 1024;
  final ChunkRaster raster;
  final List<Slot> slots = new ArrayList<>();
  boolean suppress, failed;
  int frameRuns;
  long draws, runs, misses, bytes, adapters, fullAdapters, emptyRuns, emptyDraws;
  long directRuns, directDraws, directRejected, directBeyondLegacyRuns;
  int directPeakFrameRuns;
  final ChunkSceneProfile.Totals profileTotals = new ChunkSceneProfile.Totals();
  String reason = "waiting for resident chunks";
  final Set<String> reasons = new HashSet<>();
  static final Field MIN = field("glMinFilter"), MAG = field("glMagFilter");

  static Field field(String name) {
    try {
      var f = TextureID.class.getDeclaredField(name);
      f.setAccessible(true);
      return f;
    } catch (Exception e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  ChunkScene(ChunkRaster raster) {
    this.raster = raster;
  }

  TileBridge.Batch instrument(TextureDraw[] source, Style[] styles, int count) {
    if (failed) return null;
    IdentityHashMap<Texture, ChunkStore.Entry> known = new IdentityHashMap<>();
    for (var e : raster.store.entries.values())
      if (valid(e)) known.put((Texture) e.identity.color(), e);
    if (known.isEmpty()) return null;
    ArrayList<TextureDraw> out = null;
    ArrayList<Style> os = null;
    int copied = 0, cache = 0;
    for (int i = 0; i < count; i++) {
      if (source[i].type == TextureDraw.Type.FBORenderChunkStart) {
        cache++;
        continue;
      }
      if (source[i].type == TextureDraw.Type.FBORenderChunkEnd) {
        cache = Math.max(0, cache - 1);
        continue;
      }
      if (cache != 0 || !candidate(source[i], styles[i], known)) continue;
      int end = i + 1, drawCount = 1;
      while (end < count && drawCount < 128) {
        var op = source[end];
        if (op.type == TextureDraw.Type.glDraw) {
          if (!candidate(op, styles[end], known)) break;
          drawCount++;
        } else if (!safe(op)) break;
        end++;
      }
      // Every known run keeps its original position. The legacy route admits
      // two runs per frame; the owned alpha route needs no transport slots.
      if (out == null) {
        out = new ArrayList<>(count + 16);
        os = new ArrayList<>(count + 16);
      }
      for (int n = copied; n < i; n++) {
        out.add(source[n]);
        os.add(styles[n]);
      }
      int first = i, last = end;
      out.add(TileBridge.callback(() -> attempt(source, first, last, known)));
      os.add(TransparentStyle.instance);
      for (int n = i; n < end; n++) {
        out.add(source[n]);
        os.add(styles[n]);
      }
      out.add(TileBridge.callback(this::finish));
      os.add(TransparentStyle.instance);
      copied = end;
      i = end - 1;
    }
    if (out == null) return null;
    for (int n = copied; n < count; n++) {
      out.add(source[n]);
      os.add(styles[n]);
    }
    return new TileBridge.Batch(
        out.toArray(TextureDraw[]::new), os.toArray(Style[]::new), out.size());
  }

  static boolean candidate(TextureDraw d, Style style, Map<Texture, ChunkStore.Entry> known) {
    var e = known.get(d.tex);
    return d.type == TextureDraw.Type.glDraw
        && e != null
        && (d.tex1 == null || d.tex1 == e.identity.depth())
        && d.tex2 == null
        && d.useAttribArray == -1
        && style instanceof TransparentStyle
        && style.getAlphaOp() == AlphaOp.KEEP;
  }

  static boolean safe(TextureDraw d) {
    return switch (d.type) {
      case StartShader,
          glBlendFunc,
          glBlendFuncSeparate,
          glBlendEquation,
          glEnable,
          glDisable,
          glDepthMask,
          glDepthFunc,
          glColorMask,
          BeginProfile,
          EndProfile ->
          true;
      default -> false;
    };
  }

  static boolean valid(ChunkStore.Entry e) {
    if (!e.valid || !(e.owner instanceof FBORenderChunk c) || !c.isInit) return false;
    var id = e.identity;
    return c.chunk == id.chunk()
        && c.getRenderLevels() == id.levels()
        && c.tex == id.color()
        && c.depth == id.depth()
        && c.w == id.w()
        && c.h == id.h()
        && c.tex.getID() == id.colorId()
        && c.depth.getID() == id.depthId();
  }

  static boolean alphaCompositionEnabled() {
    return FullFrameMode.enabled()
        && Boolean.parseBoolean(System.getProperty("pz.vulkan.alphaChunkComposition", "true"));
  }

  void attempt(TextureDraw[] source, int first, int last, Map<Texture, ChunkStore.Entry> known) {
    boolean alphaRoute = alphaCompositionEnabled(), dispatchingAlpha = false;
    suppress = false;
    if (failed || !OwnedChunks.enabled() || !alphaRoute && frameRuns >= 2) return;
    try (var stack = MemoryStack.stackPush()) {
      if (glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == 0
          || glIsEnabled(GL_FRAMEBUFFER_SRGB)
          || glGetInteger(GL_SAMPLES) > 1)
        throw new UnsupportedOperationException("scene framebuffer");
      if (glIsEnabled(GL_STENCIL_TEST)) {
        // An enabled stencil test is inert only if both faces always pass
        // and cannot modify the stencil attachment. Preserve all other cases.
        for (int[] face :
            new int[][] {
              {
                GL_STENCIL_FUNC,
                GL_STENCIL_WRITEMASK,
                GL_STENCIL_FAIL,
                GL_STENCIL_PASS_DEPTH_FAIL,
                GL_STENCIL_PASS_DEPTH_PASS
              },
              {
                GL_STENCIL_BACK_FUNC,
                GL_STENCIL_BACK_WRITEMASK,
                GL_STENCIL_BACK_FAIL,
                GL_STENCIL_BACK_PASS_DEPTH_FAIL,
                GL_STENCIL_BACK_PASS_DEPTH_PASS
              }
            }) {
          int sf = glGetInteger(face[0]),
              wm = glGetInteger(face[1]),
              fail = glGetInteger(face[2]),
              zf = glGetInteger(face[3]),
              zp = glGetInteger(face[4]);
          if (sf != GL_ALWAYS || (wm != 0 && (fail != GL_KEEP || zf != GL_KEEP || zp != GL_KEEP)))
            throw new UnsupportedOperationException(
                "scene stencil state func="
                    + sf
                    + " mask="
                    + wm
                    + " ops="
                    + fail
                    + ","
                    + zf
                    + ","
                    + zp);
        }
      }
      boolean alpha = glIsEnabled(GL_ALPHA_TEST);
      int alphaFunc = glGetInteger(GL_ALPHA_TEST_FUNC);
      float alphaRef = glGetFloat(GL_ALPHA_TEST_REF);
      var viewport = stack.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, viewport);
      int x = viewport.get(0), y = viewport.get(1), w = viewport.get(2), h = viewport.get(3);
      if (x != 0 || y != 0 || w < 1 || h < 1 || w > 4096 || h > 4096)
        throw new UnsupportedOperationException("scene viewport");
      var range = stack.mallocFloat(2);
      glGetFloatv(GL_DEPTH_RANGE, range);
      if (range.get(0) != 0 || range.get(1) != 1)
        throw new UnsupportedOperationException("scene depth range");
      int sx = 0, sy = 0, sw = w, sh = h;
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        var sc = stack.mallocInt(4);
        glGetIntegerv(GL_SCISSOR_BOX, sc);
        sx = Math.max(0, sc.get(0));
        sy = Math.max(0, sc.get(1));
        sw = Math.max(0, Math.min(w, sc.get(0) + sc.get(2)) - sx);
        sh = Math.max(0, Math.min(h, sc.get(1) + sc.get(3)) - sy);
        if (sx > w || sy > h) throw new UnsupportedOperationException("scene scissor");
      }
      boolean blend = glIsEnabled(GL_BLEND),
          test = glIsEnabled(GL_DEPTH_TEST),
          write = glGetBoolean(GL_DEPTH_WRITEMASK);
      int src = glGetInteger(GL_BLEND_SRC_RGB),
          dst = glGetInteger(GL_BLEND_DST_RGB),
          srcA = glGetInteger(GL_BLEND_SRC_ALPHA),
          dstA = glGetInteger(GL_BLEND_DST_ALPHA),
          eq = glGetInteger(GL_BLEND_EQUATION_RGB),
          func = glGetInteger(GL_DEPTH_FUNC),
          mask = 0,
          shader = glGetInteger(GL_CURRENT_PROGRAM);
      if (eq != glGetInteger(GL_BLEND_EQUATION_ALPHA))
        throw new UnsupportedOperationException("scene blend equation");
      var channels = stack.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, channels);
      for (int i = 0; i < 4; i++) if (channels.get(i) != 0) mask |= 1 << i;
      if (SceneShaderStore.chunkRenderShader == null
          || shader != SceneShaderStore.chunkRenderShader.getID())
        throw new UnsupportedOperationException("scene shader " + shader);
      int matrixLocation = glGetUniformLocation(shader, "ModelViewProjection");
      if (matrixLocation < 0) throw new UnsupportedOperationException("scene projection uniform");
      var projection = stack.mallocFloat(16);
      glGetUniformfv(shader, matrixLocation, projection);
      float[] matrix = new float[16];
      projection.get(matrix);
      int active = glGetInteger(org.lwjgl.opengl.GL13.GL_ACTIVE_TEXTURE);
      org.lwjgl.opengl.GL13.glActiveTexture(org.lwjgl.opengl.GL13.GL_TEXTURE1);
      int depthTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
      org.lwjgl.opengl.GL13.glActiveTexture(active);
      float chunkDepth = PzTileAdapter.uniform(shader, "chunkDepth");
      ArrayList<ChunkSceneGpu.Draw> list = new ArrayList<>();
      for (int i = first; i < last; i++) {
        var d = source[i];
        switch (d.type) {
          case glDraw -> {
            var e = known.get(d.tex);
            if (e == null || !valid(e) || raster.store.entries.get(e.owner) != e)
              throw new UnsupportedOperationException("scene cache generation");
            if (SceneShaderStore.chunkRenderShader == null
                || shader != SceneShaderStore.chunkRenderShader.getID())
              throw new UnsupportedOperationException("scene shader " + shader);
            if (depthTexture != e.identity.depthId())
              throw new UnsupportedOperationException("scene depth source");
            int min = MIN.getInt(d.tex.getTextureId()), mag = MAG.getInt(d.tex.getTextureId());
            if (min != GL_NEAREST && min != GL_LINEAR && min != 9987
                || mag != GL_NEAREST && mag != GL_LINEAR)
              throw new UnsupportedOperationException("scene filter");
            if (min == 9987 && e.color.levels == 1)
              throw new UnsupportedOperationException("scene mip generation");
            var state =
                new TileFrame.State(
                    blend, src, dst, srcA, dstA, eq, mask, test, write, func, false);
            var q =
                WorldTileDraw.capture(
                    d, state, sx, sy, sw, sh, min != GL_NEAREST, mag == GL_LINEAR, min == 9987);
            q =
                new WorldTileDraw(
                    q.positions(),
                    q.uvs(),
                    q.colors(),
                    chunkDepth,
                    q.state(),
                    sx,
                    sy,
                    sw,
                    sh,
                    q.minLinear(),
                    q.magLinear(),
                    q.mipLinear());
            list.add(new ChunkSceneGpu.Draw(e, q, matrix, alpha ? alphaFunc : GL_ALWAYS, alphaRef));
          }
          case StartShader -> {
            shader = d.a;
            if (d.a != 0) {
              if (SceneShaderStore.chunkRenderShader == null
                  || d.a != SceneShaderStore.chunkRenderShader.getID()
                  || d.tex1 == null)
                throw new UnsupportedOperationException("scene shader transition");
              depthTexture = d.tex1.getID();
              chunkDepth = d.chunkDepth;
            }
          }
          case glBlendFunc -> {
            src = srcA = d.a;
            dst = dstA = d.b;
          }
          case glBlendFuncSeparate -> {
            src = d.a;
            dst = d.b;
            srcA = d.c;
            dstA = d.d;
          }
          case glBlendEquation -> eq = d.a;
          case glDepthMask -> write = d.a != 0;
          case glDepthFunc -> func = d.a;
          case glColorMask ->
              mask =
                  (d.a != 0 ? 1 : 0)
                      | (d.b != 0 ? 2 : 0)
                      | (d.c != 0 ? 4 : 0)
                      | (d.x0 != 0 ? 8 : 0);
          case glEnable, glDisable -> {
            boolean on = d.type == TextureDraw.Type.glEnable;
            switch (d.a) {
              case GL_BLEND -> blend = on;
              case GL_DEPTH_TEST -> test = on;
              case GL_ALPHA_TEST -> alpha = on;
              case GL_TEXTURE_2D -> {}
              default -> throw new UnsupportedOperationException("scene capability " + d.a);
            }
          }
          case BeginProfile, EndProfile -> {}
          default -> throw new UnsupportedOperationException("scene operation " + d.type);
        }
      }
      var region =
          ChunkSceneRegion.ENABLED
              ? ChunkSceneRegion.bounds(list, w, h)
              : ChunkSceneRegion.full(w, h);
      if (region.empty()) {
        suppress = true;
        emptyRuns++;
        emptyDraws += list.size();
        return;
      }
      if (alphaRoute) {
        // State/source/generation capture above is the same as the legacy
        // compositor. Queue the immutable run before suppressing its native
        // draws, without allocating a Slot or exchanging a destination.
        dispatchingAlpha = true;
        if (!OwnedWorldSession.alphaChunks(list, x, y, w, h, region)) {
          dispatchingAlpha = false;
          directRejected++;
          misses++;
          reason = "alpha chunk admission: " + OwnedWorldSession.chunkRejection;
          FullFrameMode.noteMissing(reason);
          return;
        }
        suppress = true;
        frameRuns++;
        directRuns++;
        directDraws += list.size();
        directPeakFrameRuns = Math.max(directPeakFrameRuns, frameRuns);
        if (frameRuns > 2) directBeyondLegacyRuns++;
        reason = "owned alpha chunk scene: " + list.size() + " caches; no scene transport";
        if (directRuns == 1 || directRuns % 5000 == 0) MenuBridge.log(summary());
        return;
      }
      Slot slot = acquire(w, h);
      if (slot == null) {
        misses++;
        reason = "scene slots busy";
        return;
      }
      slot.render(list, x, y, region);
      suppress = true;
      frameRuns++;
      runs++;
      draws += list.size();
      adapters += region.pixels() * 16;
      fullAdapters += (long) w * h * 16;
      reason = "resident Vulkan scene: " + list.size() + " caches; GPU boundary for native models";
      if (runs == 1 || runs % 5000 == 0) MenuBridge.log(summary());
    } catch (UnsupportedOperationException e) {
      // Once dispatch begins, an exception may mean an earlier owned packet
      // was submitted. Such failures must never replay through native work.
      if (dispatchingAlpha) {
        failed = true;
        throw new IllegalStateException("Alpha chunk dispatch failed; native replay forbidden", e);
      }
      misses++;
      reason = e.getMessage();
      if (alphaRoute) {
        directRejected++;
        FullFrameMode.noteMissing("chunk scene: " + reason);
      }
      if (reasons.size() < 24 && reasons.add(reason))
        MenuBridge.log("Chunk scene fallback: " + reason);
    } catch (Throwable e) {
      failed = true;
      reason = "scene stopped: " + e;
      MenuBridge.log(reason);
      e.printStackTrace();
      if (alphaRoute) {
        if (e instanceof Error error) throw error;
        throw new IllegalStateException("Alpha chunk scene failed; native replay forbidden", e);
      }
    }
  }

  void finish() {
    suppress = false;
  }

  Slot acquire(int w, int h) {
    long estimate = (long) w * h * 24 + 262144;
    if (estimate > BUDGET) return null;
    Slot replace = null;
    for (var s : slots)
      if (s.ready()) {
        if (s.w == w && s.h == h) return s;
        replace = s;
      }
    if (replace != null) {
      bytes -= replace.bytes;
      slots.remove(replace);
      replace.close();
    }
    if (slots.size() >= 2 || bytes + estimate > BUDGET) return null;
    Slot s = new Slot(w, h);
    if (bytes + s.bytes > BUDGET) {
      s.close();
      return null;
    }
    slots.add(s);
    bytes += s.bytes;
    return s.ready() ? s : null;
  }

  void poll() {
    suppress = false;
    frameRuns = 0;
    for (var slot : slots) slot.ready();
  }

  String summary() {
    return "CHUNK SCENE runs="
        + runs
        + " directSamples="
        + draws
        + " fallback="
        + misses
        + " slots="
        + slots.size()
        + " boundaryMiB="
        + (adapters / 1048576.0)
        + " fullBoundaryMiB="
        + (fullAdapters / 1048576.0)
        + " emptyRuns="
        + emptyRuns
        + " emptyDraws="
        + emptyDraws
        + " alphaDirectRuns="
        + directRuns
        + " alphaDirectDraws="
        + directDraws
        + " alphaDirectRejected="
        + directRejected
        + " alphaDirectPeakFrameRuns="
        + directPeakFrameRuns
        + " alphaDirectBeyondLegacyRuns="
        + directBeyondLegacyRuns
        + " hostPixels=0 "
        + (ChunkSceneProfile.ENABLED ? profileTotals.summary() + " " : "")
        + reason;
  }

  final class Slot implements AutoCloseable {
    final int w, h;
    final long bytes;
    ChunkTransfer transfer;
    ChunkSceneGpu gpu;
    ChunkSceneGl gl;
    ChunkSceneProfile profile;
    boolean glOwned;
    long consumed;
    List<ChunkStore.Entry> pins = new ArrayList<>();

    Slot(int w, int h) {
      this.w = w;
      this.h = h;
      try {
        transfer = new ChunkTransfer(raster.context, (long) w * h * 8);
        gpu = new ChunkSceneGpu(raster.context, w, h);
        gl = new ChunkSceneGl(w, h);
        if (ChunkSceneProfile.ENABLED)
          profile = new ChunkSceneProfile(raster.context, profileTotals);
        bytes = transfer.allocated + gpu.color.bytes + gpu.depth.bytes + (long) w * h * 8;
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    boolean ready() {
      if (!transfer.ready()) return false;
      if (consumed != 0) {
        int s = GL32.glClientWaitSync(consumed, 0, 0);
        if (s == GL32.GL_TIMEOUT_EXPIRED) return false;
        if (s == GL32.GL_WAIT_FAILED) throw new IllegalStateException("scene consumer fence");
        GL32.glDeleteSync(consumed);
        consumed = 0;
      }
      if (profile != null) profile.collect();
      for (var e : pins) e.refs--;
      pins.clear();
      return true;
    }

    void render(List<ChunkSceneGpu.Draw> list, int x, int y) {
      render(
          list,
          x,
          y,
          ChunkSceneRegion.ENABLED
              ? ChunkSceneRegion.bounds(list, w, h)
              : ChunkSceneRegion.full(w, h));
    }

    void render(List<ChunkSceneGpu.Draw> list, int x, int y, ChunkSceneRegion region) {
      if (region.empty()) return;
      long a = profile != null ? System.nanoTime() : 0;
      gpu.prepare(list);
      for (var d : list) {
        d.entry().refs++;
        pins.add(d.entry());
      }
      // Record independent Vulkan commands while preceding GL work can still run.
      // After GL signals the packed scene, only queue submission remains: do not
      // leave the GPU idle while Java constructs this command buffer.
      var cmd = transfer.begin(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
      gpu.record(cmd, transfer.buffer, list, region, profile);
      if (!glOwned) {
        transfer.beginGl();
        glOwned = true;
      }
      long b = profile != null ? System.nanoTime() : 0;
      if (profile != null) profile.gl(0);
      gl.capture(transfer.glBuffer, x, y, region);
      if (profile != null) profile.gl(1);
      transfer.endGl();
      glOwned = false;
      long c = profile != null ? System.nanoTime() : 0;
      transfer.submit(VK_ACCESS_TRANSFER_WRITE_BIT);
      long d = profile != null ? System.nanoTime() : 0;
      transfer.beginGl();
      glOwned = true;
      if (profile != null) profile.gl(2);
      gl.apply(transfer.glBuffer, x, y, region);
      if (profile != null) {
        profile.gl(3);
        long e = System.nanoTime();
        profileTotals.cpuSamples++;
        profileTotals.cpu[0] += (b - a) / 1e6;
        profileTotals.cpu[1] += (c - b) / 1e6;
        profileTotals.cpu[2] += (d - c) / 1e6;
        profileTotals.cpu[3] += (e - d) / 1e6;
      }
      consumed = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
      glFlush();
    }

    public void close() {
      if (consumed != 0) GL32.glDeleteSync(consumed);
      for (var e : pins) e.refs--;
      pins.clear();
      if (transfer != null) transfer.close();
      if (gl != null) gl.close();
      if (gpu != null) gpu.close();
      if (profile != null) profile.close();
    }
  }

  public void close() {
    glFinish();
    check(vkDeviceWaitIdle(raster.context.device), "scene teardown");
    for (var s : slots) if (s.profile != null) s.profile.collect();
    MenuBridge.log(summary());
    for (var s : slots) s.close();
    slots.clear();
  }
}
