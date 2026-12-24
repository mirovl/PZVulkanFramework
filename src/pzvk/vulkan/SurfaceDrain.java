// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/** Briefly stop new shared model work while the existing non-blocking preflight polls fences. */
public final class SurfaceDrain {
  public static String hudStatus(String status) {
    int split = status.indexOf(" / ");
    return "output=" + (split < 0 ? status : status.substring(0, split));
  }

  public static boolean active(String phase) {
    if (!Boolean.parseBoolean(System.getProperty("pz.vulkan.worldPresentSurface", "true")))
      return false;
    return phase.equals("DEVICE")
        || phase.equals("WINDOW")
        || phase.equals("PRESENTER")
        || phase.equals("SWAPCHAIN");
  }

  private SurfaceDrain() {}
}
