// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.LiveActorMaterials;
import zombie.core.textures.*;

public final class PatchActorAppearance {
  @Patch(
      className = "zombie.core.skinnedmodel.model.ModelInstanceTextureCreator",
      methodName = "render",
      strictMatch = true)
  public static final class Scope {
    @Patch.OnEnter
    public static void enter() {
      LiveActorMaterials.begin();
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit() {
      LiveActorMaterials.end();
    }
  }

  @Patch(
      className = "zombie.core.textures.TextureCombiner",
      methodName = "combine",
      strictMatch = true)
  public static final class Combine {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.Argument(0) java.util.ArrayList<TextureCombinerCommand> commands,
        @Patch.Local("replacement") Texture replacement) {
      replacement = LiveActorMaterials.replace(commands);
      return replacement != null;
    }

    @Patch.OnExit
    public static void exit(
        @Patch.Argument(0) java.util.ArrayList<TextureCombinerCommand> commands,
        @Patch.Local("replacement") Texture replacement,
        @Patch.Return(readOnly = false) Texture result) {
      if (replacement != null) result = replacement;
      else LiveActorMaterials.nativeResult(commands, result);
    }
  }

  @Patch(
      className = "zombie.core.textures.TextureCombiner",
      methodName = "releaseTexture",
      strictMatch = true)
  public static final class Release {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) Texture t) {
      LiveActorMaterials.release(t);
    }
  }

  @Patch(className = "zombie.core.textures.Texture", methodName = "destroy", strictMatch = true)
  public static final class Destroy {
    @Patch.OnEnter
    public static void enter(@Patch.This Texture t) {
      LiveActorMaterials.release(t);
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.ModelManager",
      methodName = "Reset",
      strictMatch = true)
  public static final class Reset {
    @Patch.OnEnter
    public static void enter() {
      if (LiveActorMaterials.enabled())
        zombie.core.opengl.RenderThread.invokeOnRenderContext(LiveActorMaterials::close);
    }
  }
}
