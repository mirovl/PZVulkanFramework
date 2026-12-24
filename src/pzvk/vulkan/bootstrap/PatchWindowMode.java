// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "org.lwjglx.opengl.Display", methodName = "setDisplayModeAndFullscreenInternal")
public final class PatchWindowMode {
  @Patch.OnEnter
  public static void enter(
      @Patch.Argument(0) org.lwjglx.opengl.DisplayMode mode,
      @Patch.Argument(1) boolean fullscreen) {
    pzvk.vulkan.DisplayBridge.prepareWindowedMode(mode, fullscreen);
  }
}
