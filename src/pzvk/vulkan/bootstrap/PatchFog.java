// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.iso.weather.fog.ImprovedFogDrawer",
    methodName = "render",
    strictMatch = true)
public final class PatchFog {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter(@Patch.This zombie.iso.weather.fog.ImprovedFogDrawer drawer) {
    pzvk.vulkan.WorldPresenter.beginNativeBridge("fog");
    return pzvk.vulkan.FogEffects.draw(drawer);
  }

  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.WorldPresenter.endNativeBridge("fog");
  }
}
