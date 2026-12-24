// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.fullframealpha;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.MixedChunkCapture;
import zombie.core.skinnedmodel.model.IsoObjectModelDrawer;
import zombie.core.skinnedmodel.model.ModelMesh;
import zombie.core.skinnedmodel.shader.Shader;

/** Observes stock commands only while an exact native chunk scope is armed. */
public final class PatchChunkModels {
  private PatchChunkModels() {}

  @Patch(
      className = "zombie.core.skinnedmodel.model.IsoObjectModelDrawer",
      methodName = "render",
      strictMatch = true)
  public static final class Drawer {
    @Patch.OnEnter
    public static void enter(
        @Patch.This IsoObjectModelDrawer drawer, @Patch.Local("mixedChunkModel") boolean active) {
      active = MixedChunkCapture.beginDrawer(drawer);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(
        @Patch.Local("mixedChunkModel") boolean active, @Patch.Thrown Throwable failure) {
      if (active) MixedChunkCapture.endDrawer(failure);
    }
  }

  @Patch(
      className = "zombie.core.skinnedmodel.model.ModelMesh",
      methodName = "Draw",
      strictMatch = true)
  public static final class Mesh {
    @Patch.OnEnter
    public static void enter(@Patch.This ModelMesh mesh, @Patch.Argument(0) Shader shader) {
      MixedChunkCapture.mesh(mesh, shader);
    }
  }
}
