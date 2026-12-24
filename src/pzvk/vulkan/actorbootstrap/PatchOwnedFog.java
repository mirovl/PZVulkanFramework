// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.actorbootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.OwnedFogScene;

/**
 * Retain the original fog CPU/VBO shell; bypass only the old mirror adapter. The guarded
 * OwnedVboScene fog admission owns each actual draw independently.
 */
public final class PatchOwnedFog {
  @Patch(
      className = "zombie.iso.weather.fog.ImprovedFogDrawer",
      methodName = "render",
      strictMatch = true)
  public static final class Drawer {
    @Patch.OnEnter
    public static void enter(@Patch.This Object drawer) {
      OwnedFogScene.begin(drawer);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.This Object drawer) {
      OwnedFogScene.end(drawer);
    }
  }

  @Patch(className = "pzvk.vulkan.FogEffects", methodName = "draw", strictMatch = true)
  public static final class LegacyOverride {
    // Skip the boolean body with its default false return. Legacy PatchFog.enter
    // therefore does not skip the original ImprovedFogDrawer.render method.
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.Argument(0) Object drawer) {
      return OwnedFogScene.bypassLegacy(drawer);
    }
  }

  @Patch(
      className = "pzvk.vulkan.WorldPresenter",
      methodName = "beginNativeBridge",
      strictMatch = true)
  public static final class LegacyBegin {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.Argument(0) String family) {
      return OwnedFogScene.bypassBridge(family, true);
    }
  }

  @Patch(
      className = "pzvk.vulkan.WorldPresenter",
      methodName = "endNativeBridge",
      strictMatch = true)
  public static final class LegacyEnd {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(@Patch.Argument(0) String family) {
      return OwnedFogScene.bypassBridge(family, false);
    }
  }
}
