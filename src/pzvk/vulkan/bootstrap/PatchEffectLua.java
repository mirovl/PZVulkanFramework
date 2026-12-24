// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.Lua.LuaManager", methodName = "init")
public final class PatchEffectLua {
  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.EffectLua.install();
    pzvk.vulkan.Stage3Runtime.installLua();
  }
}
