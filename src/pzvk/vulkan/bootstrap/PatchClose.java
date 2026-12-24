// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "org.lwjglx.opengl.Display", methodName = "destroy")
public final class PatchClose {
  @Patch.OnEnter
  public static void enter() {
    pzvk.vulkan.Stage3Runtime.close();
    close("world effects", pzvk.vulkan.WorldEffects::close);
    close("composition", pzvk.vulkan.WorldComposition::close);
    close("Lua effects", pzvk.vulkan.Effects::close);
    close("models", pzvk.vulkan.DirectModels::close);
    close("tiles", pzvk.vulkan.DirectTiles::close);
    close("model probe", pzvk.vulkan.ModelProbe::close);
    close("tile bridge", pzvk.vulkan.TileBridge::close);
    close("world UI", pzvk.vulkan.WorldUi::close);
    close("world presenter", pzvk.vulkan.WorldPresenter::close);
    close("menu", pzvk.vulkan.MenuBridge::close);
  }

  public static void close(String family, Runnable action) {
    try {
      action.run();
    } catch (Throwable e) {
      pzvk.vulkan.MenuBridge.log("Soft cleanup fallback (" + family + "): " + e);
    }
  }
}
