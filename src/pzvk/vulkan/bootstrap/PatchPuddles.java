// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.ModelManager",
    methodName = "RenderPuddles",
    strictMatch = true)
public final class PatchPuddles {
  @Patch.OnEnter
  public static void enter() {
    pzvk.vulkan.WorldPresenter.beginNativeBridge("puddles");
    pzvk.vulkan.WorldEffects.puddles();
  }

  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.WorldPresenter.endNativeBridge("puddles");
  }
}
