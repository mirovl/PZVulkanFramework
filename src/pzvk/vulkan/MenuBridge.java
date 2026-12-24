// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.*;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.system.Platform;
import org.lwjglx.opengl.Display;
import zombie.core.Core;
import zombie.core.SpriteRenderer;

/**
 * PZ main-menu adapter. UI geometry is drawn directly by Vulkan; world HUD uses WorldUi + single
 * present owner.
 */
public final class MenuBridge {

  private static volatile boolean enabled, mainMenu, failed;

  private static boolean rendered;
  private static final MenuEpoch lifecycle = new MenuEpoch();
  private static long appliedRevision = -1;
  private static volatile Thread owner;
  private static volatile WindowsSurface visibleSurface;
  private static volatile boolean closeRequested;

  private static WindowsSurface window;

  private static VulkanPresenter presenter;

  private static OffscreenUi portable;

  private static GlUiOutput output;

  private static boolean portablePath;

  private static volatile String status = "not loaded", device = "";

  private static volatile long frames;

  private static final Set<String> fallbacks = new HashSet<>();

  private MenuBridge() {}

  public static void load() {

    if (!RendererOwnership.claim()) {
      status = "blocked: renderer owned by " + System.getProperty("pz.renderer.owner");
      log(status);
      return;
    }

    portablePath = Platform.get() != Platform.WINDOWS || Boolean.getBoolean("pz.vulkan.portableUi");

    enabled = true;
    status = "waiting for main menu";
    log(
        "v0.23.11 loaded; owner-thread menu transitions; private Vulkan chunk scene sampling;"
            + " buffer interop only.");

    log(SpirvCache.status());
  }

  public static void mainMenu(boolean value) {
    // GameThread only publishes intent. It never detaches, adopts or destroys a live device.
    lifecycle.request(
        value,
        () -> {
          mainMenu = value;
          if (value) PresentBridge.none();
          else PresentBridge.worldGl();
        });
    if (!value) hideAsync();
    log(
        value
            ? "MainScreenState entered; transition queued"
            : "MainScreenState left; WORLD_GL released immediately; owner-thread handoff queued");
  }

  private static void hideAsync() {
    WindowsSurface surface = visibleSurface;
    if (surface != null)
      try {
        surface.forceHide();
      } catch (Throwable ignored) {
      }
  }

  private static void drain() {
    if (Thread.currentThread() != owner) return;
    if (closeRequested) {
      closeRequested = false;
      closeOwned();
    }
    long revision = lifecycle.revision();
    if (revision == appliedRevision) return;
    // Even an exit/re-entry between two render calls retires the previous epoch.
    if (appliedRevision >= 0) {
      rendered = false;
      visibleSurface = null;
      WindowsSurface surface = window;
      VulkanPresenter device = presenter;
      window = null;
      presenter = null;
      if (surface != null)
        try {
          surface.forceHide();
        } catch (Throwable ignored) {
        }
      if (WorldPresenter.enabled() && !portablePath && (surface != null || device != null))
        WorldPresenter.adopt(surface, device);
      else {
        if (device != null) device.close();
        if (surface != null) surface.close();
      }
      if (portable != null) {
        portable.close();
        portable = null;
      }
      if (output != null) {
        output.close();
        output = null;
      }
    }
    appliedRevision = revision;
    if ((revision & 1) != 0 && WorldPresenter.enabled()) {
      WorldPresenter.Owned resources = WorldPresenter.releaseSurface();
      if (resources != null) {
        window = resources.window();
        presenter = resources.presenter();
        visibleSurface = window;
        if (presenter != null) device = presenter.deviceName();
      }
    }
  }

  public static boolean isMainMenu() {
    return mainMenu;
  }

  public static String status() {
    return status;
  }

  public static String device() {
    return device;
  }

  public static long frames() {
    return frames;
  }

  public static boolean ownsRenderer() {
    return enabled;
  }

  public static boolean render() {
    if (owner == null) owner = Thread.currentThread();
    if (owner != Thread.currentThread()) return false;
    drain();
    final long epoch = appliedRevision;

    rendered = false;

    if (!enabled || failed || !mainMenu) {

      if (WorldPresenter.enabled()) {

        if (window != null && presenter != null) {
          PresentBridge.worldGl();
          try {
            window.forceHide();
          } catch (Throwable ignored) {
          }
          WorldPresenter.adopt(window, presenter);
          window = null;
          presenter = null;
          visibleSurface = null;
          rendered = false;
        } else if (portable != null || output != null) {
          if (portable != null) portable.close();
          if (output != null) output.close();
          portable = null;
          output = null;
        }

        status = "world present path; " + PresentBridge.status() + "; " + WorldPresenter.status();
        // Keep loading / warmup on native GL; never leave skipNativeSwap armed without a presenter.

        PresentBridge.worldGl();

        return false;
      }

      if (window != null || portable != null) {
        close();
        status = "native world output; menu surface released; " + PresentBridge.status();
        if (enabled) PresentBridge.worldGl();
      }

      return false;
    }

    var state = SpriteRenderer.instance.getRenderingState();

    if (state.numSprites == 0) return false;

    try {

      int w = Display.getFramebufferWidth(), h = Display.getFramebufferHeight();

      if (w < 1 || h < 1 || !Display.isVisible()) {
        if (window != null) window.hide();
        return false;
      }

      try (UiFrame frame =
          PzUiAdapter.capture(
              state, Core.getInstance().getScreenWidth(), Core.getInstance().getScreenHeight())) {

        if (portablePath) {

          if (portable == null) {
            portable = new OffscreenUi();
            output = new GlUiOutput();
            device = portable.device();
            log("Portable Vulkan UI device: " + device + "; GL window output retained");
          }

          portable.clearTransparent(false);

          var pixels = portable.render(frame, w, h);
          if (lifecycle.revision() != epoch) return false;
          output.show(pixels, w, h);

          state.onRendered();
          Core.getInstance().setLastRenderedFBO(state.fbo);
          SpriteRenderer.instance.notifyRenderStateQueue();

          frames = portable.frames;
          status = "Vulkan UI / GL window output; " + PresentBridge.status();
          lifecycle.publish(epoch, PresentBridge::menuPortableGl);

          if (frames == 1 || frames % 1800 == 0)
            log(
                "PORTABLE VULKAN UI frame="
                    + frames
                    + "; native UI batch skipped; Vulkan RGBA readback / GL blit; single GL"
                    + " present");

          return true;
        }

        if (presenter == null) {
          window =
              new WindowsSurface(GLFWNativeWin32.glfwGetWin32Window(Display.getWindow()), w, h);
          presenter = new VulkanPresenter(window);
          visibleSurface = window;
          device = presenter.deviceName();
          log("Vulkan UI device: " + device);
        }

        window.resize(w, h);

        if (!presenter.resize(w, h, Core.getInstance().getOptionVSync())
            || !presenter.renderUi(frame)) {
          window.hide();
          if (mainMenu) lifecycle.publish(epoch, PresentBridge::none);
          else PresentBridge.worldGl();
          return false;
        }

        if (lifecycle.revision() != epoch) return false;
        state.onRendered();
        Core.getInstance().setLastRenderedFBO(state.fbo);
        SpriteRenderer.instance.notifyRenderStateQueue();

        window.show();
        rendered = lifecycle.publish(epoch, PresentBridge::menuVulkanSurface);
        if (!rendered) window.forceHide();
        frames = presenter.frames();
        status =
            "Vulkan UI active / " + presenter.presentationMode() + "; " + PresentBridge.status();

        if (frames == 1 || frames % 1800 == 0)
          log(
              "DIRECT VULKAN UI frame="
                  + frames
                  + ", draws="
                  + frame.draws.size()
                  + ", textures="
                  + frame.textures.size()
                  + ", resolution="
                  + w
                  + "x"
                  + h
                  + ", present="
                  + presenter.presentationMode()
                  + "; native SpriteRenderer batch skipped; framebuffer readbacks=0; GL swap"
                  + " skipped");

        return true;
      }

    } catch (UnsupportedOperationException e) {
      status = "native fallback: " + e.getMessage();
      if (fallbacks.add(status)) log(status);
      if (window != null) window.hide();
      if (mainMenu) lifecycle.publish(epoch, PresentBridge::none);
      else PresentBridge.worldGl();
      return false;
    } catch (Throwable e) {
      failed = true;
      status = "disabled after error: " + e;
      log(status);
      e.printStackTrace();
      close();
      return false;
    } finally {
      drain();
    }
  }

  public static boolean present() {
    drain();

    if (!mainMenu) {

      if (WorldPresenter.enabled()) return WorldPresenter.present();

      if (window != null) {
        try {
          window.forceHide();
        } catch (Throwable ignored) {
        }
        window = null;
        presenter = null;
      }

      PresentBridge.worldGl();
      return false;
    }

    return rendered && PresentBridge.skipNativeSwap();
  }

  public static void close() {
    if (owner != null && Thread.currentThread() != owner) {
      closeRequested = true;
      hideAsync();
      return;
    }
    closeOwned();
  }

  private static void closeOwned() {
    visibleSurface = null;

    rendered = false;

    // Only the render owner drains queued destruction; release refs before cleanup.
    VulkanPresenter device = presenter;
    WindowsSurface surface = window;
    OffscreenUi port = portable;
    GlUiOutput out = output;
    presenter = null;
    window = null;
    portable = null;
    output = null;

    if (surface != null)
      try {
        surface.forceHide();
      } catch (Throwable ignored) {
      }

    boolean owns =
        device != null
            ? device.ownsCurrentThread()
            : surface == null || surface.ownsCurrentThread();
    if (WorldSafetyPolicy.handoffMayDestroy(owns)) {
      try {
        if (device != null) device.close();
        if (port != null) port.close();
        if (out != null) out.close();
      } catch (Throwable e) {
        log("Vulkan cleanup (abandoned): " + e);
      }
      try {
        if (surface != null) surface.close();
      } catch (Throwable e) {
        log("Window cleanup (abandoned): " + e);
      }
    } else {
      log("Menu Vulkan cleanup abandoned off render thread (child force-hidden)");
    }

    if (!mainMenu) PresentBridge.worldGl();
    else PresentBridge.none();
  }

  public static void log(String text) {
    System.out.println("[PZVulkanFramework] " + text);
  }
}
