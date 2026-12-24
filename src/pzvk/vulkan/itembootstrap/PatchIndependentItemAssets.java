// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.itembootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(
    className = "zombie.core.skinnedmodel.model.jassimp.ProcessedAiScene",
    methodName = "applyToMesh",
    strictMatch = true)
public final class PatchIndependentItemAssets {
  @Patch.OnEnter
  public static void enter(
      @Patch.This Object scene,
      @Patch.Argument(0) zombie.core.skinnedmodel.model.ModelMesh mesh,
      @Patch.Argument(1) zombie.core.skinnedmodel.model.jassimp.JAssImpImporter.LoadMode mode,
      @Patch.Argument(2) boolean reverse,
      @Patch.Argument(3) zombie.core.skinnedmodel.model.SkinningData skin) {
    if (Boolean.getBoolean("pz.vulkan.independentItems"))
      try {
        pzvk.vulkan.ItemCpuAssets.capture(scene, mesh);
      } catch (IllegalArgumentException e) {
        System.err.println("[IndependentItems] CPU capture rejected: " + e.getMessage());
      }
    if (Boolean.getBoolean("pz.vulkan.independentActors"))
      try {
        pzvk.vulkan.ActorCpuAssets.capture(scene, mesh, reverse);
      } catch (IllegalArgumentException e) {
        System.err.println("[IndependentActors] CPU capture rejected: " + e.getMessage());
      }
  }
}
