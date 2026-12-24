// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.gameStates.MainScreenState", methodName = "enter")
public final class PatchMenuEnter {
  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.MenuBridge.mainMenu(true);
  }
}
