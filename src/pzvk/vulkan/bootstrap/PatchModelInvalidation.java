// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.model.VertexBufferObject",
    methodName = "/(clear|LoadSoftwareVBO)/")
public final class PatchModelInvalidation {
  @Patch.OnEnter
  public static void enter(@Patch.This zombie.core.skinnedmodel.model.VertexBufferObject model) {
    pzvk.vulkan.DirectModels.invalidate(model);
  }
}
