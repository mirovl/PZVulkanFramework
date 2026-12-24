// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "org.lwjglx.opengl.Display", methodName = "swapBuffers")
public final class PatchSwap {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter() {
    pzvk.vulkan.WorldPresenter.beforeSwap();
    pzvk.vulkan.DisplayBridge.beforeSwap();
    return pzvk.vulkan.MenuBridge.present();
  }

  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.DisplayBridge.afterSwap();
    pzvk.vulkan.WorldPresenter.afterSwap();
  }
}
