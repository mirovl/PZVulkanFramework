// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "org.lwjglx.opengl.Display", methodName = "swapBuffers", strictMatch = true)
public final class PatchFramePacing {
  @Patch.OnEnter
  public static void enter() {
    pzvk.vulkan.FramePacing.tick(
        zombie.GameWindow.states.current instanceof zombie.gameStates.IngameState);
  }
}
