// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;
import static pzvk.vulkan.ItemCpuAssets.*;

import java.nio.*;
import java.util.*;
import org.joml.Vector3f;

/**
 * CPU description of the game's item material recipe, rendered only into private Vulkan images. No
 * SmartTexture.calculate, GL IDs, GL state, or generated texture readback.
 */
final class ItemSmartMaterial {
  static final Ref QUAD = new Ref(Kind.MESH, "item-material-quad", 1);

  record Layer(Texture image, Texture mask, Composite mode, float strength, Vector3f tint) {}

  record Recipe(List<Layer> layers, int width, int height) {
    List<Change> inputs() {
      var all = new LinkedHashMap<Ref, Change>();
      all.put(QUAD, quad());
      for (var l : layers) {
        all.put(l.image.ref, l.image);
        if (l.mask != null) all.put(l.mask.ref, l.mask);
      }
      return List.copyOf(all.values());
    }

    Pass pass(Ref target) {
      var draws = new ArrayList<Draw>();
      for (var l : layers)
        draws.add(
            new Draw(
                QUAD,
                l.image.ref,
                0,
                6,
                material(l),
                State.composite(l.mode),
                l.mask == null ? null : l.mask.ref));
      return new Pass(target, draws);
    }
  }

  static boolean needed(Object p) {
    return field(p, "modelTextureName") != null
        && (IndependentItems.number(p, "bloodLevel") > 0
            || field(p, "tintMask") != null
            || (IndependentItems.number(p, "fluidLevel") > 0
                && field(p, "fluidTextureMask") != null));
  }

  static Recipe prepare(Object p) throws Exception {
    var layers = new ArrayList<Layer>();
    layers.add(
        new Layer(
            IndependentItems.sourceTexture((String) field(p, "modelTextureName"), true),
            null,
            Composite.BLIT,
            1,
            new Vector3f(1)));
    String tint = (String) field(p, "tintMask");
    float blood = IndependentItems.number(p, "bloodLevel");
    // Tint and blood share category 300 in the native recipe: blood updates its first
    // overlay's intensity when a tint layer exists; it does not append weapon blood.
    if (tint != null)
      addTinted(layers, tint, blood > 0 ? clamp(blood) : 1, IndependentItems.vector(p, "tint"));
    else if (blood > 0)
      layers.add(
          new Layer(
              IndependentItems.sourceTexture(
                  "media/textures/BloodTextures/BloodOverlayWeapon.png", true),
              IndependentItems.sourceTexture(
                  "media/textures/BloodTextures/BloodOverlayWeaponMask.png", false),
              Composite.OVERLAY,
              clamp(blood),
              new Vector3f(1)));
    String fluid = (String) field(p, "fluidTextureMask");
    float level = IndependentItems.number(p, "fluidLevel");
    if (fluid != null && level > 0) {
      var c = (zombie.core.Color) field(p, "fluidTint");
      addTinted(layers, fluid, clamp(level), new Vector3f(c.getR(), c.getG(), c.getB()));
    }
    int w = 1, h = 1;
    for (var l : layers) {
      w = Math.max(w, l.image.width);
      h = Math.max(h, l.image.height);
    }
    // Bound the generated material independently of each source asset.
    if (w > 2048 || h > 2048) throw new IllegalArgumentException("Generated item material budget");
    return new Recipe(List.copyOf(layers), w, h);
  }

  static void addTinted(List<Layer> layers, String name, float strength, Vector3f tint)
      throws Exception {
    var tex = IndependentItems.sourceTexture(name, true);
    var mask = IndependentItems.sourceTexture("media/textures/FullAlpha.png", false);
    layers.add(new Layer(tex, mask, Composite.OVERLAY, strength, new Vector3f(1)));
    layers.add(new Layer(tex, null, Composite.TINT, 1, new Vector3f(tint)));
  }

  static float clamp(float f) {
    if (!Float.isFinite(f)) throw new IllegalArgumentException("Nonfinite item material");
    return Math.max(0, Math.min(1, f));
  }

  static Material material(Layer l) {
    float[] p = Material.defaults();
    p[992] = l.tint.x;
    p[993] = l.tint.y;
    p[994] = l.tint.z;
    p[1046] = l.strength;
    p[1049] = l.mode.ordinal();
    // Native blit/hueChange crop padded PNGs; overlayMask intentionally uses full UVs.
    var input = IndependentItems.sourceLayouts.get(l.image.ref);
    if (input != null && l.mode != Composite.OVERLAY) {
      p[1044] = input.uvX();
      p[1045] = input.uvY();
    }
    return new Material(p);
  }

  static Mesh quad() {
    ByteBuffer b = ByteBuffer.allocate(6 * STRIDE).order(ByteOrder.nativeOrder());
    float[][] vertices = {
      {-1, -1, 0, 0}, {1, -1, 1, 0}, {1, 1, 1, 1}, {-1, -1, 0, 0}, {1, 1, 1, 1}, {-1, 1, 0, 1}
    };
    for (float[] v : vertices) {
      b.putFloat(v[0])
          .putFloat(v[1])
          .putFloat(0)
          .putFloat(0)
          .putFloat(0)
          .putFloat(1)
          .putFloat(v[2])
          .putFloat(v[3]);
      for (int i = 0; i < 8; i++) b.putFloat(0);
    }
    return new Mesh(QUAD, b.flip());
  }
}
