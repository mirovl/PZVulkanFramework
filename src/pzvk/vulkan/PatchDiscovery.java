// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.io.IOException;
import java.net.*;
import java.nio.file.*;
import java.util.*;
import java.util.zip.ZipFile;
import me.zed_0xff.zombie_buddy.Patch;
import me.zed_0xff.zombie_buddy.PatchEngine;

/**
 * Advertises the physical mod to ClassGraph even when its production loader has no discoverable
 * classpath. Parent-first loading keeps the original mod classes; the scanner never defines a
 * second renderer or game class family.
 */
public final class PatchDiscovery {
  private static URLClassLoader scanner;
  private static Path origin;
  private static final Map<String, Integer> verified = new LinkedHashMap<>();
  private static final Set<String> installed = new HashSet<>();
  private static final String ROOT = "pzvk.vulkan.";
  private static final String DUPLICATE = "PatchLiveActorMaterials";

  private PatchDiscovery() {}

  private static Path locate() throws Exception {
    var protection = PatchDiscovery.class.getProtectionDomain();
    var source = protection == null ? null : protection.getCodeSource();
    if (source != null
        && source.getLocation() != null
        && source.getLocation().getProtocol().equals("file"))
      return Path.of(source.getLocation().toURI()).toRealPath();
    URL resource = PatchDiscovery.class.getResource("/pzvk/vulkan/PatchDiscovery.class");
    if (resource != null && resource.openConnection() instanceof JarURLConnection jar)
      return Path.of(jar.getJarFileURL().toURI()).toRealPath();
    if (resource != null && resource.getProtocol().equals("file")) {
      Path file = Path.of(resource.toURI()).toRealPath();
      for (int n = 0; n < 3; n++) file = file.getParent();
      return file;
    }
    throw new IOException("Cannot locate the full mod JAR for patch discovery: " + resource);
  }

  private static synchronized ClassLoader scanner() throws Exception {
    if (scanner == null) {
      origin = locate();
      if (!Files.isDirectory(origin) && !Files.isRegularFile(origin))
        throw new IOException("Patch source is absent: " + origin);
      scanner =
          new URLClassLoader(
              new URL[] {origin.toUri().toURL()}, PatchDiscovery.class.getClassLoader());
      MenuBridge.log(
          "Patch discovery physical source="
              + origin
              + "; parent-first scanner="
              + scanner.getClass().getName());
    }
    // Keep the loader alive: ByteBuddy may request advice resources after
    // registration. It is not an independent renderer class loader.
    return scanner;
  }

  private static Set<String> expected(String pkg) {
    var names = new TreeSet<String>();
    if (pkg.equals(ROOT + "bootstrap")) {
      for (String name :
          List.of(
              "PatchActorAppearance$Combine",
              "PatchActorAppearance$Destroy",
              "PatchActorAppearance$Release",
              "PatchActorAppearance$Reset",
              "PatchActorAppearance$Scope",
              "PatchClose",
              "PatchDirectTiles",
              "PatchEffectLua",
              "PatchEffects",
              "PatchFog",
              "PatchFramePacing",
              "PatchFullFrameHealth",
              "PatchHud",
              "PatchInstancedModels",
              "PatchLuaWorldOverlay",
              "PatchMenuEnter",
              "PatchMenuExit",
              "PatchModelInvalidation",
              "PatchModelProbe",
              "PatchOwnedChunkBegin",
              "PatchOwnedChunkEnd",
              "PatchParticles",
              "PatchPuddles",
              "PatchSharedDepth",
              "PatchSwap",
              "PatchTextureUpdate",
              "PatchTileRevision",
              "PatchTiles",
              "PatchUi",
              "PatchUpscaleFboBegin",
              "PatchUpscaleFboEnd",
              "PatchUpscaleScissor",
              "PatchUpscaleViewport",
              "PatchWater",
              "PatchWeatherOverlay",
              "PatchWindowMode",
              "PatchWorldCursor",
              "PatchWorldUi")) names.add(pkg + "." + name);
    } else if (pkg.equals(ROOT + "itembootstrap")) {
      for (String name :
          List.of(
              "PatchIndependentActorText",
              "PatchIndependentItemAssets",
              "PatchIndependentItems",
              "PatchIndependentItemsReset")) names.add(pkg + "." + name);
    } else if (pkg.equals(ROOT + "actorbootstrap")) {
      String suffixes =
          """
          PatchActorBatchBoundaries$B0 PatchActorBatchBoundaries$B11 PatchActorBatchBoundaries$B2
          PatchActorBatchBoundaries$B4 PatchActorBatchBoundaries$B5 PatchActorBatchBoundaries$B6
          PatchActorBatchBoundaries$B7 PatchActorBatchBoundaries$B9 PatchActorBatchBoundaries$Range12C
          PatchActorBatchScope$CameraEnd PatchActorBatchScope$Debug PatchActorBatchScope$Scope
          PatchDirectAssetSources$Changed PatchDirectAssetSources$CoreImage PatchDirectAssetSources$CoreSubImage
          PatchDirectAssetSources$Destroy PatchDirectAssetSources$ForeignImage PatchDirectAssetSources$ForeignSubImage
          PatchDirectAssetSources$Producer PatchDirectAssetSources$Reload PatchDirectAssetSources$Upload
          PatchOwnedActorScene PatchOwnedBodyAtlas$Clear PatchOwnedBodyAtlas$Job PatchOwnedBodyAtlas$Pack
          PatchOwnedBodyAtlas$Producer PatchOwnedBodyAtlas$Reset PatchOwnedFog$Drawer PatchOwnedFog$LegacyBegin
          PatchOwnedFog$LegacyEnd PatchOwnedFog$LegacyOverride PatchOwnedWater$Draw PatchOwnedWater$Geometry
          PatchOwnedWater$Model PatchOwnedWorld$Chunk PatchOwnedWorld$Immediate PatchOwnedWorld$Instanced
          PatchOwnedWorld$Invalidate PatchOwnedWorld$ListDraw PatchOwnedWorld$Range PatchOwnedWorld$Swap
          PatchOwnedWorld$Update PatchWorldConsumers$ArbFramebuffer PatchWorldConsumers$AtlasClose
          PatchWorldConsumers$Changed PatchWorldConsumers$CpuImage PatchWorldConsumers$Destroy
          PatchWorldConsumers$ExtFramebuffer PatchWorldConsumers$Mesh PatchWorldConsumers$Program
          PatchWorldConsumers$Reload PatchWorldConsumers$ShaderReload PatchWorldConsumers$Sky
          PatchWorldConsumers$Vbo PatchWorldConsumers$Vehicle PatchWorldSpriteDepth$Changed
          PatchWorldSpriteDepth$Destroy PatchWorldSpriteDepth$ForeignImage PatchWorldSpriteDepth$ForeignPartial
          PatchWorldSpriteDepth$ForeignUpload PatchWorldSpriteDepth$Partial PatchWorldSpriteDepth$Producer
          PatchWorldSpriteDepth$Reload PatchWorldSpriteDepth$RenderTask PatchWorldSpriteDepth$Upload
          PatchWorldSprites$Draw PatchWorldSprites$Run PatchWorldSprites$Snapshot
          """;
      for (String name : suffixes.trim().split("\\s+")) names.add(pkg + "." + name);
    } else if (pkg.equals(ROOT + "retainedbootstrap")) {
      for (int n = 0; n < 196; n++) names.add(pkg + ".PatchRetainedBoundaries$B" + n);
      for (String name : List.of("ArbBlit", "DisableFramebufferSrgb", "EnableFramebufferSrgb"))
        names.add(pkg + ".PatchRetainedBoundaries$" + name);
    } else if (pkg.equals(ROOT + "fullframealpha")) {
      names.add(pkg + ".PatchChunkModels$Drawer");
      names.add(pkg + ".PatchChunkModels$Mesh");
      for (String name :
          List.of(
              "ActorRejected",
              "Close",
              "FrameEnd",
              "Hud",
              "LegacyPreviewGuard",
              "Present",
              "SpecialSpriteRejected",
              "SpriteRejected",
              "SurfaceClose",
              "UiBegin",
              "VboRejected")) names.add(pkg + ".PatchFullFrameAlpha$" + name);
    } else throw new IllegalArgumentException("Unqualified patch package: " + pkg);
    return names;
  }

  private static Set<String> physicalClasses(String pkg) throws IOException {
    String prefix = pkg.replace('.', '/') + "/";
    var result = new TreeSet<String>();
    if (Files.isDirectory(origin)) {
      Path directory = origin.resolve(prefix);
      if (Files.isDirectory(directory))
        try (var files = Files.list(directory)) {
          for (Path file : (Iterable<Path>) files::iterator)
            if (Files.isRegularFile(file) && file.getFileName().toString().endsWith(".class"))
              result.add(pkg + "." + file.getFileName().toString().replaceFirst("\\.class$", ""));
        }
    } else
      try (var jar = new ZipFile(origin.toFile())) {
        for (var entries = jar.entries(); entries.hasMoreElements(); ) {
          String name = entries.nextElement().getName();
          if (name.startsWith(prefix)
              && name.endsWith(".class")
              && name.indexOf('/', prefix.length()) < 0)
            result.add(name.substring(0, name.length() - 6).replace('/', '.'));
        }
      }
    return result;
  }

  public static synchronized List<Class<?>> verify(String pkg) throws Exception {
    ClassLoader loader = scanner();
    Set<String> expected = expected(pkg), physical = physicalClasses(pkg);
    var annotated = new TreeSet<String>();
    ClassLoader parent = PatchDiscovery.class.getClassLoader();
    for (String name : physical) {
      if (pkg.equals(ROOT + "actorbootstrap")
          && (name.equals(pkg + "." + DUPLICATE) || name.startsWith(pkg + "." + DUPLICATE + "$")))
        throw new IllegalStateException(
            "Duplicate actor appearance advice remains in full package: " + name);
      Class<?> type = Class.forName(name, false, parent);
      if (type.getAnnotation(Patch.class) != null) annotated.add(name);
    }
    if (!annotated.equals(expected))
      throw new IllegalStateException(
          "Physical patch inventory differs for "
              + pkg
              + ": missing="
              + difference(expected, annotated)
              + " unexpected="
              + difference(annotated, expected));
    List<Class<?>> patches = PatchEngine.collectPatches(pkg, loader);
    var discovered = new TreeSet<String>();
    for (Class<?> type : patches) {
      if (type != Class.forName(type.getName(), false, parent))
        throw new IllegalStateException("Patch class identity changed: " + type.getName());
      if (!discovered.add(type.getName()))
        throw new IllegalStateException("Duplicate discovered patch: " + type.getName());
    }
    if (!discovered.equals(expected))
      throw new IllegalStateException(
          "Patch scanner found "
              + discovered.size()
              + " / "
              + expected.size()
              + " for "
              + pkg
              + ": missing="
              + difference(expected, discovered)
              + " unexpected="
              + difference(discovered, expected));
    verified.put(pkg, discovered.size());
    MenuBridge.log(
        "Patch discovery verified "
            + pkg
            + "="
            + discovered.size()
            + " exact class names; physical="
            + origin);
    return List.copyOf(patches);
  }

  private static Set<String> difference(Set<String> first, Set<String> second) {
    var result = new TreeSet<>(first);
    result.removeAll(second);
    return result;
  }

  public static synchronized void install(String pkg) {
    if (installed.contains(pkg)) return;
    try {
      verify(pkg);
      PatchEngine.applyPatches(pkg, scanner());
      installed.add(pkg);
      MenuBridge.log("Patch package registration completed " + pkg + "=" + verified.get(pkg));
    } catch (RuntimeException | Error error) {
      throw error;
    } catch (Exception error) {
      throw new IllegalStateException("Patch registration failed for " + pkg, error);
    }
  }

  public static synchronized String status() {
    return "patch inventory=" + verified + " registered=" + installed + " source=" + origin;
  }
}
