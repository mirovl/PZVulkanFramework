// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.WGLEXTSwapControl;
import org.lwjgl.system.Platform;
import org.lwjglx.opengl.Display;
import org.lwjglx.opengl.DisplayMode;
import zombie.core.Core;
import zombie.core.PerformanceSettings;

/** Transition glue for the existing window; never sets a monitor resolution or a frame-rate cap. */
public final class DisplayBridge {
  private static long checked, reported, frames;
  private static int lastSync = -1;
  private static long context;
  private static volatile String status = "not sampled";

  public static String status() {
    return status;
  }

  public static void beforeSwap() {
    if (!MenuBridge.ownsRenderer()) return;
    boolean sync = Core.getInstance().getOptionVSync();
    int wanted = sync ? 1 : 0;
    long now = System.nanoTime(), current = GLFW.glfwGetCurrentContext();
    if (current == 0) return;
    if (context != current || lastSync != wanted || now - checked > 1_000_000_000L) {
      boolean mismatch = context != current || lastSync != wanted;
      if (Platform.get() == Platform.WINDOWS && GL.getCapabilitiesWGL().WGL_EXT_swap_control)
        mismatch |= WGLEXTSwapControl.wglGetSwapIntervalEXT() != wanted;
      if (mismatch) Display.setVSyncEnabled(sync);
      context = current;
      lastSync = wanted;
      checked = now;
    }
  }

  public static void afterSwap() {
    if (!MenuBridge.ownsRenderer()) return;
    long now = System.nanoTime();
    if (reported == 0) reported = now;
    frames++;
    if (now - reported < 10_000_000_000L) return;
    int interval = -1;
    if (Platform.get() == Platform.WINDOWS
        && GLFW.glfwGetCurrentContext() != 0
        && GL.getCapabilitiesWGL().WGL_EXT_swap_control)
      interval = WGLEXTSwapControl.wglGetSwapIntervalEXT();
    status =
        String.format(
            java.util.Locale.ROOT,
            "presented=%.1f fps; requested=%s; vsync=%s; GL interval=%d; window=%dx%d"
                + " framebuffer=%dx%d; %s; %s",
            frames * 1e9 / (now - reported),
            PerformanceSettings.instance.isFramerateUncapped()
                ? "uncapped"
                : Integer.toString(PerformanceSettings.getLockFPS()),
            Core.getInstance().getOptionVSync(),
            interval,
            Display.getWidth(),
            Display.getHeight(),
            Display.getFramebufferWidth(),
            Display.getFramebufferHeight(),
            PresentBridge.status(),
            MenuBridge.status());
    MenuBridge.log("DISPLAY " + status);
    reported = now;
    frames = 0;
  }

  public static void prepareWindowedMode(DisplayMode mode, boolean fullscreen) {
    if (!MenuBridge.ownsRenderer() || mode == null || !Display.isCreated()) return;
    restoreWindowedSize(
        Display.getWindow(),
        mode.getWidth(),
        mode.getHeight(),
        fullscreen,
        Display.isBorderlessWindow());
  }

  static void restoreWindowedSize(
      long window, int width, int height, boolean fullscreen, boolean borderless) {
    if (window == 0
        || fullscreen
        || borderless
        || width < 1
        || height < 1
        || GLFW.glfwGetWindowMonitor(window) != 0) return;
    // Applying a smaller resolution to a maximized window must update its restored rectangle too.
    if (GLFW.glfwGetWindowAttrib(window, GLFW.GLFW_MAXIMIZED) == GLFW.GLFW_TRUE) {
      GLFW.glfwRestoreWindow(window);
      GLFW.glfwSetWindowSize(window, width, height);
    }
  }

  private DisplayBridge() {}
}
