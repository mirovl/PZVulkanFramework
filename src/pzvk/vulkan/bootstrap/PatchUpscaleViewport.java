// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "org.lwjgl.opengl.GL11",
    methodName = "glViewport",
    strictMatch = true,
    IKnowWhatIAmDoing = true)
public final class PatchUpscaleViewport {
  @Patch.OnEnter
  public static void enter(
      @Patch.Argument(0) int x,
      @Patch.Argument(1) int y,
      @Patch.Argument(value = 2, readOnly = false) int w,
      @Patch.Argument(value = 3, readOnly = false) int h) {
    long size = pzvk.vulkan.Upscaling.viewport(x, y, w, h);
    w = (int) (size >>> 32);
    h = (int) size;
  }
}
