// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import java.nio.ByteBuffer;
import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.WorldSpriteDepth;
import zombie.core.textures.TextureID;

/** Captures the original native one-channel upload before MemoryUtil.memFree. */
public final class PatchWorldSpriteDepth {
  // Byte Buddy ignores the synthetic lambda body by default. Scope the ordinary
  // scheduling method, and carry its producer through the render-context task.
  @Patch(
      className = "zombie.tileDepth.TileDepthTexture",
      methodName = "updateGPUTexture",
      strictMatch = true)
  public static final class Producer {
    @Patch.OnEnter
    public static void enter(@Patch.This Object producer) {
      WorldSpriteDepth.beginProducer(producer);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.This Object producer) {
      WorldSpriteDepth.end(producer);
    }
  }

  @Patch(
      className = "zombie.core.opengl.RenderThread",
      methodName = "queueInvokeOnRenderContext",
      strictMatch = true)
  public static final class RenderTask {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(value = 0, readOnly = false) Runnable task) {
      task = WorldSpriteDepth.renderTask(task);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glTexImage2D", strictMatch = true)
  public static final class Upload {
    @Patch.OnEnter
    public static void enter(
        @Patch.Argument(0) int target,
        @Patch.Argument(1) int level,
        @Patch.Argument(2) int internal,
        @Patch.Argument(3) int width,
        @Patch.Argument(4) int height,
        @Patch.Argument(5) int border,
        @Patch.Argument(6) int format,
        @Patch.Argument(7) int type,
        @Patch.Argument(8) ByteBuffer pixels,
        @Patch.Local("ownedSpriteDepth") WorldSpriteDepth.Pixels captured) {
      captured =
          WorldSpriteDepth.upload(
              target, level, internal, width, height, border, format, type, pixels);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(
        @Patch.Local("ownedSpriteDepth") WorldSpriteDepth.Pixels captured,
        @Patch.Thrown Throwable error) {
      WorldSpriteDepth.uploaded(captured, error);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glTexImage2D", strictMatch = false)
  public static final class ForeignImage {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int target, @Patch.Argument(1) int level) {
      if (level == 0) WorldSpriteDepth.partial(target);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glTexSubImage2D", strictMatch = false)
  public static final class Partial {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int target) {
      WorldSpriteDepth.partial(target);
    }
  }

  // These invalidation-only guards cover every buffer and pointer overload. GL11
  // delegates to GL11C before the outer exact producer hook commits one snapshot.
  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glTexImage2D", strictMatch = false)
  public static final class ForeignUpload {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int target, @Patch.Argument(1) int level) {
      if (level == 0) WorldSpriteDepth.partial(target);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glTexSubImage2D", strictMatch = false)
  public static final class ForeignPartial {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int target) {
      WorldSpriteDepth.partial(target);
    }
  }

  @Patch(className = "zombie.core.textures.TextureID", methodName = "setData", strictMatch = true)
  public static final class Changed {
    @Patch.OnEnter
    public static void enter(@Patch.This TextureID id, @Patch.Argument(0) ByteBuffer bytes) {
      if (bytes != null) WorldSpriteDepth.changed(id);
    }
  }

  @Patch(
      className = "zombie.core.textures.TextureID",
      methodName = "setImageData",
      strictMatch = false)
  public static final class Reload {
    @Patch.OnEnter
    public static void enter(@Patch.This TextureID id) {
      WorldSpriteDepth.changed(id);
    }
  }

  @Patch(className = "zombie.core.textures.TextureID", methodName = "destroy", strictMatch = true)
  public static final class Destroy {
    @Patch.OnEnter
    public static void enter(@Patch.This TextureID id) {
      WorldSpriteDepth.changed(id);
    }
  }
}
