// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.core.textures.MultiTextureFBO2", methodName = "render")
public final class PatchEffects {
  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.Effects.enqueue();
  }
}
