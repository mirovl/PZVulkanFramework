// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.OwnedWaterScene;
import zombie.core.textures.TextureDraw;
import zombie.iso.IsoWater;

/** Original water shell, immutable full CPU scope, then the exact actual draw. */
public final class PatchOwnedWater {
  @Patch(
      className = "zombie.core.skinnedmodel.ModelManager",
      methodName = "RenderWater",
      strictMatch = true)
  public static final class Model {
    @Patch.OnEnter
    public static void enter(
        @Patch.Argument(0) TextureDraw draw,
        @Patch.Argument(1) int program,
        @Patch.Argument(2) int player,
        @Patch.Argument(3) int first,
        @Patch.Argument(4) int count,
        @Patch.Argument(5) boolean shore) {
      OwnedWaterScene.beginModel(program, player, first, count, shore);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit() {
      OwnedWaterScene.endModel();
    }
  }

  @Patch(className = "zombie.iso.IsoWater", methodName = "waterGeometry", strictMatch = true)
  public static final class Geometry {
    @Patch.OnEnter
    public static void enter(
        @Patch.This IsoWater water,
        @Patch.Argument(0) int first,
        @Patch.Argument(1) int count,
        @Patch.Argument(2) boolean shore) {
      OwnedWaterScene.begin(water, first, count, shore);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.This IsoWater water) {
      OwnedWaterScene.end(water);
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL12",
      methodName = "glDrawRangeElements",
      strictMatch = true)
  public static final class Draw {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.Argument(0) int mode,
        @Patch.Argument(1) int start,
        @Patch.Argument(2) int end,
        @Patch.Argument(3) int count,
        @Patch.Argument(4) int type,
        @Patch.Argument(5) long offset) {
      return OwnedWaterScene.draw(mode, start, end, count, type, offset);
    }
  }
}
