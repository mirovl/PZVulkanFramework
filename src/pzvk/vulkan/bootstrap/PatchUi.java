// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.core.SpriteRenderer", methodName = "postRender")
public final class PatchUi {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter() {
    pzvk.vulkan.Effects.poll();
    pzvk.vulkan.DirectTiles.poll();
    pzvk.vulkan.ModelProbe.poll();
    pzvk.vulkan.TileBridge.poll();
    return pzvk.vulkan.MenuBridge.render();
  }
}
