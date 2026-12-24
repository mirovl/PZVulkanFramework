// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.itembootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.model.WorldItemAtlas$RenderJob",
    methodName = "render",
    strictMatch = true)
public final class PatchIndependentItems {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter(@Patch.This Object job) {
    return !Boolean.getBoolean("pz.vulkan.independentItemsVerify")
        && pzvk.vulkan.IndependentItems.render(job);
  }
}
