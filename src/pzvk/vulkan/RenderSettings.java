// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/** Read on the renderer thread; changed by the game's ModOptions callback. */
public final class RenderSettings {
  private static volatile boolean pixelModels =
      Boolean.parseBoolean(System.getProperty("pz.vulkan.pixelModels", "true"));

  public static boolean pixelModels() {
    return pixelModels;
  }

  public static void pixelModels(boolean enabled) {
    pixelModels = enabled;
  }

  private RenderSettings() {}
}
