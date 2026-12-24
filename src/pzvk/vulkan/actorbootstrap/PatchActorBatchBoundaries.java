// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.ActorBatchSession;

/**
 * Java wrapper entry points only. JNI-native entry points cannot accept bytecode advice. Name-only
 * matching is intentional: these Java wrappers have overloads/parameters. The guarded vanilla
 * character scope has no direct native calls between accepted layers.
 */
public final class PatchActorBatchBoundaries {
  @Patch(
      className = "org.lwjgl.opengl.GL12C",
      methodName = "glDrawRangeElements",
      strictMatch = false)
  public static final class Range12C {
    @Patch.OnEnter
    public static void enter() {
      if (!pzvk.vulkan.OwnedWaterScene.active()) ActorBatchSession.nativeBoundary();
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30", methodName = "glBindFramebuffer", strictMatch = false)
  public static final class B0 {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("framebuffer");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30", methodName = "glBlitFramebuffer", strictMatch = false)
  public static final class B2 {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("blit");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glClear", strictMatch = false)
  public static final class B4 {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("clear");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glReadPixels", strictMatch = false)
  public static final class B5 {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("read");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glDrawArrays", strictMatch = false)
  public static final class B6 {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.nativeBoundary();
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glDrawElements", strictMatch = false)
  public static final class B7 {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.nativeBoundary();
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glReadPixels", strictMatch = false)
  public static final class B9 {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("read");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glDrawElements", strictMatch = false)
  public static final class B11 {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.nativeBoundary();
    }
  }
}
