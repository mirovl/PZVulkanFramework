// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.itembootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.model.WorldItemAtlas",
    methodName = "Reset",
    strictMatch = true)
public final class PatchIndependentItemsReset {
  @Patch.OnEnter
  public static void enter() {
    if (Boolean.getBoolean("pz.vulkan.independentItems"))
      zombie.core.opengl.RenderThread.invokeOnRenderContext(pzvk.vulkan.IndependentItems::close);
  }
}
