// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.itembootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.model.ModelLoader",
    methodName = "applyToMesh",
    strictMatch = true)
public final class PatchIndependentActorText {
  @Patch.OnEnter
  public static void enter(
      @Patch.Argument(0) zombie.core.skinnedmodel.model.ModelTxt source,
      @Patch.Argument(1) zombie.core.skinnedmodel.model.ModelMesh mesh,
      @Patch.Argument(2) zombie.core.skinnedmodel.model.SkinningData skeleton) {
    if (Boolean.getBoolean("pz.vulkan.independentActors"))
      try {
        pzvk.vulkan.ActorCpuAssets.captureText(source, mesh);
      } catch (IllegalArgumentException e) {
        System.err.println("[IndependentActors] Text CPU capture rejected: " + e.getMessage());
      }
  }
}
