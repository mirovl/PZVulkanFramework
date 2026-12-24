// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.gameStates.MainScreenState", methodName = "exit")
public final class PatchMenuExit {
  @Patch.OnEnter
  public static void enter() {
    pzvk.vulkan.MenuBridge.mainMenu(false);
  }
}
