// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.OwnedBodyAtlas;

/** Explicit corpse-job scope; UI AnimatedModels remain untouched. */
public final class PatchOwnedBodyAtlas {
  @Patch(
      className = "zombie.core.skinnedmodel.DeadBodyAtlas$RenderJob",
      methodName = "render",
      strictMatch = true)
  public static final class Job {
    @Patch.OnEnter
    public static void enter(@Patch.This Object job) {
      OwnedBodyAtlas.begin(job);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.Thrown Throwable error) {
      OwnedBodyAtlas.end(error);
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.advancedanimation.AnimatedModel",
      methodName = "Render",
      strictMatch = true)
  public static final class Producer {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.This zombie.core.skinnedmodel.advancedanimation.AnimatedModel model) {
      return OwnedBodyAtlas.render(model);
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.DeadBodyAtlas",
      methodName = "toBodyAtlas",
      strictMatch = true)
  public static final class Pack {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.This Object owner, @Patch.Argument(0) Object job) {
      return OwnedBodyAtlas.pack(owner, job);
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.DeadBodyAtlas$ClearAtlasTexture",
      methodName = "render",
      strictMatch = true)
  public static final class Clear {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.This Object drawer) {
      return OwnedBodyAtlas.clear(drawer);
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.DeadBodyAtlas$Atlas",
      methodName = "Reset",
      strictMatch = true)
  public static final class Reset {
    @Patch.OnEnter
    public static void enter(@Patch.This Object atlas) {
      OwnedBodyAtlas.reset(atlas);
    }
  }
}
