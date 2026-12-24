// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;
import static pzvk.vulkan.ItemCpuAssets.*;

import java.nio.file.*;
import java.util.*;
import org.joml.*;
import zombie.core.skinnedmodel.model.*;
import zombie.core.textures.Texture;

/**
 * Opt-in first migration slice. Every accepted model pass is built from CPU assets/materials. Only
 * ItemAtlasExport touches the temporary GL consumer. Unknown materials stay native.
 */
public final class IndependentItems {
  static ModelInterop host;
  static FoundationQueue inbox;
  static FoundationDevice gpu;
  static ItemAtlasExport export;
  static final Map<String, FoundationFrame.Texture> textures = new HashMap<>();
  static final Map<Ref, ItemPng.Prepared> sourceLayouts = new HashMap<>();
  static final Set<Ref> resident = new HashSet<>();
  static final LinkedHashMap<String, Ref> targets = new LinkedHashMap<>();
  static long targetSequence,
      accepted,
      rejected,
      draws,
      uploads,
      bridges,
      materialSequence,
      smartMaterials,
      materialDraws;
  static boolean failed;
  static String reason = "not requested";

  private IndependentItems() {}

  public static String stats() {
    return "items="
        + accepted
        + " draws="
        + draws
        + " smartMaterials="
        + smartMaterials
        + " materialDraws="
        + materialDraws
        + " CPUassets="
        + captures
        + " uploads="
        + uploads
        + " legacyExports="
        + bridges
        + " retained="
        + targets.size()
        + " rejected="
        + rejected
        + " reason="
        + reason;
  }

  static float number(Object o, String n) {
    return ((Number) field(o, n)).floatValue();
  }

  static Vector3f vector(Object p, String prefix) {
    return new Vector3f(number(p, prefix + "R"), number(p, prefix + "G"), number(p, prefix + "B"));
  }

  static boolean reject(String why) {
    rejected++;
    reason = why;
    return false;
  }

  static FoundationFrame.Texture texture(Model model) throws Exception {
    if (model.tex == null) throw new IllegalArgumentException("missing texture");
    String name = model.tex.getName();
    Path p = Path.of(name);
    if (!Files.isRegularFile(p)) {
      p = Path.of("media/textures", name.endsWith(".png") ? name : name + ".png");
    }
    p = p.toAbsolutePath().normalize();
    int width = model.tex.getWidthHW(), height = model.tex.getHeightHW();
    String key = p + "#" + width + "x" + height;
    var t = textures.get(key);
    if (t != null) return t;
    if (textures.size() >= 64) throw new IllegalArgumentException("CPU texture entry budget");
    t = ItemPng.load(new Ref(Kind.TEXTURE, key, 1), p, width, height);
    if (textures.values().stream().mapToInt(FoundationFrame.Texture::bytes).sum() + t.bytes()
        > 32 * 1024 * 1024) throw new IllegalArgumentException("CPU texture byte budget");
    textures.put(key, t);
    return t;
  }

  static FoundationFrame.Texture sourceTexture(String name, boolean linear) throws Exception {
    if (name == null) throw new IllegalArgumentException("Missing material source");
    String file = name.replace('\\', '/');
    if (!file.endsWith(".png")) file += ".png";
    if (!file.startsWith("media/") && !Path.of(file).isAbsolute()) file = "media/textures/" + file;
    Path path =
        Path.of(zombie.ZomboidFileSystem.instance.getString(file)).toAbsolutePath().normalize();
    int max =
        zombie.core.Core.getInstance()
            .getMaxTextureSizeFromFlags(
                zombie.core.skinnedmodel.ModelManager.instance.getTextureFlags());
    String key = path + "#source-" + max + "-" + linear;
    var cached = textures.get(key);
    if (cached != null) return cached;
    if (textures.size() >= 64) throw new IllegalArgumentException("CPU texture entry budget");
    var prepared = ItemPng.source(new Ref(Kind.TEXTURE, key, 1), path, max, linear);
    var image = prepared.texture();
    if (textures.values().stream().mapToLong(FoundationFrame.Texture::bytes).sum() + image.bytes()
        > 32L * 1024 * 1024) throw new IllegalArgumentException("CPU texture byte budget");
    textures.put(key, image);
    sourceLayouts.put(image.ref, prepared);
    return image;
  }

  static void start() {
    ItemMigrationSafety.requireGpuAllowed();
    if (gpu != null) return;
    host = ModelInterop.acquireShared();
    if (host == null) throw new IllegalArgumentException("shared Vulkan owner not ready");
    try {
      inbox = new FoundationQueue();
      gpu =
          new FoundationDevice(
              inbox,
              host.physical,
              host.device,
              host.queue,
              host.family,
              org.lwjgl.vulkan.VK10.VK_FORMAT_D16_UNORM);
      export = new ItemAtlasExport(host, 512L * 512 * 8);
      export.initializeCycle();
    } catch (Throwable t) {
      close();
      throw t;
    }
  }

  static void submit(FoundationFrame f) {
    var ticket = inbox.submit(f);
    if (ticket == null) throw new IllegalStateException("Item queue full");
    gpu.pump();
    gpu.awaitIdle();
    if (ticket.status != FoundationQueue.Status.COMPLETE)
      throw new IllegalStateException("Item pass rejected: " + ticket.error);
  }

  public static boolean render(Object job) {
    if (!Boolean.getBoolean("pz.vulkan.independentItems") || failed) return false;
    if (ItemMigrationSafety.quarantined()) return reject("quarantined after AMD driver timeout");
    if (((Number) field(job, "done")).intValue() == 1) return true;
    boolean committed = false;
    try {
      Object p = field(job, "itemParams");
      Model model = (Model) field(p, "model");
      if (model == null || !model.isStatic || model.mesh == null || !model.mesh.isReady())
        return reject("model not ready/static");
      ItemSmartMaterial.Recipe smart =
          ItemSmartMaterial.needed(p) ? ItemSmartMaterial.prepare(p) : null;
      if (zombie.core.Core.debug
          && (zombie.debug.DebugOptions.instance.model.render.wireframe.getValue()
              || zombie.debug.DebugOptions.instance.model.render.axis.getValue()))
        return reject("debug geometry");
      var models = new ArrayList<Model>();
      var parts = new ArrayList<Matrix4f>();
      models.add(model);
      parts.add(null);
      var attachments = (List<?>) field(p, "weaponParts");
      if (attachments != null)
        for (Object part : attachments) {
          models.add((Model) field(part, "model"));
          parts.add(new Matrix4f((Matrix4f) field(part, "transform")));
        }
      var meshes = new ArrayList<Mesh>();
      var images = new ArrayList<FoundationFrame.Texture>();
      for (Model m : models) {
        if (!m.isStatic || m.mesh == null || m.tex == null || !m.tex.isReady())
          return reject("part not ready");
        if (m.effect != null && !m.effect.getName().equals("basicEffect"))
          return reject("special shader " + m.effect.getName());
        Mesh mesh = get(m.mesh);
        if (mesh == null) return reject("CPU mesh unavailable");
        meshes.add(mesh);
        images.add(texture(m));
      }
      Matrix4f projection = (Matrix4f) field(job, "projection"),
          view = (Matrix4f) field(job, "modelView");
      call(
          job,
          "calcMatrices",
          new Class[] {Matrix4f.class, Matrix4f.class, float.class, float.class},
          projection,
          view,
          0f,
          0f);
      call(job, "calcModelBounds", new Class[] {float[].class}, field(job, "bounds"));
      call(job, "calcModelOffset", new Class[] {});
      call(job, "calcEntrySize", new Class[] {});
      int w = (int) number(job, "entryW"), h = (int) number(job, "entryH");
      if (w < 1 || h < 1 || w > 512 || h > 512) return reject("entry size");
      Object entry = field(job, "entry");
      String key = (String) field(entry, "key");
      var changes = new ArrayList<Change>();
      var used = new HashSet<Ref>();
      for (int i = 0; i < models.size(); i++)
        for (Change c : List.of(meshes.get(i), images.get(i)))
          if (!resident.contains(c.ref()) && used.add(c.ref())) changes.add(c);
      if (smart != null)
        for (Change c : smart.inputs())
          if (!resident.contains(c.ref()) && used.add(c.ref())) changes.add(c);
      if (resident.size() + used.size() > 120) return reject("resident asset budget");
      long bytes = changes.stream().mapToLong(Change::bytes).sum();
      if (bytes > MAX_UPLOAD) return reject("pass upload budget");
      Ref evicted = targets.size() >= 48 ? targets.values().iterator().next() : null;
      var target =
          evicted == null
              ? new Ref(Kind.TARGET, "item-atlas-" + (++targetSequence), 1)
              : new Ref(Kind.TARGET, evicted.asset(), evicted.generation() + 1);
      changes.add(new Target(target, w, h));
      Ref materialTarget =
          smart == null ? null : new Ref(Kind.TARGET, "item-material-scratch", ++materialSequence);
      if (smart != null)
        changes.add(new Target(materialTarget, smart.width(), smart.height(), true));
      var commands = new ArrayList<Draw>();
      for (int i = 0; i < models.size(); i++) {
        var uv = models.get(i).tex.getUVScale(new zombie.iso.Vector2());
        boolean generated = i == 0 && smart != null;
        if (generated) uv.set(1, 1);
        commands.add(
            new Draw(
                meshes.get(i).ref,
                generated ? materialTarget : images.get(i).ref,
                0,
                meshes.get(i).vertices,
                ItemAtlasMaterial.make(
                    projection,
                    view,
                    (Matrix4f) field(p, "transform"),
                    parts.get(i),
                    (Vector3f) field(p, "angle"),
                    vector(p, "ambient"),
                    field(p, "tintMask") == null ? vector(p, "tint") : new Vector3f(1),
                    number(p, "hue"),
                    w,
                    h,
                    (int) number(entry, "offsetX"),
                    (int) number(entry, "offsetY"),
                    uv.x,
                    uv.y),
                ItemAtlasMaterial.STATE));
      }
      start();
      export.await();
      // Only CPU atlas placement is needed for raster coordinates; no GL state/texture read.
      // Moving the viewport to (0,0) can change subpixel edge rounding and lose silhouettes.
      call(
          WorldItemAtlas.instance,
          "assignEntryToAtlas",
          new Class[] {entry.getClass(), int.class, int.class},
          entry,
          w,
          h);
      int x = (int) number(entry, "x"), y = 512 - ((int) number(entry, "y") + h);
      var scratch = new Ref(Kind.TARGET, "item-raster-scratch", 1);
      if (!gpu.resources.containsKey(scratch.key())) changes.add(new Target(scratch, 512, 512));
      var viewport =
          new Viewport(
              x - (1024 - w) / 2 - (int) number(entry, "offsetX"),
              y - (1024 - h) / 2 - (int) number(entry, "offsetY"),
              1024,
              1024);
      var passes = new ArrayList<Pass>();
      if (smart != null) passes.add(smart.pass(materialTarget));
      passes.add(new Pass(scratch, commands, viewport));
      passes.add(Pass.crop(target, scratch, x, y));
      submit(new FoundationFrame(changes, passes));
      committed = true;
      // Rendering and cropping stay inside Vulkan. Only the legacy consumer is exported.
      Object atlas = field(entry, "atlas");
      Texture color = (Texture) field(atlas, "tex"), depth = (Texture) field(atlas, "depth");
      // Atlas's untouched cells must still be initialized for subsequent native entries.
      if ((boolean) field(atlas, "clear")) {
        zombie.core.textures.TextureFBO fbo =
            (zombie.core.textures.TextureFBO) field(WorldItemAtlas.instance, "fbo");
        ItemAtlasExport.clearLegacyAtlas(fbo, color, depth);
        set(atlas, "clear", false);
      }
      export.export(
          (FoundationResources.Target) gpu.resources.get(target.key()),
          color.getID(),
          depth.getID(),
          (int) number(entry, "x"),
          512 - ((int) number(entry, "y") + h));
      resident.addAll(used);
      uploads += used.size();
      if (evicted != null) targets.remove(targets.keySet().iterator().next());
      targets.put(key, target);
      set(entry, "ready", true);
      set(job, "done", 1);
      accepted++;
      draws += commands.size();
      bridges++;
      reason = "CPU assets -> Vulkan; legacy atlas export";
      if (smart != null) {
        smartMaterials++;
        materialDraws += smart.layers().size();
      }
      Texture.lastTextureID = -1;
      zombie.core.SpriteRenderer.ringBuffer.restoreBoundTextures = true;
      zombie.core.SpriteRenderer.ringBuffer.restoreVbos = true;
      if (accepted <= 5 || accepted % 25 == 0) System.out.println("[IndependentItems] " + stats());
      return true;
    } catch (IllegalArgumentException | java.io.IOException e) {
      if (committed) {
        failed = true;
        System.err.println("[IndependentItems] consumer failure after submission: " + e);
      }
      return reject(e.getMessage());
    } catch (Throwable e) {
      failed = true;
      System.err.println("[IndependentItems] disabled after failure: " + e);
      e.printStackTrace();
      return false;
    }
  }

  public static void close() {
    if (export != null) {
      export.await();
      export.close();
      export = null;
    }
    if (gpu != null) {
      gpu.close();
      gpu = null;
    }
    if (host != null) {
      host.close();
      host = null;
    }
    inbox = null;
    resident.clear();
    targets.clear();
    textures.clear();
    sourceLayouts.clear();
  }
}
