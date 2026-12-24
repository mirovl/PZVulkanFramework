// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import zombie.core.Styles.Style;
import zombie.core.textures.TextureDraw;

@Patch(className = "zombie.core.SpriteRenderer", methodName = "buildDrawBuffer")
public final class PatchTiles {
  @Patch.OnEnter
  public static void enter(
      @Patch.AllArguments Object[] ignored,
      @Patch.Argument(value = 0, readOnly = false) TextureDraw[] sprites,
      @Patch.Argument(value = 1, readOnly = false) Style[] styles,
      @Patch.Argument(value = 2, readOnly = false) int count) {
    // Some ZombieBuddy versions strip array component types when matching @Argument signatures.
    // A read-only AllArguments marker selects name matching; typed arguments preserve
    // ByteBuddy's static write-back types instead of assigning Object to an array.
    var batch = pzvk.vulkan.TileBridge.instrument(sprites, styles, count);
    if (batch != null) {
      sprites = batch.sprites();
      styles = batch.styles();
      count = batch.count();
    }
  }
}
