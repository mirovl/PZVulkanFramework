// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.ui.UIManager", methodName = "render")
public final class PatchHud {
  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.TileBridge.hud();
    pzvk.vulkan.DirectModels.hud();
    pzvk.vulkan.WorldPresenter.hud();
    // Default is WORLD_GL; flags may select Phase 1 surface or the Phase 2/3 Vulkan target at swap
    // time.
    pzvk.vulkan.PresentBridge.worldGl();
  }
}
