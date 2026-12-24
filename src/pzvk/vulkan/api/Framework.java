// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.api;

/** Initial diagnostic API. Geometry/material submission is intentionally not stable yet. */
public final class Framework {
  public static final int API_VERSION = 1;

  public record Status(String state, String device, long presentedFrames) {}

  public static Status status() {
    return new Status(
        pzvk.vulkan.MenuBridge.status(),
        pzvk.vulkan.MenuBridge.device(),
        pzvk.vulkan.MenuBridge.frames());
  }

  public static pzvk.vulkan.TileBridge.Status tiles() {
    return pzvk.vulkan.TileBridge.status();
  }

  public static pzvk.vulkan.ModelProbe.Status models() {
    return pzvk.vulkan.ModelProbe.status();
  }

  public static String directModels() {
    return pzvk.vulkan.DirectModels.status();
  }

  public static pzvk.vulkan.DirectTiles.Status directTiles() {
    return pzvk.vulkan.DirectTiles.status();
  }

  public static pzvk.vulkan.VulkanAssets.Status assets() {
    return pzvk.vulkan.VulkanAssets.status();
  }

  public static String display() {
    return pzvk.vulkan.DisplayBridge.status();
  }

  private Framework() {}
}
