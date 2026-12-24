// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.ActorBatchSession;

public final class PatchActorBatchScope {
  @Patch(
      className = "zombie.core.skinnedmodel.model.ModelSlotRenderData",
      methodName = "performRenderCharacter",
      strictMatch = true)
  public static final class Scope {
    @Patch.OnEnter
    public static void enter(@Patch.This zombie.core.skinnedmodel.model.ModelSlotRenderData slot) {
      ActorBatchSession.begin(slot);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.Thrown Throwable error) {
      ActorBatchSession.end(error);
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.model.Model",
      methodName = "CharacterModelCameraEnd",
      strictMatch = true)
  public static final class CameraEnd {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("camera end");
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.model.ModelSlotRenderData",
      methodName = "renderDebug",
      strictMatch = true)
  public static final class Debug {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("debug draw");
    }
  }
}
