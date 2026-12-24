// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.OwnedSpriteScene;

public final class PatchWorldSprites {
  @Patch(
      className = "zombie.core.SpriteRenderer$RingBuffer",
      methodName = "render",
      strictMatch = true)
  public static final class Snapshot {
    @Patch.OnEnter
    public static void enter(@Patch.This Object ring) {
      OwnedSpriteScene.begin(ring);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.This Object ring) {
      OwnedSpriteScene.end(ring);
    }
  }

  @Patch(
      className = "zombie.core.SpriteRenderer$RingBuffer$StateRun",
      methodName = "render",
      strictMatch = true)
  public static final class Run {
    @Patch.OnEnter
    public static void enter(@Patch.This Object run) {
      OwnedSpriteScene.run(run);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.This Object run) {
      OwnedSpriteScene.endRun(run);
    }
  }

  @Patch(
      className = "zombie.core.SpriteRenderer$RingBuffer",
      methodName = "drawElements",
      strictMatch = true)
  public static final class Draw {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.This Object ring,
        @Patch.Argument(0) int start,
        @Patch.Argument(1) int length,
        @Patch.Argument(2) int first,
        @Patch.Argument(3) int end) {
      return OwnedSpriteScene.draw(ring, start, length, first, end);
    }
  }
}
