// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

/** A native model is an ordering barrier for deferred Vulkan model parts. */
@Patch(
    className = "zombie.core.skinnedmodel.model.VertexBufferObject",
    methodName = "Draw",
    strictMatch = true)
public final class PatchModelProbe {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter(
      @Patch.This zombie.core.skinnedmodel.model.VertexBufferObject model,
      @Patch.Argument(0) zombie.core.skinnedmodel.shader.Shader shader) {
    if (pzvk.vulkan.DirectModels.draw(model, shader)) return true;
    pzvk.vulkan.DirectModels.flushPending();
    pzvk.vulkan.ModelProbe.capture(model, shader);
    return false;
  }

  @Patch.OnExit
  public static void exit(@Patch.Argument(0) zombie.core.skinnedmodel.shader.Shader shader) {
    pzvk.vulkan.DirectModels.auditNative();
  }
}
