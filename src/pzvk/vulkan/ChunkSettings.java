// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.io.IOException;
import java.nio.file.*;
import org.lwjgl.system.Platform;

/** A startup-only choice: never exchange ownership while an older worker is live. */
final class ChunkSettings {
  static boolean selected(boolean windows, Path options, String override) throws IOException {
    return selected(windows, options, override, "ownedChunks");
  }

  static boolean selected(boolean windows, Path options, String override, String option)
      throws IOException {
    if (!windows) return false;
    if (override != null) return "true".equalsIgnoreCase(override);
    if (!Files.isRegularFile(options)) return false;
    boolean enabled = false;
    try (var lines = Files.lines(options)) {
      var it = lines.iterator();
      while (it.hasNext()) {
        String line = it.next();
        String prefix = "tickbox|PZVKShaders|" + option + "|";
        if (line.startsWith(prefix)) enabled = line.substring(prefix.length()).equals("true");
      }
    }
    return enabled;
  }

  static boolean load() {
    try {
      return selected(
          Platform.get() == Platform.WINDOWS,
          Path.of(zombie.ZomboidFileSystem.instance.getCacheDir(), "Lua", "ModOptions.ini"),
          System.getProperty("pz.vulkan.ownedChunks"));
    } catch (Exception e) {
      MenuBridge.log("Chunk producer preference unreadable; retaining previous renderer: " + e);
      return false;
    }
  }

  static boolean loadScene() {
    try {
      return selected(
          Platform.get() == Platform.WINDOWS,
          Path.of(zombie.ZomboidFileSystem.instance.getCacheDir(), "Lua", "ModOptions.ini"),
          System.getProperty("pz.vulkan.chunkScene"),
          "chunkScene");
    } catch (Exception e) {
      MenuBridge.log("Chunk scene preference unreadable; retaining native scene: " + e);
      return false;
    }
  }

  private ChunkSettings() {}
}
