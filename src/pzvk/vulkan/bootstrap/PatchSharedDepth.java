// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

/** Choose an interoperable packed depth/stencil format before native FBO allocation. */
@Patch(
    className = "zombie.core.textures.GLFramebufferObject30",
    methodName = "glRenderbufferStorage",
    strictMatch = true)
public final class PatchSharedDepth {
  @Patch.OnEnter
  public static void enter(@Patch.Argument(value = 1, readOnly = false) int format) {
    format = pzvk.vulkan.DirectModels.depthStorageFormat(format);
  }
}
