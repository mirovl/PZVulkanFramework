// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.model.Model",
    methodName = "DrawChar",
    strictMatch = true)
public final class PatchOwnedActorScene {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter(
      @Patch.Argument(0) zombie.core.skinnedmodel.model.ModelSlotRenderData slot,
      @Patch.Argument(1) zombie.core.skinnedmodel.model.ModelInstanceRenderData data) {
    boolean handled = pzvk.vulkan.OwnedActorScene.draw(slot, data);
    if (!handled) pzvk.vulkan.ActorBatchSession.boundary("native draw rejected");
    return handled;
  }
}
