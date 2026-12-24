// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import zombie.core.textures.TextureID;

@Patch(className = "zombie.core.textures.TextureID", methodName = "setData")
public final class PatchTextureUpdate {
  @Patch.OnExit
  public static void exit(@Patch.This TextureID texture) {
    pzvk.vulkan.PzUiAdapter.textureChanged(texture);
  }
}
