// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.core.SpriteRenderer$RingBuffer", methodName = "drawElements")
public final class PatchDirectTiles {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter(
      @Patch.Argument(0) int start,
      @Patch.Argument(1) int length,
      @Patch.Argument(2) int startIndex,
      @Patch.Argument(3) int endIndex) {
    return pzvk.vulkan.DirectTiles.skipNativeDraw()
        || pzvk.vulkan.WorldUi.commitComposite(start, length, startIndex, endIndex)
        || pzvk.vulkan.WorldComposition.draw(start, length, startIndex, endIndex);
  }

  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.WorldComposition.auditNative();
  }
}
