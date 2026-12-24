// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.*;
import static org.lwjgl.opengl.GL30.*;

import java.nio.ByteBuffer;
import java.util.*;
import org.lwjglx.opengl.Display;
import zombie.core.Core;
import zombie.core.SpriteRenderer;
import zombie.core.sprite.SpriteRenderState;
import zombie.core.textures.TextureFBO;
import zombie.ui.UIManager;

/** Captures world HUD/cursor geometry and commits it as the last Vulkan pass over WorldTarget. */
public final class WorldUi {
  private static OffscreenUi portable;
  private static GlUiOutput output;
  private static boolean failed, directFailed;
  private static UiFrame pending, committed;
  private static long pendingEpoch = -1, committedEpoch = -1;
  private static final ThreadLocal<Boolean> cursorRedirect = ThreadLocal.withInitial(() -> false);
  private static volatile long frames,
      fallbacks,
      directFrames,
      overlayFrames,
      cursorFrames,
      staleDrops;
  private static final Map<String, Long> reasons = new TreeMap<>();
  private static long nextReport;

  private WorldUi() {}

  public static String status() {
    return "worldUi direct="
        + directFrames
        + " overlay="
        + overlayFrames
        + " cursor="
        + cursorFrames
        + " legacy="
        + frames
        + " fallback="
        + fallbacks
        + " stale="
        + staleDrops
        + " directDisabled="
        + directFailed
        + " "
        + reasons
        + " "
        + PresentBridge.status();
  }

  public static boolean draw(SpriteRenderState state) {
    if (WorldPresenter.targetUiRequested() && !directFailed) return capture(state);
    return legacy(state);
  }

  /**
   * Keep the native UI-FBO raster as a same-frame fallback sidecar; its stock composite is skipped
   * on commit.
   */
  private static boolean capture(SpriteRenderState state) {
    if (!MenuBridge.ownsRenderer()
        || MenuBridge.isMainMenu()
        || Boolean.getBoolean("pz.vulkan.worldUiOff")) return false;
    if (!UIManager.useUiFbo
        || UIManager.uiFbo == null
        || state == null
        || state.stateUi == null
        || state.stateUi.numSprites == 0) {
      fallback("UI FBO batch unavailable");
      return false;
    }
    closePending();
    for (int i = 0; i < state.numSprites; i++)
      if (state.sprite[i].type == zombie.core.textures.TextureDraw.Type.DrawImGui) {
        overlayFrames++;
        fallback("ImGui tail requires ordered GL overlay");
        return false;
      }
    try {
      int w = Core.getInstance().getScreenWidth(), h = Core.getInstance().getScreenHeight();
      if (w < 1 || h < 1) throw new UnsupportedOperationException("HUD extent unavailable");
      pending = PzUiAdapter.captureHud(state.stateUi, w, h);
      pendingEpoch = WorldPresenter.frameRevision();
      if (portable != null || output != null) closeLegacy();
    } catch (UnsupportedOperationException e) {
      fallback(e.getMessage());
    } catch (Throwable e) {
      directFailed = true;
      fallback("capture error: " + e);
      MenuBridge.log("World Vulkan HUD direct path disabled; using Phase 3 UI: " + e);
    }
    return false;
  }

  /** Called from the drawElements hook for the stock full-screen UI-FBO quad. */
  public static boolean commitComposite(int start, int length, int startIndex, int endIndex) {
    if (directFailed
        || pending == null
        || committed != null
        || pendingEpoch != WorldPresenter.frameRevision()
        || length != 4
        || endIndex - startIndex != 6
        || !WorldPresenter.targetUiRequested()) return false;
    try {
      TextureFBO fbo = UIManager.uiFbo;
      if (fbo == null
          || fbo.getTexture() == null
          || fbo.getTexture().getID() != glGetInteger(GL_TEXTURE_BINDING_2D)) return false;
      WorldPresenter.prepareWorldUi(pending);
      committed = pending;
      committedEpoch = pendingEpoch;
      pending = null;
      pendingEpoch = -1;
      directFrames++;
      return true;
    } catch (UnsupportedOperationException e) {
      fallback("preflight: " + e);
      closePending();
      return false;
    } catch (Throwable e) {
      directFailed = true;
      fallback("preflight fatal: " + e);
      closePending();
      MenuBridge.log("World Vulkan HUD direct path disabled; using Phase 3 UI: " + e);
      return false;
    }
  }

  static UiFrame committed(long epoch) {
    if (committed == null) return null;
    if (committedEpoch == epoch) return committed;
    staleDrops++;
    fallback("HUD frame crossed present epoch");
    closeCommitted();
    return null;
  }

  static void finish(UiFrame frame, boolean success) {
    if (frame == null || frame != committed) return;
    if (!success) fallback("direct HUD present failed");
    closeCommitted();
  }

  static boolean restoreSidecar() {
    if (committed == null || UIManager.uiFbo == null || UIManager.uiFbo.getTexture() == null)
      return false;
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    int active = glGetInteger(GL_ACTIVE_TEXTURE),
        program = glGetInteger(org.lwjgl.opengl.GL20.GL_CURRENT_PROGRAM),
        matrix = glGetInteger(GL_MATRIX_MODE);
    int w = Display.getFramebufferWidth(), h = Display.getFramebufferHeight();
    try {
      glBindFramebuffer(GL_FRAMEBUFFER, 0);
      glPushAttrib(GL_ALL_ATTRIB_BITS);
      glMatrixMode(GL_PROJECTION);
      glPushMatrix();
      glLoadIdentity();
      glOrtho(0, w, h, 0, -1, 1);
      glMatrixMode(GL_MODELVIEW);
      glPushMatrix();
      glLoadIdentity();
      glMatrixMode(GL_TEXTURE);
      glPushMatrix();
      glLoadIdentity();
      org.lwjgl.opengl.GL20.glUseProgram(0);
      glActiveTexture(GL_TEXTURE0);
      glEnable(GL_TEXTURE_2D);
      glBindTexture(GL_TEXTURE_2D, UIManager.uiFbo.getTexture().getID());
      glTexEnvi(GL_TEXTURE_ENV, GL_TEXTURE_ENV_MODE, GL_MODULATE);
      glDisable(GL_DEPTH_TEST);
      glDisable(GL_STENCIL_TEST);
      glDisable(GL_ALPHA_TEST);
      glDisable(GL_CULL_FACE);
      glDisable(GL_SCISSOR_TEST);
      glEnable(GL_BLEND);
      org.lwjgl.opengl.GL14.glBlendFuncSeparate(
          GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA);
      glViewport(0, 0, w, h);
      glColor4f(1, 1, 1, 1);
      glColorMask(true, true, true, true);
      glDepthMask(false);
      glBegin(GL_QUADS);
      glTexCoord2f(0, 1);
      glVertex2f(0, 0);
      glTexCoord2f(1, 1);
      glVertex2f(w, 0);
      glTexCoord2f(1, 0);
      glVertex2f(w, h);
      glTexCoord2f(0, 0);
      glVertex2f(0, h);
      glEnd();
      glFlush();
      overlayFrames++;
      fallback("restored native UI sidecar after Vulkan present fallback");
      return true;
    } catch (Throwable e) {
      fallback("UI sidecar restore failed: " + e);
      return false;
    } finally {
      try {
        glActiveTexture(GL_TEXTURE0);
        glMatrixMode(GL_TEXTURE);
        glPopMatrix();
        glMatrixMode(GL_MODELVIEW);
        glPopMatrix();
        glMatrixMode(GL_PROJECTION);
        glPopMatrix();
        glMatrixMode(matrix);
        glPopAttrib();
        org.lwjgl.opengl.GL20.glUseProgram(program);
      } catch (Throwable ignored) {
      }
      glActiveTexture(active);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
    }
  }

  static void afterFrame() {
    if (pending != null) {
      overlayFrames++;
      closePending();
    }
    if (committed != null) {
      staleDrops++;
      fallback("committed HUD was not presented");
      closeCommitted();
    }
  }

  public static void beginCursorCapture() {
    if (directFailed
        || !WorldPresenter.targetUiConfigured()
        || MenuBridge.isMainMenu()
        || !UIManager.useUiFbo
        || cursorRedirect.get()) return;
    try {
      var ui = SpriteRenderer.instance.getPopulatingState().stateUi;
      if (ui.active) return;
      ui.active = true;
      cursorRedirect.set(true);
      cursorFrames++;
    } catch (Throwable e) {
      fallback("cursor capture: " + e);
    }
  }

  public static void endCursorCapture() {
    if (!cursorRedirect.get()) return;
    try {
      SpriteRenderer.instance.getPopulatingState().stateUi.active = false;
    } finally {
      cursorRedirect.set(false);
    }
  }

  private static boolean legacy(SpriteRenderState state) {
    if (!MenuBridge.ownsRenderer()
        || MenuBridge.isMainMenu()
        || failed
        || Boolean.getBoolean("pz.vulkan.worldUiOff")) return false;
    if (!UIManager.useUiFbo || UIManager.uiFbo == null || state == null) return false;
    var ui = state.stateUi;
    if (ui == null || ui.numSprites == 0) return false;
    PresentBridge.worldGl();
    try {
      int w = Core.getInstance().getScreenWidth(), h = Core.getInstance().getScreenHeight();
      if (w < 1 || h < 1 || Display.getFramebufferWidth() < 1 || Display.getFramebufferHeight() < 1)
        return false;
      if (UIManager.uiFbo.getWidth() != w || UIManager.uiFbo.getHeight() != h)
        throw new UnsupportedOperationException("UI FBO size mismatch");
      try (UiFrame frame = PzUiAdapter.captureHud(ui, w, h)) {
        if (portable == null) {
          portable = new OffscreenUi();
          output = new GlUiOutput();
          MenuBridge.log("World HUD Vulkan device: " + portable.device());
        }
        portable.clearTransparent(true);
        ByteBuffer pixels = portable.render(frame, w, h);
        upload(UIManager.uiFbo, pixels, w, h);
        frames++;
        report();
        if (frames == 1 || frames % 1800 == 0)
          MenuBridge.log(
              "WORLD HUD Vulkan frame="
                  + frames
                  + " draws="
                  + frame.draws.size()
                  + " textures="
                  + frame.textures.size()
                  + " "
                  + w
                  + "x"
                  + h
                  + "; native UI FBO batch skipped; single GL present");
        return true;
      }
    } catch (UnsupportedOperationException e) {
      fallbacks++;
      reasons.merge(e.getMessage(), 1L, Long::sum);
      report();
      return false;
    } catch (Throwable e) {
      failed = true;
      MenuBridge.log("World HUD Vulkan disabled: " + e);
      e.printStackTrace();
      close();
      return false;
    }
  }

  private static void upload(TextureFBO fbo, ByteBuffer pixels, int w, int h) {
    int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),
        read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int tex = glGetInteger(GL_TEXTURE_BINDING_2D),
        pbo = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    try {
      fbo.startDrawing(false, false);
      output.show(pixels, w, h);
    } finally {
      fbo.endDrawing();
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindTexture(GL_TEXTURE_2D, tex);
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
      glActiveTexture(active);
    }
  }

  private static void fallback(String reason) {
    fallbacks++;
    reasons.merge(reason == null ? "unknown" : reason, 1L, Long::sum);
    report();
  }

  private static void report() {
    if (System.nanoTime() > nextReport) {
      nextReport = System.nanoTime() + 10_000_000_000L;
      MenuBridge.log(status());
    }
  }

  private static void closeLegacy() {
    try {
      if (portable != null) {
        portable.close();
        portable = null;
      }
      if (output != null) {
        output.close();
        output = null;
      }
    } catch (Throwable e) {
      MenuBridge.log("World HUD cleanup: " + e);
    }
  }

  private static void closePending() {
    UiFrame old = pending;
    pending = null;
    pendingEpoch = -1;
    if (old != null) old.close();
  }

  private static void closeCommitted() {
    UiFrame old = committed;
    committed = null;
    committedEpoch = -1;
    if (old != null) old.close();
  }

  static void phase4Fallback(String reason) {
    if (committed != null) restoreSidecar();
    closePending();
    closeCommitted();
    directFailed = true;
    fallback("Phase 4 fallback: " + reason);
  }

  public static void close() {
    closePending();
    closeCommitted();
    closeLegacy();
    cursorRedirect.remove();
  }
}
