// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.EffectLua.*;

import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;
import se.krka.kahlua.vm.KahluaTable;
import zombie.gameStates.ChooseGameInfo;

/** Named/table conversion and bounded asset loading. All operations are CPU-only. */
final class ResourceLua {
  static int integer(KahluaTable t, String key, int fallback, int min, int max) {
    double n = number(t, key, fallback);
    if (n != Math.rint(n) || n < min || n > max)
      throw new IllegalArgumentException(key + " must be an integer in " + min + ".." + max);
    return (int) n;
  }

  static float[] array(Object value, int exact, int max) {
    if (!(value instanceof KahluaTable t) || t.len() > max || (exact >= 0 && t.len() != exact))
      throw new IllegalArgumentException(
          "Expected numeric list" + (exact >= 0 ? " of " + exact : ""));
    float[] result = new float[t.len()];
    for (int i = 0; i < result.length; i++) {
      Object v = t.rawget((double) i + 1);
      if (!(v instanceof Number n) || !Float.isFinite(n.floatValue()))
        throw new IllegalArgumentException("List must contain finite numbers");
      result[i] = ((Number) v).floatValue();
    }
    return result;
  }

  static float[] matrix(Object raw) {
    return raw == null ? ResourceRegistry.identity() : array(raw, 16, 16);
  }

  static boolean optionalBool(KahluaTable t, String key, boolean fallback) {
    return t.rawget(key) == null ? fallback : bool(t, key);
  }

  static Object dispatch(String op, KahluaTable t) {
    ResourceRegistry r = Effects.RESOURCES;
    String mod = text(t, "modId", null), id = text(t, "handle", null);
    switch (op) {
      case "vk.texture":
        {
          int w = integer(t, "width", 0, 1, 2048), h = integer(t, "height", 0, 1, 2048);
          if ((long) w * h > ResourceRegistry.MAX_PIXELS)
            throw new IllegalArgumentException("Texture exceeds 1M pixels");
          if (!(t.rawget("pixels") instanceof KahluaTable p) || p.len() != w * h)
            throw new IllegalArgumentException("pixels needs width*height RGBA8 numbers");
          int[] pixels = new int[w * h];
          for (int i = 0; i < pixels.length; i++) {
            Object v = p.rawget((double) i + 1);
            if (!(v instanceof Number n)
                || n.doubleValue() < 0
                || n.doubleValue() > 4294967295L
                || n.doubleValue() != Math.rint(n.doubleValue()))
              throw new IllegalArgumentException("Pixel must be 0xRRGGBBAA");
            int rgba = (int) ((Number) v).longValue();
            pixels[i] = Integer.reverseBytes(rgba);
          }
          return r.texture(mod, id, w, h, pixels);
        }
      case "vk.loadTexture":
        return load(r, mod, text(t, "path", null));
      case "vk.buffer":
        return r.buffer(mod, id, array(t.rawget("values"), -1, ResourceRegistry.MAX_PIXELS));
      case "vk.mesh":
        {
          float[] vertices = array(t.rawget("vertices"), -1, ResourceRegistry.MAX_VERTICES * 8);
          if (vertices.length % 8 != 0)
            throw new IllegalArgumentException("Vertex layout is x,y,z,nx,ny,nz,u,v");
          Object raw = t.rawget("indices");
          if (raw != null) {
            float[] indices = array(raw, -1, ResourceRegistry.MAX_VERTICES);
            float[] expanded = new float[indices.length * 8];
            for (int i = 0; i < indices.length; i++) {
              float n = indices[i];
              if (n != Math.rint(n) || n < 1 || n > vertices.length / 8)
                throw new IllegalArgumentException("Indices are 1-based vertex indices");
              System.arraycopy(vertices, ((int) n - 1) * 8, expanded, i * 8, 8);
            }
            vertices = expanded;
          }
          return r.mesh(mod, id, vertices);
        }
      case "vk.material":
        return r.material(
            mod,
            id,
            text(t, "texture", null),
            t.rawget("tint") == null ? new float[] {1, 1, 1, 1} : array(t.rawget("tint"), 4, 4),
            optionalBool(t, "blend", false),
            optionalBool(t, "depthTest", true),
            optionalBool(t, "depthWrite", true));
      case "vk.target":
        return r.target(mod, integer(t, "width", 0, 1, 2048), integer(t, "height", 0, 1, 2048));
      case "vk.batch":
        {
          if (!(t.rawget("draws") instanceof KahluaTable list) || list.len() > 32)
            throw new IllegalArgumentException("draws must be a list of up to 32 commands");
          List<ResourceRegistry.Draw> draws = new ArrayList<>();
          for (int i = 1; i <= list.len(); i++) {
            if (!(list.rawget((double) i) instanceof KahluaTable d))
              throw new IllegalArgumentException("Draw must be a table");
            draws.add(
                new ResourceRegistry.Draw(
                    text(d, "mesh", null),
                    text(d, "material", null),
                    matrix(d.rawget("transform"))));
          }
          return r.batch(
              mod,
              id,
              draws,
              t.rawget("projection") == null ? null : matrix(t.rawget("projection")));
        }
      case "vk.submit":
        {
          String batch = text(t, "batch", null);
          if (batch != null) {
            r.submitBatch(mod, id, batch);
            return true;
          }
          if (!(t.rawget("draws") instanceof KahluaTable list) || list.len() > 32)
            throw new IllegalArgumentException("draws must be a list of up to 32 commands");
          List<ResourceRegistry.Draw> draws = new ArrayList<>();
          for (int i = 1; i <= list.len(); i++) {
            if (!(list.rawget((double) i) instanceof KahluaTable d))
              throw new IllegalArgumentException("Draw must be a table");
            draws.add(
                new ResourceRegistry.Draw(
                    text(d, "mesh", null),
                    text(d, "material", null),
                    matrix(d.rawget("transform"))));
          }
          r.submit(mod, id, draws, matrix(t.rawget("projection")));
          return true;
        }
      case "vk.destroy":
        r.destroy(mod, id);
        return true;
      case "vk.release":
        r.releaseMod(mod);
        return true;
      case "vk.status":
        {
          var item = r.get(mod, id, null);
          var out = table();
          out.rawset("kind", item.kind());
          out.rawset("bytes", (double) item.bytes());
          out.rawset("revision", (double) item.revision());
          out.rawset("width", (double) item.width());
          out.rawset("height", (double) item.height());
          return out;
        }
      default:
        throw new IllegalArgumentException("Unknown resource operation: " + op);
    }
  }

  private static String load(ResourceRegistry registry, String modId, String path) {
    if (path == null
        || path.contains("..")
        || path.contains(":")
        || path.contains("\\")
        || path.startsWith("/")
        || !path.toLowerCase(Locale.ROOT).endsWith(".png"))
      throw new IllegalArgumentException(
          "Texture path must be a relative .png path inside the mod");
    var mod = ChooseGameInfo.getAvailableModDetails(modId);
    if (mod == null) throw new IllegalArgumentException("Mod not available: " + modId);
    try {
      Path file = null;
      for (String dir : new String[] {mod.getVersionDir(), mod.getCommonDir()}) {
        if (dir == null) continue;
        Path root = Path.of(dir).toRealPath(), candidate = root.resolve(path).normalize();
        if (!candidate.startsWith(root) || !Files.isRegularFile(candidate)) continue;
        candidate = candidate.toRealPath();
        if (!candidate.startsWith(root))
          throw new IllegalArgumentException("Texture escaped mod directory");
        file = candidate;
        break;
      }
      if (file == null || Files.size(file) > 8L * 1024 * 1024)
        throw new IllegalArgumentException("Texture missing or larger than 8 MiB");
      try (var stream = ImageIO.createImageInputStream(file.toFile())) {
        var readers = ImageIO.getImageReaders(stream);
        if (!readers.hasNext()) throw new IllegalArgumentException("Not a readable PNG");
        var decoder = readers.next();
        try {
          decoder.setInput(stream, true, true);
          if (!decoder.getFormatName().equalsIgnoreCase("png"))
            throw new IllegalArgumentException("Only PNG is supported");
          int w = decoder.getWidth(0), h = decoder.getHeight(0);
          if (w < 1 || h < 1 || w > 2048 || h > 2048 || (long) w * h > ResourceRegistry.MAX_PIXELS)
            throw new IllegalArgumentException("Texture exceeds 1M pixels");
          var image = decoder.read(0);
          int[] pixels = new int[w * h];
          for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
              int argb = image.getRGB(x, h - y - 1);
              pixels[y * w + x] = (argb & 0xff00ff00) | ((argb >> 16) & 255) | ((argb & 255) << 16);
            }
          return registry.texture(modId, null, w, h, pixels);
        } finally {
          decoder.dispose();
        }
      }
    } catch (java.io.IOException e) {
      throw new IllegalArgumentException("Cannot load texture: " + e.getMessage());
    }
  }

  private ResourceLua() {}
}
