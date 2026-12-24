// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

/** Initial bootstrap remains discoverable even if an internal package fails. */
@Patch(className = "zombie.ui.UIManager", methodName = "render", strictMatch = true)
public final class PatchFullFrameHealth {
  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.WorldRuntime.healthHud();
  }
}
