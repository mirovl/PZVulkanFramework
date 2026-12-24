// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import java.nio.ByteBuffer;
import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.DirectAssetSources;
import zombie.core.textures.TextureID;

/**
 * Exact native packed/nonpacked PNG upload scope. Original producer/GL calls are never skipped or
 * replaced. Independent admission gates live in DirectAssetSources; anonymous/generated outputs
 * remain excluded.
 */
public final class PatchDirectAssetSources {
  @Patch(
      className = "zombie.core.textures.TextureID",
      methodName = "generateHwId",
      strictMatch = true)
  public static final class Producer {
    @Patch.OnEnter
    public static void enter(@Patch.This TextureID id, @Patch.Argument(0) boolean pixels) {
      DirectAssetSources.begin(id, pixels);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.This TextureID id, @Patch.Thrown Throwable error) {
      DirectAssetSources.end(id, error);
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
        @Patch.Local("directAssetUpload") DirectAssetSources.Upload captured) {
      captured =
          DirectAssetSources.upload(
              target, level, internal, width, height, border, format, type, pixels);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(
        @Patch.Local("directAssetUpload") DirectAssetSources.Upload captured,
        @Patch.Thrown Throwable error) {
      DirectAssetSources.uploaded(captured, error);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glTexImage2D", strictMatch = false)
  public static final class ForeignImage {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int target) {
      DirectAssetSources.imageWrite(target, false);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glTexImage2D", strictMatch = false)
  public static final class CoreImage {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int target) {
      DirectAssetSources.imageWrite(target, true);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glTexSubImage2D", strictMatch = false)
  public static final class ForeignSubImage {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int target) {
      DirectAssetSources.subImageWrite(target);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glTexSubImage2D", strictMatch = false)
  public static final class CoreSubImage {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int target) {
      DirectAssetSources.subImageWrite(target);
    }
  }

  @Patch(className = "zombie.core.textures.TextureID", methodName = "setData", strictMatch = true)
  public static final class Changed {
    @Patch.OnEnter
    public static void enter(@Patch.This TextureID id, @Patch.Argument(0) ByteBuffer pixels) {
      if (pixels != null) DirectAssetSources.changed(id);
    }
  }

  @Patch(
      className = "zombie.core.textures.TextureID",
      methodName = "setImageData",
      strictMatch = false)
  public static final class Reload {
    @Patch.OnEnter
    public static void enter(@Patch.This TextureID id) {
      DirectAssetSources.changed(id);
    }
  }

  @Patch(className = "zombie.core.textures.TextureID", methodName = "destroy", strictMatch = true)
  public static final class Destroy {
    @Patch.OnEnter
    public static void enter(@Patch.This TextureID id) {
      DirectAssetSources.changed(id);
    }
  }
}
