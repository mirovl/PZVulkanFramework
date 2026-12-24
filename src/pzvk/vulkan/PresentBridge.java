// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/**
 * Single present owner per frame. Menu Win32 surface, world Vulkan surface, and world GL swap never
 * both present. Portable menu and default world share the native GL swap; the child Vulkan surface
 * must present exclusively.
 */
public final class PresentBridge {
  public enum Mode {
    NONE,
    MENU_VULKAN_SURFACE,
    MENU_PORTABLE_GL,
    WORLD_GL,
    WORLD_VULKAN_SURFACE,
    WORLD_VULKAN_TARGET
  }

  private static volatile Mode mode = Mode.NONE;

  private PresentBridge() {}

  public static Mode mode() {
    return mode;
  }

  public static void menuVulkanSurface() {
    mode = Mode.MENU_VULKAN_SURFACE;
  }

  public static void menuPortableGl() {
    mode = Mode.MENU_PORTABLE_GL;
  }

  public static void worldGl() {
    mode = Mode.WORLD_GL;
  }

  public static void worldVulkanSurface() {
    mode = Mode.WORLD_VULKAN_SURFACE;
  }

  public static void worldVulkanTarget() {
    mode = Mode.WORLD_VULKAN_TARGET;
  }

  public static void none() {
    mode = Mode.NONE;
  }

  /** True when a Win32 Vulkan swapchain already presented this frame (menu or world). */
  public static boolean skipNativeSwap() {
    return mode == Mode.MENU_VULKAN_SURFACE
        || mode == Mode.WORLD_VULKAN_SURFACE
        || mode == Mode.WORLD_VULKAN_TARGET;
  }

  public static String status() {
    return "present=" + mode;
  }
}
