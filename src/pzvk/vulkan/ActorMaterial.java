// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.util.*;

/**
 * Immutable CPU skin/clothing recipe. Sources and intermediate images belong to Vulkan. No
 * SmartTexture calculation, GL resource lookup, state query or image readback.
 */
public final class ActorMaterial {
  /** Logical recipe bound; GPU passes and submissions retain MAX_DRAWS=128. */
  public static final int MAX_RECIPE_DRAWS = 1024;

  /** Preserve the former maximum of 64 stages times 128 layers across one graph. */
  public static final int MAX_PLAN_DRAWS = 64 * MAX_DRAWS;

  public record Input(Ref ref, float uvX, float uvY) {
    public Input {
      if (ref == null || (ref.kind() != Kind.TEXTURE && ref.kind() != Kind.TARGET))
        throw new IllegalArgumentException("Material image required");
      if (!Float.isFinite(uvX)
          || !Float.isFinite(uvY)
          || uvX <= 0
          || uvY <= 0
          || uvX > 1
          || uvY > 1) throw new IllegalArgumentException("Material UV scale");
    }

    public Input(Ref ref) {
      this(ref, 1, 1);
    }
  }

  /** Native clothing decals use a 256x256 logical canvas at every material resolution. */
  public record Rect(int x, int y, int width, int height) {
    public Rect {
      if (x < 0
          || y < 0
          || width <= 0
          || height <= 0
          || (long) x + width > 256
          || (long) y + height > 256) throw new IllegalArgumentException("Clothing decal bounds");
    }

    public static final Rect FULL = new Rect(0, 0, 256, 256);
  }

  public record Params(
      float red,
      float green,
      float blue,
      float hue,
      float intensity,
      float bloodDark,
      float padding,
      float cutoffMin,
      float cutoffMax) {
    public Params {
      for (float f :
          new float[] {red, green, blue, hue, intensity, bloodDark, padding, cutoffMin, cutoffMax})
        if (!Float.isFinite(f)) throw new IllegalArgumentException("Nonfinite clothing parameter");
      if (red < 0
          || green < 0
          || blue < 0
          || red > 1
          || green > 1
          || blue > 1
          || Math.abs(hue) > 2
          || intensity < 0
          || intensity > 1.6f
          || bloodDark < 0
          || bloodDark > 1
          || padding < 0
          || padding > .25f
          || cutoffMin < 0
          || cutoffMax > 1
          || cutoffMin >= cutoffMax) throw new IllegalArgumentException("Clothing parameter range");
    }

    public static Params defaults(Composite mode) {
      return new Params(
          1,
          1,
          1,
          0,
          1,
          .5f,
          mode == Composite.REMOVE_HOLE ? 1f / 64 : 0,
          mode == Composite.ADD_HOLE ? .2f : 0,
          mode == Composite.ADD_HOLE ? .55f : .00001f);
    }
  }

  public record Layer(Input source, Input mask, Composite mode, Params params, Rect rect) {
    public Layer {
      Objects.requireNonNull(source);
      Objects.requireNonNull(mode);
      Objects.requireNonNull(params);
      Objects.requireNonNull(rect);
      if (mode == Composite.NONE || mode == Composite.OVERLAY || mode == Composite.TINT)
        throw new IllegalArgumentException("Use explicit actor material operation");
      if (mode.masked() && mask == null)
        throw new IllegalArgumentException("Clothing mask required");
    }

    public Layer(Input source, Input mask, Composite mode, Params params) {
      this(source, mask, mode, params, Rect.FULL);
    }

    public Material material() {
      float[] p = Material.defaults();
      p[0] = rect.width / 256f;
      p[5] = rect.height / 256f;
      p[12] = (2 * rect.x + rect.width) / 256f - 1;
      p[13] = 1 - (2 * rect.y + rect.height) / 256f;
      p[992] = params.red;
      p[993] = params.green;
      p[994] = params.blue;
      p[996] = params.padding;
      p[997] = params.cutoffMin;
      p[998] = params.cutoffMax;
      p[999] = params.bloodDark;
      // Blood/dirt vertex shaders use full UVs, unlike blit/mask/hue shaders.
      if (!mode.overlay()) {
        p[1044] = source.uvX;
        p[1045] = source.uvY;
      }
      p[1046] = params.intensity;
      p[1047] = params.hue;
      p[1049] = mode.ordinal();
      return new Material(p);
    }

    public Draw draw() {
      return new Draw(
          ItemSmartMaterial.QUAD,
          source.ref,
          0,
          6,
          material(),
          State.composite(mode),
          mask == null ? null : mask.ref);
    }
  }

  public record Recipe(Ref target, int width, int height, List<Layer> layers) {
    public Recipe {
      requireKind(target, Kind.TARGET);
      dimensions(width, height);
      if (width > 2048 || height > 2048)
        throw new IllegalArgumentException("Actor material size budget");
      layers = List.copyOf(layers);
      if (layers.isEmpty() || layers.size() > MAX_RECIPE_DRAWS)
        throw new IllegalArgumentException("Actor material layer budget");
      for (Layer l : layers)
        if (target.equals(l.source.ref) || (l.mask != null && target.equals(l.mask.ref)))
          throw new IllegalArgumentException("Actor material feedback");
    }

    public Target allocation() {
      return new Target(target, width, height, true);
    }

    /** Existing single-pass callers retain their old contract. */
    public Pass pass() {
      if (layers.size() > MAX_DRAWS)
        throw new IllegalArgumentException("Actor material requires continuation; use passes()");
      return new Pass(target, layers.stream().map(Layer::draw).toList());
    }

    /**
     * Clear once, then continue blending into exactly the same stored RGBA image. No sampled seed,
     * extra target, alpha multiplication or image resampling.
     */
    public List<Pass> passes() {
      var passes = new ArrayList<Pass>();
      for (int first = 0; first < layers.size(); first += MAX_DRAWS) {
        var draws =
            layers.subList(first, Math.min(layers.size(), first + MAX_DRAWS)).stream()
                .map(Layer::draw)
                .toList();
        passes.add(first == 0 ? new Pass(target, draws) : Pass.load(target, draws, null));
      }
      return List.copyOf(passes);
    }
  }

  /** Whole appearance graph; submission budgets apply per batch, not per outfit. */
  public record Plan(List<Change> sources, List<Recipe> stages) {
    public Plan {
      sources = List.copyOf(sources);
      stages = List.copyOf(stages);
      if (stages.isEmpty() || stages.size() > 64 || sources.size() + stages.size() + 1 > 256)
        throw new IllegalArgumentException("Appearance graph budget");
      if (sources.stream().mapToLong(Change::bytes).sum() > 64L * 1024 * 1024)
        throw new IllegalArgumentException("Appearance upload budget");
      if (stages.stream().mapToLong(s -> s.layers().size()).sum() > MAX_PLAN_DRAWS)
        throw new IllegalArgumentException("Appearance total layer budget");
      var ready = new HashSet<Ref>();
      for (Change c : sources)
        if (!(c instanceof Texture) || !ready.add(c.ref()))
          throw new IllegalArgumentException("Unique source images required");
      for (Recipe stage : stages) {
        for (Layer l : stage.layers) {
          if (!ready.contains(l.source.ref) || (l.mask != null && !ready.contains(l.mask.ref)))
            throw new IllegalArgumentException("Unresolved actor material input");
        }
        if (!ready.add(stage.target))
          throw new IllegalArgumentException("Duplicate actor material output");
      }
    }

    public List<Change> changes() {
      var list = new ArrayList<Change>(sources);
      list.add(ItemSmartMaterial.quad());
      for (Recipe stage : stages) list.add(stage.allocation());
      return List.copyOf(list);
    }

    public List<Pass> passes() {
      return stages.stream().flatMap(stage -> stage.passes().stream()).toList();
    }

    public List<FoundationFrame> frames() {
      return batches(changes(), passes());
    }
  }

  /** Preserve dependency order while retaining the existing 16 MiB/128-draw submission caps. */
  public static List<FoundationFrame> batches(List<Change> changes, List<Pass> passes) {
    var result = new ArrayList<FoundationFrame>();
    var uploads = new ArrayList<Change>();
    var draws = new ArrayList<Pass>();
    long bytes = 0;
    int count = 0;
    for (Change change : changes) {
      if (change.bytes() > MAX_UPLOAD)
        throw new IllegalArgumentException("Single appearance asset budget");
      if (uploads.size() == 128 || bytes + change.bytes() > MAX_UPLOAD) {
        result.add(new FoundationFrame(uploads, List.of()));
        uploads = new ArrayList<>();
        bytes = 0;
      }
      uploads.add(change);
      bytes += change.bytes();
    }
    for (Pass pass : passes) {
      if (draws.size() == 16 || count + pass.draws().size() > MAX_DRAWS) {
        result.add(new FoundationFrame(uploads, draws));
        uploads = new ArrayList<>();
        draws = new ArrayList<>();
        count = 0;
      }
      draws.add(pass);
      count += pass.draws().size();
    }
    if (!uploads.isEmpty() || !draws.isEmpty()) result.add(new FoundationFrame(uploads, draws));
    return List.copyOf(result);
  }

  public static FoundationFrame frame(List<Change> sourceImages, List<Recipe> stages) {
    var frames = new Plan(sourceImages, stages).frames();
    if (frames.size() != 1)
      throw new IllegalArgumentException(
          "Appearance requires multiple submissions; use Plan.frames()");
    return frames.get(0);
  }
}
