// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.ModelManager",
    methodName = "RenderParticles",
    strictMatch = true)
public final class PatchParticles {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter() {
    pzvk.vulkan.WorldPresenter.beginNativeBridge("particles");
    return pzvk.vulkan.WorldEffects.particles();
  }

  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.WorldPresenter.endNativeBridge("particles");
  }
}
