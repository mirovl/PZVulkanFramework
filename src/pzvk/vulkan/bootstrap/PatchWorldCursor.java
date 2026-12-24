// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.input.Mouse", methodName = "renderCursorTexture", strictMatch = true)
public final class PatchWorldCursor {
  @Patch.OnEnter
  public static void enter() {
    pzvk.vulkan.WorldUi.beginCursorCapture();
  }

  @Patch.OnExit
  public static void exit() {
    pzvk.vulkan.WorldUi.endCursorCapture();
  }
}
