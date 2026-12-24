// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;

import java.util.Locale;
import org.lwjgl.system.MemoryStack;
import zombie.core.SpriteRenderer;
import zombie.core.textures.TextureFBO;

/** Settings cross threads as one immutable value; resolution changes latch at a world FBO begin. */
public final class Upscaling {
  public enum Quality {
    OFF(1),
    ULTRA_QUALITY(1.3f),
    QUALITY(1.5f),
    BALANCED(1.7f),
    PERFORMANCE(2);
    final float ratio;

    Quality(float ratio) {
      this.ratio = ratio;
    }

    static Quality parse(String name) {
      return valueOf(name.toUpperCase(Locale.ROOT).replace(' ', '_'));
    }
  }

  record Settings(Quality quality, float sharpness) {}

  static volatile Settings settings =
      new Settings(Quality.parse(System.getProperty("pz.vulkan.fsr", "off")), .2f);
  private static volatile String reason = "Off";
  private static volatile long frames;
  private static volatile String dimensions = "native";
  private static boolean ready, failed;
  // Render-thread state; logical camera coordinates and the game's zoom are never changed.
  static int worldFbo, worldTexture, outputW, outputH, renderW, renderH;
  static float scaleX = 1, scaleY = 1, sharpness;
  private static int[] logical, physical, logicalScissor, physicalScissor;
  private static boolean internalViewport;
  private static int rescueTexture, rescueFbo, rescueW, rescueH;
  private static final boolean TRACE = Boolean.getBoolean("pz.vulkan.fsrTrace");

  private static void trace(String site) {
    if (TRACE && frames >= 100 && frames < 102)
      MenuBridge.log(
          "FSRTRACE "
              + site
              + " bound="
              + glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING)
              + " world="
              + worldFbo
              + " viewport="
              + java.util.Arrays.toString(state(GL_VIEWPORT))
              + " logical="
              + java.util.Arrays.toString(logical));
  }

  public static void configure(String quality, float sharpness) {
    Quality q = Quality.parse(quality);
    if (!Float.isFinite(sharpness) || sharpness < 0 || sharpness > 1)
      throw new IllegalArgumentException("FSR sharpness needs 0..1");
    String override = System.getProperty("pz.vulkan.fsr");
    if (override != null) q = Quality.parse(override);
    settings = new Settings(q, sharpness);
  }

  public static String status() {
    return "FSR 1: "
        + settings.quality()
        + " | "
        + dimensions
        + " | frames="
        + frames
        + " | "
        + reason;
  }

  static boolean requested() {
    return settings.quality() != Quality.OFF;
  }

  static boolean needsPreparation() {
    return requested() && !ready && !failed;
  }

  static boolean scaled(int texture) {
    return texture == worldTexture && (scaleX < 1 || scaleY < 1);
  }

  static int extent(int size, Quality quality) {
    return Math.max(1, Math.round(size / quality.ratio));
  }

  static void prepared() {
    ready = true;
  }

  static void presented() {
    frames++;
    reason = "EASU + RCAS; native-resolution UI";
    dimensions = renderW + "x" + renderH + " -> " + outputW + "x" + outputH;
  }

  static void disable(String why) {
    failed = true;
    reason = why;
    MenuBridge.log("FSR disabled: " + why);
  }

  private static TextureFBO world() {
    try {
      return SpriteRenderer.instance.getRenderingState().fbo;
    } catch (NullPointerException e) {
      return null;
    }
  }

  public static void beforeBind() {
    restoreViewport();
  }

  public static void afterBind(TextureFBO bound, boolean begin) {
    trace("bind " + begin + " id=" + bound.getBufferId());
    if (!requested() && scaleX == 1 && scaleY == 1) return;
    TextureFBO fbo = world();
    if (fbo == null
        || fbo.getBufferId() == 0
        || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != fbo.getBufferId()) return;
    if (begin && bound == fbo) {
      worldFbo = fbo.getBufferId();
      worldTexture = fbo.getTexture().getID();
      scaleX = scaleY = 1;
      Settings config = settings;
      sharpness = config.sharpness();
      if (config.quality() == Quality.OFF) {
        reason = "Off";
        dimensions = "native";
        return;
      }
      if (failed || !ready) {
        if (!failed) reason = "Waiting for Vulkan composition";
        return;
      }
      if (zombie.characters.IsoPlayer.numPlayers != 1
          || zombie.characters.IsoPlayer.getInstance() == null) {
        reason = "Native resolution: split-screen/menu";
        return;
      }
      if (WorldPresenter.targetRequested()
          || Boolean.getBoolean("pz.vulkan.compositionOff")
          || Boolean.getBoolean("pz.vulkan.compositionAudit")) {
        reason = "Native resolution: incompatible experimental route";
        return;
      }
      if (zombie.core.SceneShaderStore.weatherShader == null
          || !zombie.debug.DebugOptions.instance.fboRenderChunk.useWeatherShader.getValue()) {
        reason = "Native resolution: scene shader disabled";
        return;
      }
      outputW = zombie.core.Core.getInstance().getScreenWidth();
      outputH = zombie.core.Core.getInstance().getScreenHeight();
      if (outputW < 64
          || outputH < 64
          || outputW > 4096
          || outputH > 4096
          || (long) outputW * outputH > 4096L * 2160) {
        reason = "Native resolution: size outside FSR budget";
        return;
      }
      renderW = extent(outputW, config.quality());
      renderH = extent(outputH, config.quality());
      scaleX = (float) renderW / outputW;
      scaleY = (float) renderH / outputH;
    }
    applyViewport();
  }

  public static long viewport(int x, int y, int width, int height) {
    if (!internalViewport
        && (scaleX < 1 || scaleY < 1)
        && worldFbo != 0
        && glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == worldFbo
        && x == 0
        && y == 0
        && width == outputW
        && height == outputH) {
      logical = new int[] {x, y, width, height};
      physical = scaledRect(logical);
      width = physical[2];
      height = physical[3];
    }
    return ((long) width << 32) | (height & 0xffffffffL);
  }

  public static long scissor(int x, int y, int width, int height) {
    if (!internalViewport
        && (scaleX < 1 || scaleY < 1)
        && worldFbo != 0
        && glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == worldFbo
        && x == 0
        && y == 0
        && width == outputW
        && height == outputH) {
      logicalScissor = new int[] {x, y, width, height};
      physicalScissor = scaledRect(logicalScissor);
      width = physicalScissor[2];
      height = physicalScissor[3];
    }
    return ((long) width << 32) | (height & 0xffffffffL);
  }

  private static int[] state(int id) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var b = s.mallocInt(4);
      glGetIntegerv(id, b);
      return new int[] {b.get(0), b.get(1), b.get(2), b.get(3)};
    }
  }

  private static boolean equal(int[] a, int[] b) {
    return java.util.Arrays.equals(a, b);
  }

  private static int[] scaledRect(int[] r) {
    int x = Math.round(r[0] * scaleX), y = Math.round(r[1] * scaleY);
    return new int[] {
      x,
      y,
      Math.max(1, Math.round((r[0] + r[2]) * scaleX) - x),
      Math.max(1, Math.round((r[1] + r[3]) * scaleY) - y)
    };
  }

  private static void applyViewport() {
    if (scaleX == 1 && scaleY == 1
        || worldFbo == 0
        || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != worldFbo) return;
    int[] v = state(GL_VIEWPORT);
    if (equal(v, physical)) return;
    // Scaling is restricted to the whole single-player scene, never atlases/chunk caches/FX
    // targets.
    if (v[0] != 0 || v[1] != 0 || v[2] != outputW || v[3] != outputH) return;
    logical = v;
    physical = scaledRect(v);
    glViewport(physical[0], physical[1], physical[2], physical[3]);
    trace("scaled");
    logicalScissor = state(GL_SCISSOR_BOX);
    physicalScissor = scaledRect(logicalScissor);
    glScissor(physicalScissor[0], physicalScissor[1], physicalScissor[2], physicalScissor[3]);
  }

  private static void restoreViewport() {
    internalViewport = true;
    try {
      if (logical != null && equal(state(GL_VIEWPORT), physical))
        glViewport(logical[0], logical[1], logical[2], logical[3]);
      if (logicalScissor != null && equal(state(GL_SCISSOR_BOX), physicalScissor))
        glScissor(logicalScissor[0], logicalScissor[1], logicalScissor[2], logicalScissor[3]);
    } finally {
      internalViewport = false;
    }
    logical = physical = logicalScissor = physicalScissor = null;
  }

  /** Recover the current reduced world for the unmodified native screen shader; no frozen frame. */
  static void recover() {
    if (scaleX == 1 && scaleY == 1) return;
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),
        tex = glGetInteger(GL_TEXTURE_BINDING_2D),
        unpack = glGetInteger(org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
    try {
      if (rescueW != outputW || rescueH != outputH) {
        deleteRescue();
        rescueW = outputW;
        rescueH = outputH;
        rescueTexture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, rescueTexture);
        org.lwjgl.opengl.GL15.glBindBuffer(org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        glTexImage2D(
            GL_TEXTURE_2D, 0, GL_RGBA8, outputW, outputH, 0, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
        rescueFbo = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, rescueFbo);
        glFramebufferTexture2D(
            GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, rescueTexture, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
          throw new IllegalStateException("FSR recovery FBO");
      }
      EffectGpu.blit(worldFbo, rescueFbo, 0, 0, renderW, renderH, 0, 0, outputW, outputH);
      EffectGpu.blit(rescueFbo, worldFbo, 0, 0, outputW, outputH, 0, 0, outputW, outputH);
      scaleX = scaleY = 1;
    } finally {
      glBindTexture(GL_TEXTURE_2D, tex);
      org.lwjgl.opengl.GL15.glBindBuffer(org.lwjgl.opengl.GL21.GL_PIXEL_UNPACK_BUFFER, unpack);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
    }
  }

  private static void deleteRescue() {
    if (rescueFbo != 0) glDeleteFramebuffers(rescueFbo);
    if (rescueTexture != 0) glDeleteTextures(rescueTexture);
    rescueFbo = rescueTexture = rescueW = rescueH = 0;
  }

  public static void close() {
    restoreViewport();
    deleteRescue();
    ready = false;
    worldFbo = worldTexture = 0;
    scaleX = scaleY = 1;
  }

  private Upscaling() {}
}
