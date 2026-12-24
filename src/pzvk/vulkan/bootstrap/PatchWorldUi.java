// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import zombie.core.sprite.SpriteRenderState;

@Patch(className = "zombie.core.SpriteRenderer", methodName = "buildStateUIDrawBuffer")
public final class PatchWorldUi {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter(@Patch.Argument(0) SpriteRenderState state) {
    return pzvk.vulkan.WorldUi.draw(state);
  }
}
