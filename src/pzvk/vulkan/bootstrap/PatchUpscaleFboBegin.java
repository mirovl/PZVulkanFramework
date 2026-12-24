// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import zombie.core.textures.TextureFBO;

@Patch(
    className = "zombie.core.textures.TextureFBO",
    methodName = "startDrawing",
    strictMatch = true)
public final class PatchUpscaleFboBegin {
  @Patch.OnEnter
  public static void enter(@Patch.Argument(0) boolean clear, @Patch.Argument(1) boolean alpha) {
    pzvk.vulkan.Upscaling.beforeBind();
  }

  @Patch.OnExit
  public static void exit(
      @Patch.This TextureFBO fbo,
      @Patch.Argument(0) boolean clear,
      @Patch.Argument(1) boolean alpha) {
    pzvk.vulkan.Upscaling.afterBind(fbo, true);
  }
}
