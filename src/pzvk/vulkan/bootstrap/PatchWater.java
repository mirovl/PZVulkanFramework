// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.ModelManager",
    methodName = "RenderWater",
    strictMatch = true)
public final class PatchWater {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter() {
    pzvk.vulkan.WorldPresenter.beginNativeBridge("water");
    return pzvk.vulkan.WorldEffects.water();
  }

  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.WorldPresenter.endNativeBridge("water");
  }
}
