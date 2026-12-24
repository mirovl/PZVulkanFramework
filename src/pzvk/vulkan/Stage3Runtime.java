// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.file.*;
import se.krka.kahlua.vm.*;

/** Released appearance settings and optional qualified world registration. */
public final class Stage3Runtime {
  private static volatile boolean active;

  public static boolean appearanceAllowed() {
    return active;
  }

  public static boolean selected(boolean windows, Path file, String override)
      throws java.io.IOException {
    if (!windows) return false;
    if (override != null) return Boolean.parseBoolean(override);
    boolean enabled = true;
    if (Files.isRegularFile(file))
      try (var lines = Files.lines(file)) {
        for (String line : (Iterable<String>) lines::iterator) {
          String prefix = "tickbox|PZVKShaders|actorMaterials|";
          if (line.startsWith(prefix)) enabled = line.substring(prefix.length()).equals("true");
        }
      }
    return enabled;
  }

  public static void load() {
    active = false;
    if (!MenuBridge.ownsRenderer()) return;
    try {
      var file = Path.of(zombie.ZomboidFileSystem.instance.getCacheDir(), "Lua", "ModOptions.ini");
      boolean windows = System.getProperty("os.name", "").startsWith("Windows");
      active =
          selected(windows, file, System.getProperty("pz.vulkan.actorMaterials"))
              || windows
                  && FullFrameMode.selected(file, System.getProperty("pz.vulkan.fullFrameAlpha"));
    } catch (Exception e) {
      MenuBridge.log("Actor appearance settings unavailable; disabled: " + e);
    }
    MenuBridge.log("0.23.11 actor appearance=" + active + "; restart to change");
    WorldRuntime.load();
  }

  public static String status() {
    return "Vulkan actor appearance: "
        + (active ? "ON" : "OFF")
        + " | "
        + LiveActorMaterials.diagnostics
        + " | "
        + WorldRuntime.status();
  }

  public static void installLua() {
    Object api = zombie.Lua.LuaManager.env.rawget("PZVKNative");
    if (api instanceof KahluaTable t)
      t.rawset("actorMaterialsStatus", (JavaFunction) (frame, count) -> frame.push(status()));
  }

  public static void close() {
    FramePacing.close();
    try {
      if (LiveActorMaterials.host != null) {
        MenuBridge.log("Actor appearance closing: " + LiveActorMaterials.stats());
        LiveActorMaterials.close();
      }
    } catch (Throwable e) {
      MenuBridge.log("Actor appearance close failed: " + e);
    } finally {
      WorldRuntime.close();
    }
  }

  private Stage3Runtime() {}
}
