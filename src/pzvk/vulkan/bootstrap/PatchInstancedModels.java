// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.model.VertexBufferObject",
    methodName = "DrawInstanced",
    strictMatch = true)
public final class PatchInstancedModels {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter(
      @Patch.This zombie.core.skinnedmodel.model.VertexBufferObject model,
      @Patch.Argument(0) zombie.core.skinnedmodel.shader.Shader shader,
      @Patch.Argument(1) int count) {
    return pzvk.vulkan.InstancedModels.draw(model, shader, count);
  }

  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.InstancedModels.auditNative();
  }
}
