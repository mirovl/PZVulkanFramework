// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.*;
import zombie.core.skinnedmodel.model.*;

/** Registered only with guarded world development hooks. */
public final class PatchWorldConsumers {
  @Patch(className = "zombie.core.opengl.VBORenderer", methodName = "renderRun", strictMatch = true)
  public static final class Vbo {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.This zombie.core.opengl.VBORenderer renderer, @Patch.Argument(0) Object run) {
      return OwnedVboScene.draw(renderer, run);
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.model.Model",
      methodName = "DrawVehicle",
      strictMatch = false)
  public static final class Vehicle {
    @Patch.OnEnter
    public static void enter(
        @Patch.Argument(0) ModelSlotRenderData slot,
        @Patch.Argument(1) ModelInstanceRenderData data) {
      OwnedVehicleScene.begin(data);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit() {
      OwnedVehicleScene.end();
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.model.ModelMesh",
      methodName = "Draw",
      strictMatch = true)
  public static final class Mesh {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.This ModelMesh mesh,
        @Patch.Argument(0) zombie.core.skinnedmodel.shader.Shader shader) {
      return OwnedVehicleScene.draw(mesh, shader);
    }
  }

  @Patch(
      className = "zombie.core.textures.TextureID",
      methodName = "generateHwId",
      strictMatch = true)
  public static final class CpuImage {
    @Patch.OnEnter
    public static void enter(
        @Patch.This zombie.core.textures.TextureID id, @Patch.Argument(0) boolean pixels) {
      WorldSources.capture(id, pixels);
    }
  }

  @Patch(className = "zombie.core.textures.TextureID", methodName = "setData", strictMatch = false)
  public static final class Changed {
    @Patch.OnEnter
    public static void enter(
        @Patch.This zombie.core.textures.TextureID id,
        @Patch.Argument(0) java.nio.ByteBuffer bytes) {
      WorldSources.updated(id, bytes);
    }
  }

  @Patch(
      className = "zombie.core.textures.TextureID",
      methodName = "setImageData",
      strictMatch = false)
  public static final class Reload {
    @Patch.OnEnter
    public static void enter(@Patch.This zombie.core.textures.TextureID id) {
      WorldSources.changed(id);
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glBindFramebuffer",
      strictMatch = false)
  public static final class ArbFramebuffer {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("ARB framebuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.EXTFramebufferObject",
      methodName = "glBindFramebufferEXT",
      strictMatch = false)
  public static final class ExtFramebuffer {
    @Patch.OnEnter
    public static void enter() {
      ActorBatchSession.boundary("EXT framebuffer");
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.ModelManager",
      methodName = "RenderSkyBox",
      strictMatch = false)
  public static final class Sky {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(4) int fbo) {
      pzvk.vulkan.WorldSky.begin(fbo);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit() {
      pzvk.vulkan.WorldSky.end();
    }
  }

  @Patch(className = "zombie.core.textures.TextureID", methodName = "destroy", strictMatch = false)
  public static final class Destroy {
    @Patch.OnEnter
    public static void enter(@Patch.This zombie.core.textures.TextureID id) {
      WorldSources.changed(id);
    }
  }

  @Patch(className = "zombie.core.opengl.ShaderProgram", methodName = "compile", strictMatch = true)
  public static final class ShaderReload {
    @Patch.OnEnter
    public static void enter(@Patch.This zombie.core.opengl.ShaderProgram shader) {
      WorldPrograms.reloading(shader);
    }
  }

  @Patch(className = "pzvk.vulkan.ChunkAssets", methodName = "close", strictMatch = true)
  public static final class AtlasClose {
    @Patch.OnEnter
    public static void enter() {
      pzvk.vulkan.OwnedWorldSession.boundary("atlas close");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL20", methodName = "glDeleteProgram", strictMatch = true)
  public static final class Program {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int id) {
      WorldPrograms.deleted(id);
    }
  }
}
