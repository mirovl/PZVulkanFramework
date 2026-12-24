// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import java.util.List;
import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.ActorBatchSession;
import pzvk.vulkan.OwnedWorldSession;

/** Flush pending actor batches before native draws and display transitions. */
public final class PatchOwnedWorld {
  @Patch(className = "pzvk.vulkan.ChunkScene$Slot", methodName = "render", strictMatch = true)
  public static final class Chunk {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.This Object slot,
        @Patch.Argument(0) List draws,
        @Patch.Argument(1) int x,
        @Patch.Argument(2) int y,
        @Patch.Argument(3) Object region) {
      return pzvk.vulkan.WorldHooks.chunks(slot, draws, x, y, region);
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL12",
      methodName = "glDrawRangeElements",
      strictMatch = false)
  public static final class Range {
    @Patch.OnEnter
    public static void enter() {
      if (!pzvk.vulkan.OwnedWaterScene.active()) ActorBatchSession.nativeBoundary();
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glBegin", strictMatch = false)
  public static final class Immediate {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.nativeBoundary();
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL31",
      methodName = "glDrawElementsInstanced",
      strictMatch = false)
  public static final class Instanced {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.nativeBoundary();
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glCallList", strictMatch = false)
  public static final class ListDraw {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.nativeBoundary();
    }
  }

  @Patch(className = "org.lwjglx.opengl.Display", methodName = "swapBuffers", strictMatch = true)
  public static final class Swap {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("swap");
    }
  }

  @Patch(className = "pzvk.vulkan.ChunkStore", methodName = "acquire", strictMatch = false)
  public static final class Update {
    @Patch.OnEnter
    public static void enter() {
      OwnedWorldSession.boundary("chunk update");
    }
  }

  @Patch(className = "pzvk.vulkan.ChunkStore", methodName = "invalidate", strictMatch = false)
  public static final class Invalidate {
    @Patch.OnEnter
    public static void enter() {
      OwnedWorldSession.boundary("chunk invalidate");
    }
  }
}
