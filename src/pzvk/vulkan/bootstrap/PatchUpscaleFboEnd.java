// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import zombie.core.textures.TextureFBO;

@Patch(className = "zombie.core.textures.TextureFBO", methodName = "endDrawing", strictMatch = true)
public final class PatchUpscaleFboEnd {
  @Patch.OnEnter
  public static void enter() {
    pzvk.vulkan.Upscaling.beforeBind();
  }

  @Patch.OnExit
  public static void exit(@Patch.This TextureFBO fbo) {
    pzvk.vulkan.Upscaling.afterBind(fbo, false);
  }
}
