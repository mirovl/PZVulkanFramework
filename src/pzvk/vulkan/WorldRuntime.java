// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.io.IOException;
import java.nio.file.*;
import java.util.*;

/** Installs world hooks only after the renderer has claimed the current process. */
public final class WorldRuntime {
  private static boolean loaded;
  private static volatile boolean alphaIntent;
  private static volatile boolean active;
  private static volatile String detail = "OFF; restart required";
  private static final Map<String, Boolean> GATES = createGates();

  private WorldRuntime() {}

  private static Map<String, Boolean> createGates() {
    var gates = new LinkedHashMap<String, Boolean>();
    for (String name :
        List.of(
            "stage3Validation",
            "independentActors",
            "ownedActorScene",
            "actorBatch",
            "ownedWorld",
            "worldConsumers",
            "worldSprites",
            "worldContours",
            "worldStencil",
            "ownedChunks",
            "chunkScene",
            "retainWorldDestination",
            "retainUnsizedRgbaDestination",
            "retainIndependentSourceReads",
            "awaitVboSourceImports")) gates.put("pz.vulkan." + name, true);
    for (String name :
        List.of(
            "independentItems",
            "liveActorMaterialsVerify",
            "retainD24Destination",
            "retainD24FloatDestination",
            "retainD24ChunkDestination",
            "worldSpecialSprites",
            "worldBodies",
            "worldFog",
            "worldWater",
            "sharedMipSources",
            "typedR8Sources",
            "directAssetSources",
            "directNonpackedSources",
            "rehydrateNonpackedSources",
            "residentDeferredChunks",
            "cpuFirstDeferredChunks")) gates.put("pz.vulkan." + name, false);
    return Collections.unmodifiableMap(gates);
  }

  public static Map<String, Boolean> gates() {
    return GATES;
  }

  private static Map<String, Boolean> alphaGates() {
    var gates = new LinkedHashMap<String, Boolean>(GATES);
    for (String name :
        List.of(
            "worldSpecialSprites",
            "worldBodies",
            "worldFog",
            "worldWater",
            "sharedMipSources",
            "typedR8Sources",
            "directAssetSources",
            "directNonpackedSources",
            "rehydrateNonpackedSources",
            "residentDeferredChunks",
            "cpuFirstDeferredChunks",
            "reuseReadyMipSources",
            "retainR8Sources")) gates.put("pz.vulkan." + name, true);
    // The owned canvas starts in Vulkan; retained GL destination transport is unnecessary.
    for (String name :
        List.of(
            "retainWorldDestination",
            "retainUnsizedRgbaDestination",
            "retainIndependentSourceReads",
            "retainIndependentMipReads",
            "retainD24Destination",
            "retainD24FloatDestination",
            "retainD24ChunkDestination")) gates.put("pz.vulkan." + name, false);
    return gates;
  }

  public static boolean selected(
      boolean windows, boolean rendererOwned, boolean appearance, Path file, String override)
      throws IOException {
    if (!windows || !rendererOwned || !appearance) return false;
    if (override != null) return Boolean.parseBoolean(override);
    boolean enabled = false;
    if (Files.isRegularFile(file))
      try (var lines = Files.lines(file)) {
        String prefix = "tickbox|PZVKShaders|worldRenderer|";
        for (String line : (Iterable<String>) lines::iterator)
          if (line.startsWith(prefix)) enabled = line.substring(prefix.length()).equals("true");
      }
    return enabled;
  }

  private static void disable() {
    for (String gate : alphaGates().keySet()) System.setProperty(gate, "false");
    active = false;
  }

  static synchronized void suspendAlpha() {
    for (String gate : alphaGates().keySet()) System.setProperty(gate, "false");
    System.setProperty("pz.vulkan.worldPresentSurface", "false");
    active = false;
    detail = "FULL FRAME ALPHA suspended; native GL restored on following frame; restart required";
  }

  public static synchronized void load() {
    if (loaded) return;
    loaded = true;
    boolean alpha = false;
    try {
      Path file = Path.of(zombie.ZomboidFileSystem.instance.getCacheDir(), "Lua", "ModOptions.ini");
      alpha = FullFrameMode.selected(file, System.getProperty("pz.vulkan.fullFrameAlpha"));
      alphaIntent = alpha;
      if (!selected(
          System.getProperty("os.name", "").startsWith("Windows"),
          MenuBridge.ownsRenderer(),
          Stage3Runtime.appearanceAllowed(),
          file,
          alpha ? "true" : System.getProperty("pz.vulkan.worldRenderer"))) {
        detail =
            "OFF; requires Windows, Vulkan ownership, actor appearance and worldRenderer; restart"
                + " required";
        MenuBridge.log("0.23.11 world renderer " + detail);
        return;
      }
      FullFrameMode.configure(alpha);
      for (var gate : (alpha ? alphaGates() : GATES).entrySet())
        System.setProperty(gate.getKey(), gate.getValue().toString());
      if (alpha) System.setProperty("pz.vulkan.worldPresentSurface", "true");
      ClassLoader loader = WorldRuntime.class.getClassLoader();
      // Resolve importer targets outside ByteBuddy transformer reentrancy.
      for (String name :
          List.of(
              "zombie.tileDepth.TileDepthTexture",
              "zombie.core.skinnedmodel.model.jassimp.ProcessedAiScene",
              "zombie.core.skinnedmodel.model.ModelLoader",
              "zombie.core.skinnedmodel.model.ModelMesh",
              "zombie.core.skinnedmodel.model.ModelInstanceTextureCreator",
              "zombie.core.textures.TextureCombiner")) Class.forName(name, false, loader);
      // ZombieBuddy does not allow patches of its own PatchEngine. The
      // duplicate appearance advice is excluded from this release JAR.
      PatchDiscovery.install("pzvk.vulkan.itembootstrap");
      WorldRetention.install(loader);
      PatchDiscovery.install("pzvk.vulkan.actorbootstrap");
      if (alpha) PatchDiscovery.install("pzvk.vulkan.fullframealpha");
      active = true;
      detail =
          alpha
              ? "FULL FRAME ALPHA; private Vulkan canvas, direct present, unsupported passes"
                    + " omitted; restart required"
              : "ON; qualified retained world profile; legacy chunk toggles overridden for this"
                    + " run; restart required";
      MenuBridge.log("0.23.11 world renderer " + detail + " | " + PatchDiscovery.status());
    } catch (Throwable error) {
      disable();
      if (alpha) {
        FullFrameMode.configure(false);
        System.setProperty("pz.vulkan.fullFrameAlpha", "false");
        System.setProperty("pz.vulkan.worldPresentSurface", "false");
      }
      detail = "OFF after activation failure: " + error + " | " + PatchDiscovery.status();
      MenuBridge.log("0.23.11 world renderer " + detail);
    }
  }

  public static void healthHud() {
    if (!alphaIntent || !MenuBridge.ownsRenderer() || MenuBridge.isMainMenu()) return;
    if (FullFrameMode.requested()) {
      FullFrameMode.drawStatus();
      return;
    }
    zombie.ui.TextManager.instance.DrawString(
        zombie.ui.UIFont.Small,
        16,
        260,
        "Vulkan 0.23.11 FULL FRAME OFF: " + detail,
        1.0,
        0.35,
        0.2,
        1.0);
  }

  public static boolean active() {
    return active;
  }

  public static String status() {
    return "Vulkan world renderer: "
        + detail
        + (FullFrameMode.requested() ? " | " + FullFrameMode.stats() : "");
  }

  /**
   * Existing LiveActorMaterials.close owns resource destruction. Call this only after that cleanup,
   * while no further producer work can be admitted.
   */
  public static synchronized void close() {
    if (active) MenuBridge.log("World renderer closing");
    disable();
    detail = "OFF; closed";
  }
}
