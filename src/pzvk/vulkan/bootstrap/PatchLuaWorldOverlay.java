// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.Lua.LuaEventManager", methodName = "triggerEvent")
public final class PatchLuaWorldOverlay {
  @Patch.OnEnter
  public static void enter(@Patch.Argument(0) String event) {
    if ("OnPostRender".equals(event)) pzvk.vulkan.WorldEffects.queueBegin("lua-world");
  }

  @Patch.OnExit
  public static void exit(@Patch.Argument(0) String event) {
    if ("OnPostRender".equals(event)) pzvk.vulkan.WorldEffects.queueEnd("lua-world");
  }
}
