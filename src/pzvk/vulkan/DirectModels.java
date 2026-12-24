// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL14.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.lang.reflect.Field;
import java.nio.*;
import java.util.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjglx.opengl.Display;
import zombie.core.skinnedmodel.model.VertexBufferObject;
import zombie.core.skinnedmodel.shader.Shader;

/**
 * Current-pose basicEffect replacement. Shared images stay on GPU; unsupported draws stay native.
 * The bounded geometry cache is filled once from immutable game VBOs, not from framebuffer pixels.
 */
public final class DirectModels {
  private static final boolean MODELS_OFF = Boolean.getBoolean("pz.vulkan.modelsOff");
  private static final boolean SHARED_DEPTH =
      !MODELS_OFF && !Boolean.getBoolean("pz.vulkan.keepNativeDepth");
  private static volatile boolean enabled = !MODELS_OFF, failed, closed;
  private static final boolean AUDIT = Boolean.getBoolean("pz.vulkan.modelAudit");
  private static volatile ModelInterop context;
  private static Field handleField, formatField;
  private static final LinkedHashMap<VertexBufferObject, Mesh> meshes =
      new LinkedHashMap<>(32, .75f, true);
  private static final Map<Shader, Uniforms> uniforms = new WeakHashMap<>();
  private static final Map<String, Long> reasons = new TreeMap<>();
  private static final Map<String, Long> auditedKinds = new TreeMap<>();
  private static final Set<VertexBufferObject> invalidated =
      java.util.concurrent.ConcurrentHashMap.newKeySet();
  private static final java.util.concurrent.atomic.AtomicBoolean invalidateAll =
      new java.util.concurrent.atomic.AtomicBoolean();
  private static long bytes,
      draws,
      skins,
      statics,
      fallbacks,
      imports,
      nextReport,
      sharedPixels,
      viewportPixels,
      budgetFallbacks,
      frameRoundTrips,
      maxFrameRoundTrips,
      batches,
      batchedDraws,
      batchSlotMisses;

  /**
   * Cap synchronous GL↔VK model round-trips per frame. 0 = unlimited. With ModelCompositor this
   * counts batches, not mesh parts.
   */
  private static final int ROUND_TRIP_BUDGET =
      Math.max(0, Integer.getInteger("pz.vulkan.modelRoundTripsPerFrame", 48));

  private static boolean keyDown, mouseDown, disableIgnoredLogged;
  private static volatile String summary = "waiting for models";
  private static String detail = "waiting for models";

  record Mesh(
      VertexBufferObject.Vbo handle,
      int vbo,
      int ebo,
      int count,
      ByteBuffer data,
      float[] bounds) {}

  private static final class Uniforms {
    final int program;
    final Map<String, Integer> locations = new HashMap<>();

    Uniforms(int p) {
      program = p;
    }

    int loc(String name) {
      return locations.computeIfAbsent(name, n -> glGetUniformLocation(program, n));
    }

    float scalar(String name, float fallback) {
      int l = loc(name);
      return l < 0 ? fallback : glGetUniformf(program, l);
    }

    void vector(String name, float[] out, int at, int count) {
      int l = loc(name);
      if (l < 0) return;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var b = s.mallocFloat(count);
        glGetUniformfv(program, l, b);
        for (int i = 0; i < count; i++) out[at + i] = b.get(i);
      }
    }
  }

  private record Audit(
      ModelInterop.Slot slot,
      int destination,
      int x,
      int y,
      int width,
      int height,
      String kind,
      byte[] seed) {}

  private static Audit audit;
  private static long audits, mismatches, nextAudit, auditCandidate;

  public static int depthStorageFormat(int format) {
    return format == GL_DEPTH24_STENCIL8
            && SHARED_DEPTH
            && !closed
            && MenuBridge.ownsRenderer()
            && ModelInterop.supported()
        ? GL_DEPTH32F_STENCIL8
        : format;
  }

  public static void invalidate(VertexBufferObject model) {
    if (!closed) {
      if (invalidated.size() >= 1024) {
        invalidateAll.set(true);
        invalidated.clear();
      } else invalidated.add(model);
    }
  }

  public static String status() {
    return "VK models="
        + draws
        + " static="
        + statics
        + " skinned="
        + skins
        + " batches="
        + batches
        + "/"
        + batchedDraws
        + " fallback="
        + fallbacks
        + " budgetSkip="
        + budgetFallbacks
        + " slotMiss="
        + batchSlotMisses
        + " frameRT="
        + frameRoundTrips
        + "/"
        + ROUND_TRIP_BUDGET
        + " maxRT="
        + maxFrameRoundTrips
        + " meshes="
        + meshes.size()
        + " imported="
        + imports
        + " audit="
        + audits
        + "/"
        + mismatches
        + " sharedPixels="
        + sharedPixels
        + " viewportPixels="
        + viewportPixels
        + " "
        + ModelCompositor.INSTANCE.status()
        + " "
        + NativeModels.status()
        + " "
        + InstancedModels.status()
        + " "
        + detail;
  }

  public static boolean isEnabled() {
    return enabled && !failed && !closed;
  }

  public static void setEnabled(boolean value) {
    if (!value && WorldSafetyPolicy.lockRuntimeNativeSwitch() && !MODELS_OFF) {
      if (!disableIgnoredLogged) {
        disableIgnoredLogged = true;
        MenuBridge.log(
            "Ignoring mid-session DirectModels disable (world Vulkan path locked; use"
                + " -Dpz.vulkan.modelsOff=true at startup)");
      }
      return;
    }
    enabled = value;
  }

  /**
   * Reset the per-frame round-trip budget. Does not flush batches — UIManager.render is not the
   * model RenderThread.
   */
  public static void onFrame() {
    maxFrameRoundTrips = Math.max(maxFrameRoundTrips, frameRoundTrips);
    frameRoundTrips = 0;
  }

  /**
   * Shared by Direct/Native/Instanced model paths. False → caller must leave the draw to native GL.
   */
  static boolean allowRoundTrip() {
    if (ROUND_TRIP_BUDGET > 0 && frameRoundTrips >= ROUND_TRIP_BUDGET) {
      budgetFallbacks++;
      return false;
    }
    return true;
  }

  static void noteRoundTrip() {
    frameRoundTrips++;
  }

  static void noteDrawn(int staticCount, int skinCount) {
    statics += staticCount;
    skins += skinCount;
    draws += staticCount + skinCount;
  }

  static void noteBatch(int drawn) {
    batches++;
    batchedDraws += drawn;
  }

  static void noteSharedPixels(int w, int h, int vw, int vh) {
    sharedPixels += (long) w * h;
    viewportPixels += (long) vw * vh;
  }

  static void noteBatchSlotMiss() {
    batchSlotMisses++;
  }

  static void noteFallback(String why) {
    fallback(why);
  }

  static void fail(String why) {
    failed = true;
    detail = "disabled after " + why;
    MenuBridge.log("Direct models " + detail);
  }

  static void markActive() {
    detail = "active";
    report();
  }

  static ModelInterop context() {
    return context;
  }

  /**
   * Submit queued DirectModels batches. No-op on the wrong thread (keeps pending for RenderThread).
   * Uses blocking flush so deferred body batches cannot overwrite later pants/hair (or lag a frame
   * behind).
   */
  public static void flushPending() {
    if (closed) {
      ModelCompositor.INSTANCE.clear();
      return;
    }
    if (context == null || ModelCompositor.INSTANCE.empty()) return;
    if (context.owner != Thread.currentThread()) return;
    ModelCompositor.INSTANCE.flushBlocking(context);
  }

  public static void hud() {
    if (!MenuBridge.ownsRenderer() || zombie.characters.IsoPlayer.getInstance() == null) return;
    boolean locked = WorldSafetyPolicy.lockRuntimeNativeSwitch();
    boolean key = zombie.input.GameKeyboard.isKeyDownRaw(87),
        mouse = zombie.input.Mouse.isLeftDown();
    boolean click =
        mouse
            && !mouseDown
            && zombie.input.Mouse.getXA() >= 16
            && zombie.input.Mouse.getXA() < 640
            && zombie.input.Mouse.getYA() >= 152
            && zombie.input.Mouse.getYA() < 170;
    if ((key && !keyDown) || click) setEnabled(!enabled);
    keyDown = key;
    mouseDown = mouse;
    String label =
        failed
            ? "native (model path stopped)"
            : AUDIT ? "comparison test" : enabled ? "Vulkan models" : "native models";
    zombie.ui.TextManager.instance.DrawString(
        zombie.ui.UIFont.Small, 16, 152, label + (locked ? "" : " | F11 / click"), .6, .9, 1, 1);
    zombie.ui.TextManager.instance.DrawString(
        zombie.ui.UIFont.Small, 16, 170, summary, .8, .9, 1, 1);
  }

  private static boolean fallback(String why) {
    fallbacks++;
    reasons.merge(why, 1L, Long::sum);
    detail = why;
    report();
    return WorldPresenter.skipUnsupportedModel("direct: " + why);
  }

  public static boolean draw(VertexBufferObject model, Shader shader) {
    if (!enabled || closed || failed || !MenuBridge.ownsRenderer())
      return WorldPresenter.skipUnsupportedModel("DirectModels unavailable");
    if (!WorldPresenter.sharedInteropSubmissionsAllowed()) return false;
    if (NativeModels.supports(shader)) {
      flushPending();
      return NativeModels.draw(model, shader);
    }
    if (AUDIT && (System.nanoTime() < nextAudit || ++auditCandidate % 13 != 0)) return false;
    if (shader == null
        || (!"basicEffect".equals(shader.getName()) && !"door".equals(shader.getName()))
        || shader.isInstanced())
      return fallback(
          "shader "
              + (shader == null ? "null" : shader.getName())
              + (shader != null && shader.isInstanced() ? " instanced" : ""));
    if (zombie.debug.DebugOptions.instance.debugDrawSkipVboDraw.getValue())
      return WorldPresenter.skipUnsupportedModel("debug model skip");
    try (MemoryStack s = MemoryStack.stackPush()) {
      if (invalidateAll.getAndSet(false)) {
        for (var cached : meshes.values()) MemoryUtil.memFree(cached.data);
        meshes.clear();
        bytes = 0;
      }
      for (var it = invalidated.iterator(); it.hasNext(); ) {
        Mesh old = meshes.remove(it.next());
        it.remove();
        if (old != null) {
          bytes -= old.data.capacity();
          MemoryUtil.memFree(old.data);
        }
      }
      if (!ModelInterop.supported()) return fallback("GPU sharing unavailable");
      if (glIsEnabled(GL_POLYGON_OFFSET_FILL) || glIsEnabled(GL_COLOR_LOGIC_OP))
        return fallback(
            "raster offset="
                + glIsEnabled(GL_POLYGON_OFFSET_FILL)
                + " logic="
                + glIsEnabled(GL_COLOR_LOGIC_OP));
      if (glGetInteger(GL_SAMPLES) > 1) return fallback("MSAA target");
      int program = shader.getID();
      if (glGetInteger(GL_CURRENT_PROGRAM) != program) return fallback("inactive shader");
      var u = uniforms.get(shader);
      if (u == null || u.program != program) {
        u = new Uniforms(program);
        uniforms.put(shader, u);
      }
      var vp = s.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, vp);
      int x = vp.get(0), y = vp.get(1), w = vp.get(2), h = vp.get(3);
      int originalX = x, originalY = y, originalW = w, originalH = h;
      if (w < 1 || h < 1 || w > 8192 || h > 8192) return fallback("viewport budget");
      var range = s.mallocFloat(2);
      glGetFloatv(GL_DEPTH_RANGE, range);
      if (range.get(0) != 0 || range.get(1) != 1) return fallback("depth range");
      int destination = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
      var depth = depthTarget(destination);
      int depthFormat = depth.format;
      if (srgbDrawTarget(destination)) return fallback("sRGB target");
      // Safe color bridge clears shared depth/stencil; keep native when the window needs real
      // stencil compare.
      if (destination == 0
          && depthFormat != defaultFramebufferDepthFormat()
          && glIsEnabled(GL_STENCIL_TEST)
          && glGetInteger(GL_STENCIL_BITS) > 0)
        return fallback("default framebuffer stencil bridge");
      SceneFrame.Stencil stencil = null;
      if (glIsEnabled(GL_STENCIL_TEST) && glGetInteger(GL_STENCIL_BITS) > 0) {
        if (depthFormat != GL_DEPTH24_STENCIL8 && depthFormat != GL_DEPTH32F_STENCIL8)
          return fallback("separate stencil attachment");
        stencil =
            new SceneFrame.Stencil(
                new SceneFrame.StencilFace(
                    glGetInteger(GL_STENCIL_FUNC),
                    glGetInteger(GL_STENCIL_REF),
                    glGetInteger(GL_STENCIL_VALUE_MASK),
                    glGetInteger(GL_STENCIL_WRITEMASK),
                    glGetInteger(GL_STENCIL_FAIL),
                    glGetInteger(GL_STENCIL_PASS_DEPTH_FAIL),
                    glGetInteger(GL_STENCIL_PASS_DEPTH_PASS)),
                new SceneFrame.StencilFace(
                    glGetInteger(GL_STENCIL_BACK_FUNC),
                    glGetInteger(GL_STENCIL_BACK_REF),
                    glGetInteger(GL_STENCIL_BACK_VALUE_MASK),
                    glGetInteger(GL_STENCIL_BACK_WRITEMASK),
                    glGetInteger(GL_STENCIL_BACK_FAIL),
                    glGetInteger(GL_STENCIL_BACK_PASS_DEPTH_FAIL),
                    glGetInteger(GL_STENCIL_BACK_PASS_DEPTH_PASS)));
      }
      int active = glGetInteger(GL_ACTIVE_TEXTURE), source, tw, th, levels;
      boolean minLinear, magLinear, mipLinear, repeat;
      try {
        int unit = (int) u.scalar("Texture", 0);
        glActiveTexture(GL_TEXTURE0 + unit);
        source = glGetInteger(GL_TEXTURE_BINDING_2D);
        tw = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
        th = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
        int textureFormat = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT);
        boolean rgba8 =
            textureFormat == GL_RGBA8
                || (textureFormat == GL_RGBA
                    && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_RED_SIZE) == 8
                    && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_GREEN_SIZE) == 8
                    && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_BLUE_SIZE) == 8
                    && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_ALPHA_SIZE) == 8);
        if (source == 0
            || tw < 1
            || th < 1
            || (tw & (tw - 1)) != 0
            || (th & (th - 1)) != 0
            || (long) tw * th > 4_194_304
            || !rgba8)
          return fallback("texture format=" + textureFormat + " size=" + tw + "x" + th);
        int min = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER),
            mag = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER),
            wrap = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S);
        boolean mipped = min >= GL_NEAREST_MIPMAP_NEAREST && min <= GL_LINEAR_MIPMAP_LINEAR;
        if ((!mipped && min != GL_NEAREST && min != GL_LINEAR)
            || (mag != GL_NEAREST && mag != GL_LINEAR)
            || (wrap != GL_REPEAT && wrap != GL_CLAMP_TO_EDGE)
            || wrap != glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T))
          return fallback(
              "texture sampling min="
                  + min
                  + " mag="
                  + mag
                  + " wrap="
                  + wrap
                  + "/"
                  + glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T));
        if (glGetInteger(GL33.GL_SAMPLER_BINDING) != 0
            || glGetTexParameteri(GL_TEXTURE_2D, GL12.GL_TEXTURE_BASE_LEVEL) != 0
            || glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_LOD_BIAS) != 0
            || glGetTexParameterf(GL_TEXTURE_2D, GL12.GL_TEXTURE_MIN_LOD) > 0)
          return fallback("custom texture LOD/sampler");
        if (GL.getCapabilities().GL_EXT_texture_filter_anisotropic
            && glGetTexParameterf(
                    GL_TEXTURE_2D, EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT)
                > 1) return fallback("anisotropic model texture");
        float maxLod = glGetTexParameterf(GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LOD);
        int lastMip = 31 - Integer.numberOfLeadingZeros(Math.max(tw, th));
        if (mipped && maxLod < lastMip && maxLod != (int) maxLod)
          return fallback("fractional texture max LOD");
        levels =
            mipped
                ? Math.min(
                        lastMip,
                        Math.min(
                            glGetTexParameteri(GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL),
                            (int) maxLod))
                    + 1
                : 1;
        if (levels < 1) return fallback("texture LOD range");
        for (int l = 1; l < levels; l++)
          if (glGetTexLevelParameteri(GL_TEXTURE_2D, l, GL_TEXTURE_WIDTH) != Math.max(1, tw >> l)
              || glGetTexLevelParameteri(GL_TEXTURE_2D, l, GL_TEXTURE_HEIGHT)
                  != Math.max(1, th >> l)) return fallback("incomplete texture mip chain");
        minLinear =
            min == GL_LINEAR || min == GL_LINEAR_MIPMAP_NEAREST || min == GL_LINEAR_MIPMAP_LINEAR;
        magLinear = mag == GL_LINEAR;
        mipLinear = min == GL_NEAREST_MIPMAP_LINEAR || min == GL_LINEAR_MIPMAP_LINEAR;
        repeat = wrap == GL_REPEAT;
      } finally {
        glActiveTexture(active);
      }
      Mesh mesh = mesh(model, shader.isStatic());
      var m = material(u, shader);
      var region = ModelRegion.select(mesh.bounds, m, x, y, w, h, depth.width, depth.height);
      if (region == null) return WorldPresenter.skipUnsupportedModel("model region outside target");
      if ((long) region.width() * region.height() > 4_194_304)
        return fallback("model region budget");
      if (context == null) {
        context = ModelInterop.acquireShared();
        MenuBridge.log("Direct model GPU sharing (shared render device): " + context.name);
      }
      int mask = 0;
      var b = s.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, b);
      for (int i = 0; i < 4; i++) if (b.get(i) != 0) mask |= 1 << i;
      int equation = glGetInteger(GL_BLEND_EQUATION_RGB);
      if (equation != glGetInteger(GL_BLEND_EQUATION_ALPHA))
        return fallback("separate blend equations");
      var state =
          new TileFrame.State(
              glIsEnabled(GL_BLEND),
              glGetInteger(GL_BLEND_SRC_RGB),
              glGetInteger(GL_BLEND_DST_RGB),
              glGetInteger(GL_BLEND_SRC_ALPHA),
              glGetInteger(GL_BLEND_DST_ALPHA),
              equation,
              mask,
              glIsEnabled(GL_DEPTH_TEST),
              glGetBoolean(GL_DEPTH_WRITEMASK),
              glGetInteger(GL_DEPTH_FUNC),
              false);
      int cull = 0;
      if (glIsEnabled(GL_CULL_FACE)) {
        int face = glGetInteger(GL_CULL_FACE_MODE);
        cull = face == GL_FRONT ? 1 : face == GL_BACK ? 2 : 3;
      }
      int left = originalX,
          bottom = originalY,
          right = originalX + originalW,
          top = originalY + originalH;
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        var r = s.mallocInt(4);
        glGetIntegerv(GL_SCISSOR_BOX, r);
        left = Math.max(left, r.get(0));
        bottom = Math.max(bottom, r.get(1));
        right = Math.min(right, r.get(0) + r.get(2));
        top = Math.min(top, r.get(1) + r.get(3));
      }
      if (left >= right || bottom >= top) return false;
      // Oracle path stays single-draw so comparisons remain 1:1 with native.
      if (AUDIT) {
        ModelRegion.crop(m, x, y, w, h, region);
        int rx = region.x(), ry = region.y(), rw = region.width(), rh = region.height();
        var slot = context.acquire(rw, rh, depthFormat, tw, th, levels);
        if (slot == null) return fallback("GPU slots busy or budget");
        try (SceneFrame frame = new SceneFrame(rw, rh, mesh.data)) {
          frame.sx = Math.max(0, left - rx);
          frame.sy = Math.max(0, bottom - ry);
          frame.sw = Math.max(0, Math.min(rw, right - rx) - frame.sx);
          frame.sh = Math.max(0, Math.min(rh, top - ry) - frame.sy);
          if (frame.sw == 0 || frame.sh == 0) return false;
          frame.draws.add(
              new SceneFrame.Draw(
                  0,
                  mesh.count,
                  SharedModelTarget.TEXTURE_KEY,
                  state,
                  m,
                  cull,
                  glGetInteger(GL_FRONT_FACE) == GL_CCW ? 1 : 0,
                  stencil));
          slot.prepare(frame, depthFormat, tw, th, levels, minLinear, magLinear, mipLinear, repeat);
          byte[] seed = readColor(destination, rx, ry, rw, rh);
          slot.render(frame, destination, source, rx, ry);
          nextAudit = System.nanoTime() + 100_000_000L;
          audit =
              new Audit(
                  slot,
                  destination,
                  rx,
                  ry,
                  rw,
                  rh,
                  shader.getName()
                      + "/"
                      + (shader.isStatic() ? "static" : "skinned")
                      + "/mips"
                      + levels,
                  seed);
          return false;
        }
      }
      var uncropped = new SceneFrame.Material();
      System.arraycopy(m.values, 0, uncropped.values, 0, m.values.length);
      mesh.data.position(0).limit(mesh.count * SceneFrame.STRIDE);
      if (!ModelCompositor.INSTANCE.offer(
          context,
          destination,
          depthFormat,
          depth.width,
          depth.height,
          source,
          tw,
          th,
          levels,
          minLinear,
          magLinear,
          mipLinear,
          repeat,
          mesh.data,
          mesh.count,
          uncropped,
          region,
          x,
          y,
          w,
          h,
          left,
          bottom,
          right,
          top,
          state,
          cull,
          glGetInteger(GL_FRONT_FACE) == GL_CCW ? 1 : 0,
          stencil,
          shader.isStatic(),
          originalW,
          originalH))
        return fallback(
            ModelCompositor.INSTANCE.empty() ? "frame round-trip budget" : "model batch rejected");
      return true;
    } catch (UnsupportedOperationException e) {
      return fallback(e.getMessage());
    } catch (Throwable e) {
      failed = true;
      detail = "disabled after " + e;
      MenuBridge.log("Direct models " + detail);
      e.printStackTrace();
      return WorldPresenter.skipUnsupportedModel(
          "DirectModels error " + e.getClass().getSimpleName());
    }
  }

  private static void report() {
    long now = System.nanoTime();
    if (now > nextReport) {
      nextReport = now + 10_000_000_000L;
      summary =
          "VK draws "
              + draws
              + " | batches "
              + batches
              + "/"
              + batchedDraws
              + " | native fallbacks "
              + fallbacks
              + " | budgetSkip "
              + budgetFallbacks
              + " | RT "
              + ROUND_TRIP_BUDGET
              + " | "
              + detail;
      MenuBridge.log(status() + " native reasons=" + reasons);
    }
  }

  record DepthTarget(int format, int width, int height) {}

  /**
   * True when the bound draw target is sRGB-encoded. Default FB uses GL_BACK, not
   * COLOR_ATTACHMENT0.
   */
  static boolean srgbDrawTarget(int destination) {
    if (!glIsEnabled(GL_FRAMEBUFFER_SRGB)) return false;
    int attachment = destination == 0 ? GL_BACK : GL_COLOR_ATTACHMENT0;
    return glGetFramebufferAttachmentParameteri(
            GL_DRAW_FRAMEBUFFER, attachment, GL_FRAMEBUFFER_ATTACHMENT_COLOR_ENCODING)
        == GL_SRGB;
  }

  /**
   * Window depth/stencil from bit counts. Used for blit compatibility checks, not for shared
   * export.
   */
  static int defaultFramebufferDepthFormat() {
    int depthBits = glGetInteger(GL_DEPTH_BITS), stencilBits = glGetInteger(GL_STENCIL_BITS);
    if (depthBits <= 0) throw new UnsupportedOperationException("no default depth");
    if (stencilBits > 0) {
      if (depthBits >= 32) return GL_DEPTH32F_STENCIL8;
      if (depthBits >= 24) return GL_DEPTH24_STENCIL8;
      throw new UnsupportedOperationException(
          "default depth/stencil " + depthBits + "/" + stencilBits);
    }
    if (depthBits <= 16) return GL_DEPTH_COMPONENT16;
    if (depthBits <= 24) return GL_DEPTH_COMPONENT24;
    return GL_DEPTH_COMPONENT32F;
  }

  /**
   * Shared-image format for a destination. Window D24S8 becomes D32FS8 (AMD export); blit uses a
   * safe bridge when formats differ.
   */
  static int sharedDepthFormat(int destination, int nativeFormat) {
    if (destination == 0 && nativeFormat == GL_DEPTH24_STENCIL8 && SHARED_DEPTH)
      return GL_DEPTH32F_STENCIL8;
    return nativeFormat;
  }

  static DepthTarget depthTarget(int destination) {
    if (destination == 0) {
      int window = defaultFramebufferDepthFormat();
      int width = Display.getFramebufferWidth(), height = Display.getFramebufferHeight();
      if (width < 1 || height < 1 || width > 8192 || height > 8192)
        throw new UnsupportedOperationException("default framebuffer size " + width + "x" + height);
      return new DepthTarget(sharedDepthFormat(0, window), width, height);
    }
    int
        type =
            glGetFramebufferAttachmentParameteri(
                GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE),
        id =
            glGetFramebufferAttachmentParameteri(
                GL_DRAW_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
    if (id == 0) throw new UnsupportedOperationException("no depth attachment");
    int format, width, height;
    if (type == GL_TEXTURE) {
      int old = glGetInteger(GL_TEXTURE_BINDING_2D);
      try {
        glBindTexture(GL_TEXTURE_2D, id);
        format = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT);
        width = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
        height = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
      } finally {
        glBindTexture(GL_TEXTURE_2D, old);
      }
    } else if (type == GL_RENDERBUFFER) {
      int old = glGetInteger(GL_RENDERBUFFER_BINDING);
      try {
        glBindRenderbuffer(GL_RENDERBUFFER, id);
        format = glGetRenderbufferParameteri(GL_RENDERBUFFER, GL_RENDERBUFFER_INTERNAL_FORMAT);
        width = glGetRenderbufferParameteri(GL_RENDERBUFFER, GL_RENDERBUFFER_WIDTH);
        height = glGetRenderbufferParameteri(GL_RENDERBUFFER, GL_RENDERBUFFER_HEIGHT);
      } finally {
        glBindRenderbuffer(GL_RENDERBUFFER, old);
      }
    } else throw new UnsupportedOperationException("depth attachment type");
    if (format != GL_DEPTH_COMPONENT16
        && format != GL_DEPTH_COMPONENT24
        && format != GL_DEPTH_COMPONENT32F
        && format != GL_DEPTH24_STENCIL8
        && format != GL_DEPTH32F_STENCIL8)
      throw new UnsupportedOperationException("depth format " + format);
    return new DepthTarget(format, width, height);
  }

  private static SceneFrame.Material material(Uniforms u, Shader shader) {
    var m = new SceneFrame.Material();
    var matrix = new org.joml.Matrix4f();
    VertexBufferObject.getModelViewProjection(matrix);
    matrix.get(m.values);
    u.vector("transform", m.values, 16, 16);
    if (!shader.isStatic()) {
      m.skinned();
      for (int i = 0; i < 60; i++) u.vector("MatrixPalette[" + i + "]", m.values, 32 + 16 * i, 16);
    }
    u.vector("TintColour", m.values, 992, 3);
    m.values[995] = u.scalar("Alpha", 1);
    u.vector("AmbientColour", m.values, 996, 3);
    for (int i = 0; i < 5; i++) {
      u.vector("Light" + i + "Direction", m.values, 1000 + 4 * i, 3);
      u.vector("Light" + i + "Colour", m.values, 1020 + 4 * i, 3);
    }
    m.values[1040] = u.scalar("FinalScale", 1);
    m.values[1041] = u.scalar("targetDepth", .5f);
    m.values[1042] = u.scalar("HighResDepthMultiplier", 0);
    u.vector("UVScale", m.values, 1044, 2);
    m.values[1047] = u.scalar("HueChange", 0);
    u.vector("UVOffset", m.values, 1050, 2);
    if (glIsEnabled(GL_ALPHA_TEST)) {
      m.values[1048] = glGetInteger(GL_ALPHA_TEST_FUNC);
      m.values[1049] = glGetFloat(GL_ALPHA_TEST_REF);
    }
    for (float f : m.values)
      if (!Float.isFinite(f)) throw new UnsupportedOperationException("nonfinite model uniform");
    return m;
  }

  static Mesh mesh(VertexBufferObject model, boolean isStatic) throws Exception {
    if (invalidateAll.getAndSet(false)) {
      for (var cached : meshes.values()) MemoryUtil.memFree(cached.data);
      meshes.clear();
      bytes = 0;
    }
    for (var it = invalidated.iterator(); it.hasNext(); ) {
      Mesh old = meshes.remove(it.next());
      it.remove();
      if (old != null) {
        bytes -= old.data.capacity();
        MemoryUtil.memFree(old.data);
      }
    }
    if (handleField == null) {
      handleField = VertexBufferObject.class.getDeclaredField("handle");
      handleField.setAccessible(true);
      formatField = VertexBufferObject.class.getDeclaredField("vertexFormat");
      formatField.setAccessible(true);
    }
    var vbo = (VertexBufferObject.Vbo) handleField.get(model);
    var format = (VertexBufferObject.VertexFormat) formatField.get(model);
    if (vbo == null
        || vbo.faceDataOnly
        || vbo.vboId <= 0
        || vbo.eboId <= 0
        || vbo.numElements <= 0
        || vbo.numElements > 150000
        || vbo.numElements % 3 != 0
        || vbo.vertexStride < 32) throw new UnsupportedOperationException("mesh format/budget");
    Mesh cached = meshes.get(model);
    if (cached != null
        && cached.handle == vbo
        && cached.vbo == vbo.vboId
        && cached.ebo == vbo.eboId
        && cached.count == vbo.numElements) return cached;
    if (cached != null) {
      bytes -= cached.data.capacity();
      MemoryUtil.memFree(cached.data);
      meshes.remove(model);
    }
    int[] offsets = {
      offset(format, VertexBufferObject.VertexType.VertexArray, 12),
      offset(format, VertexBufferObject.VertexType.NormalArray, 12),
      offset(format, VertexBufferObject.VertexType.TextureCoordArray, 8),
      offset(format, VertexBufferObject.VertexType.BlendWeightArray, 16),
      offset(format, VertexBufferObject.VertexType.BlendIndexArray, 16)
    };
    if (offsets[0] < 0
        || offsets[1] < 0
        || offsets[2] < 0
        || (!isStatic && (offsets[3] < 0 || offsets[4] < 0)))
      throw new UnsupportedOperationException("mesh attributes");
    int old = glGetInteger(GL_ARRAY_BUFFER_BINDING);
    ByteBuffer raw = null, index = null, expanded = null;
    try {
      glBindBuffer(GL_ARRAY_BUFFER, vbo.vboId);
      int size = glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE);
      if (size <= 0 || size > 8 * 1024 * 1024 || size % vbo.vertexStride != 0)
        throw new UnsupportedOperationException("VBO budget");
      raw = MemoryUtil.memAlloc(size).order(ByteOrder.nativeOrder());
      glGetBufferSubData(GL_ARRAY_BUFFER, 0, raw);
      glBindBuffer(GL_ARRAY_BUFFER, vbo.eboId);
      if (glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE) < vbo.numElements * 4)
        throw new UnsupportedOperationException("index buffer size");
      index = MemoryUtil.memAlloc(vbo.numElements * 4).order(ByteOrder.nativeOrder());
      glGetBufferSubData(GL_ARRAY_BUFFER, 0, index);
      expanded =
          MemoryUtil.memAlloc(vbo.numElements * SceneFrame.STRIDE).order(ByteOrder.nativeOrder());
      for (int i = 0; i < vbo.numElements; i++) {
        int idx = index.getInt(i * 4);
        if (idx < 0 || idx >= size / vbo.vertexStride)
          throw new UnsupportedOperationException("index range");
        int base = idx * vbo.vertexStride;
        for (int a = 0; a < 5; a++)
          for (int n = 0; n < (a < 2 ? 3 : a == 2 ? 2 : 4); n++) {
            float value =
                offsets[a] < 0
                    ? (a == 3 && n == 0 ? 1 : 0)
                    : raw.getFloat(base + offsets[a] + n * 4);
            if (!Float.isFinite(value)
                || (a == 4 && (value < 0 || value >= 60 || value != (int) value)))
              throw new UnsupportedOperationException("invalid mesh vertex");
            expanded.putFloat(value);
          }
      }
      expanded.flip();
      while (!meshes.isEmpty()
          && (meshes.size() >= 256 || bytes + expanded.capacity() > 64L * 1024 * 1024)) {
        var it = meshes.entrySet().iterator();
        var e = it.next();
        bytes -= e.getValue().data.capacity();
        MemoryUtil.memFree(e.getValue().data);
        it.remove();
      }
      float[] bounds = ModelRegion.bounds(expanded);
      // A second UV channel occupies the unused weights of static meshes. Compute bounds first.
      if (isStatic) {
        int seen = 0, uv2 = -1;
        for (int a = 0; a < format.getNumElements(); a++) {
          var e = format.getElement(a);
          if (e.type == VertexBufferObject.VertexType.TextureCoordArray && ++seen == 2) {
            if (e.byteSize != 8 || e.byteOffset < 0 || e.byteOffset + 8 > vbo.vertexStride)
              throw new UnsupportedOperationException("secondary UV format");
            uv2 = e.byteOffset;
            break;
          }
        }
        if (uv2 >= 0)
          for (int i = 0; i < vbo.numElements; i++) {
            int base = index.getInt(i * 4) * vbo.vertexStride + uv2;
            float u2 = raw.getFloat(base), v2 = raw.getFloat(base + 4);
            if (!Float.isFinite(u2) || !Float.isFinite(v2))
              throw new UnsupportedOperationException("secondary UV data");
            expanded
                .putFloat(i * SceneFrame.STRIDE + 32, u2)
                .putFloat(i * SceneFrame.STRIDE + 36, v2);
          }
      }
      cached = new Mesh(vbo, vbo.vboId, vbo.eboId, vbo.numElements, expanded, bounds);
      meshes.put(model, cached);
      bytes += expanded.capacity();
      expanded = null;
      imports++;
      return cached;
    } finally {
      glBindBuffer(GL_ARRAY_BUFFER, old);
      if (raw != null) MemoryUtil.memFree(raw);
      if (index != null) MemoryUtil.memFree(index);
      if (expanded != null) MemoryUtil.memFree(expanded);
    }
  }

  private static int offset(
      VertexBufferObject.VertexFormat format, VertexBufferObject.VertexType type, int size) {
    int i = format.indexOf(type);
    if (i < 0) return -1;
    var e = format.getElement(i);
    if (e.byteSize != size || e.byteOffset < 0 || e.byteOffset + size > format.getStride())
      throw new UnsupportedOperationException("attribute " + type);
    return e.byteOffset;
  }

  /** Test-only pixel oracle. Native calls are intentionally retained in this mode. */
  public static void auditNative() {
    NativeModels.auditNative();
    if (audit == null) return;
    var a = audit;
    audit = null;
    byte[] nativePixels = readColor(a.destination, a.x, a.y, a.width, a.height),
        vkPixels = readColor(a.slot.target.fbo, 0, 0, a.width, a.height);
    int bad = 0, max = 0, changed = 0;
    long error = 0;
    for (int i = 0; i < nativePixels.length; i++) {
      int d = Math.abs((nativePixels[i] & 255) - (vkPixels[i] & 255));
      max = Math.max(max, d);
      error += d;
      if (d > 3) bad++;
      if (nativePixels[i] != a.seed[i]) changed++;
    }
    float[] nativeDepth = readDepth(a.destination, a.x, a.y, a.width, a.height),
        vkDepth = readDepth(a.slot.target.fbo, 0, 0, a.width, a.height);
    int badDepth = 0;
    float depthError = 0;
    for (int i = 0; i < nativeDepth.length; i++) {
      float d = Math.abs(nativeDepth[i] - vkDepth[i]);
      depthError = Math.max(depthError, d);
      if (!Float.isFinite(d) || d > 3f / 65535) badDepth++;
    }
    String auditKey = a.kind + (changed > 0 ? " visible" : " empty");
    boolean firstKind = !auditedKinds.containsKey(auditKey);
    auditedKinds.merge(auditKey, 1L, Long::sum);
    audits++;
    if (bad > 0 || badDepth > 0) mismatches++;
    if (firstKind || audits <= 20 || audits % 25 == 0 || bad > 0 || badDepth > 0)
      MenuBridge.log(
          "MODEL ORACLE "
              + a.kind
              + " "
              + a.width
              + "x"
              + a.height
              + " samples="
              + audits
              + " changedChannels="
              + changed
              + " badChannels="
              + bad
              + " max="
              + max
              + " mean="
              + ((double) error / nativePixels.length)
              + " badDepth="
              + badDepth
              + " depthError="
              + depthError);
    report();
  }

  static byte[] readColor(int fbo, int x, int y, int w, int h) {
    int old = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        pbo = glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
    ByteBuffer pixels = MemoryUtil.memAlloc(w * h * 4);
    glPushClientAttrib(GL_CLIENT_PIXEL_STORE_BIT);
    try {
      glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
      glPixelStorei(GL_PACK_ALIGNMENT, 1);
      glPixelStorei(GL_PACK_ROW_LENGTH, 0);
      glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
      glPixelStorei(GL_PACK_SKIP_ROWS, 0);
      glPixelStorei(GL_PACK_SWAP_BYTES, 0);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
      glReadPixels(x, y, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
      byte[] result = new byte[pixels.remaining()];
      pixels.get(result);
      return result;
    } finally {
      MemoryUtil.memFree(pixels);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, old);
      glPopClientAttrib();
      glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo);
    }
  }

  static float[] readDepth(int fbo, int x, int y, int w, int h) {
    int old = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        pbo = glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
    FloatBuffer pixels = MemoryUtil.memAllocFloat(w * h);
    glPushClientAttrib(GL_CLIENT_PIXEL_STORE_BIT);
    try {
      glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
      glPixelStorei(GL_PACK_ALIGNMENT, 1);
      glPixelStorei(GL_PACK_ROW_LENGTH, 0);
      glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
      glPixelStorei(GL_PACK_SKIP_ROWS, 0);
      glPixelStorei(GL_PACK_SWAP_BYTES, 0);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
      glReadPixels(x, y, w, h, GL_DEPTH_COMPONENT, GL_FLOAT, pixels);
      float[] result = new float[pixels.remaining()];
      pixels.get(result);
      return result;
    } finally {
      MemoryUtil.memFree(pixels);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, old);
      glPopClientAttrib();
      glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, pbo);
    }
  }

  public static void close() {
    closed = true;
    flushPending();
    InstancedModels.close();
    NativeModels.close();
    ModelCompositor.INSTANCE.clear();
    if (context != null) {
      context.close();
      context = null;
    }
    for (var m : meshes.values()) MemoryUtil.memFree(m.data);
    meshes.clear();
    uniforms.clear();
    invalidated.clear();
    bytes = 0;
    MenuBridge.log(status() + " native reasons=" + reasons + " audited kinds=" + auditedKinds);
  }

  private DirectModels() {}
}
