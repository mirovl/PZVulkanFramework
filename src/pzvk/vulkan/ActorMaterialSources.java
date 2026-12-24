// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.nio.file.*;
import java.util.*;
import zombie.core.textures.TextureCombinerCommand;

/**
 * One CPU appearance-build scope. Generated inputs are immutable recipes, never GL textures. The
 * upstream caller maps an output identity after each command list has been described. Scope
 * disposal drops caches; jobs retain only their bounded immutable recipe graphs.
 */
public final class ActorMaterialSources {
  public record Node(
      ActorMaterial.Input input,
      Texture pixels,
      ActorMaterial.Recipe recipe,
      List<Node> dependencies) {
    public Node {
      dependencies = List.copyOf(dependencies);
    }

    public ActorMaterial.Plan plan() {
      var seen = new HashSet<Ref>();
      var sources = new ArrayList<Change>();
      var stages = new ArrayList<ActorMaterial.Recipe>();
      collect(this, seen, sources, stages);
      return new ActorMaterial.Plan(sources, stages);
    }

    private static void collect(
        Node n, Set<Ref> seen, List<Change> sources, List<ActorMaterial.Recipe> stages) {
      if (!seen.add(n.input.ref())) return;
      for (Node dep : n.dependencies) collect(dep, seen, sources, stages);
      if (n.pixels != null) sources.add(n.pixels);
      else stages.add(n.recipe);
    }
  }

  private final IdentityHashMap<zombie.core.textures.Texture, Node> generated =
      new IdentityHashMap<>();
  private final Map<String, Node> sources = new HashMap<>();
  private long bytes;
  private int sequence;
  private static final java.util.concurrent.atomic.AtomicLong SCOPES =
      new java.util.concurrent.atomic.AtomicLong();
  private final String scope = "appearance-" + SCOPES.incrementAndGet() + "-";

  public void bind(zombie.core.textures.Texture output, Node recipe) {
    if (output != null) {
      generated.remove(output);
      if (recipe != null) {
        if (generated.size() >= 128) throw new IllegalArgumentException("Appearance output budget");
        generated.put(output, recipe);
      }
    }
  }

  private Node input(zombie.core.textures.Texture texture, boolean mask) throws Exception {
    Node node = generated.get(texture);
    if (node != null) return node;
    if (texture instanceof zombie.core.textures.SmartTexture smart) {
      node = generated.get(smart.result);
      if (node != null) return node;
    }
    if (texture == null || texture.getName() == null)
      throw new IllegalArgumentException("Unresolved generated clothing source");
    String file = texture.getName().replace('\\', '/');
    if (!file.endsWith(".png")) file += ".png";
    if (!file.startsWith("media/") && !Path.of(file).isAbsolute()) file = "media/textures/" + file;
    Path path =
        Path.of(zombie.ZomboidFileSystem.instance.getString(file)).toAbsolutePath().normalize();
    String key = path + "#" + mask;
    node = sources.get(key);
    if (node != null) return node;
    if (sources.size() >= 128) throw new IllegalArgumentException("Appearance source count budget");
    int limit =
        zombie.core.Core.getInstance()
            .getMaxTextureSizeFromFlags(
                zombie.core.skinnedmodel.ModelManager.instance.getTextureFlags());
    var decoded = AppearancePngCache.get(path, limit, !mask);
    Texture image = decoded.texture();
    if (bytes + image.bytes() > 64L * 1024 * 1024)
      throw new IllegalArgumentException("Appearance CPU image budget");
    bytes += image.bytes();
    node =
        new Node(
            new ActorMaterial.Input(image.ref, decoded.uvX(), decoded.uvY()),
            image,
            null,
            List.of());
    sources.put(key, node);
    return node;
  }

  public Node snapshot(List<TextureCombinerCommand> commands) throws Exception {
    if (commands.isEmpty()) {
      // Vanilla TextureCombiner returns a cleared 32x32 texture for an empty list.
      Texture transparent =
          new Texture(
              new Ref(Kind.TEXTURE, "appearance-empty-source", 1),
              32,
              32,
              false,
              false,
              List.of(new byte[32 * 32 * 4]));
      Node source =
          new Node(new ActorMaterial.Input(transparent.ref), transparent, null, List.of());
      var recipe =
          new ActorMaterial.Recipe(
              new Ref(Kind.TARGET, scope + "material-" + (sequence++), 1),
              32,
              32,
              List.of(
                  new ActorMaterial.Layer(
                      source.input,
                      null,
                      Composite.BLIT,
                      ActorMaterial.Params.defaults(Composite.BLIT))));
      return new Node(new ActorMaterial.Input(recipe.target()), null, recipe, List.of(source));
    }
    if (commands.size() > ActorMaterial.MAX_RECIPE_DRAWS)
      throw new IllegalArgumentException("Appearance command budget: " + commands.size());
    var layers = new ArrayList<ActorMaterial.Layer>();
    var dependencies = new ArrayList<Node>();
    int width = 1, height = 1;
    for (var command : commands) {
      if (command.shader == null) throw new IllegalArgumentException("Missing clothing shader");
      Composite mode =
          switch (command.shader.getShaderProgram().getName()) {
            case "blit" -> Composite.BLIT;
            case "hueChange" -> Composite.HUE;
            case "overlayMask" -> Composite.BLOOD;
            case "dirtMask" -> Composite.DIRT;
            case "bodyMask" -> Composite.BODY_MASK;
            case "bodyMaskHue" -> Composite.BODY_MASK_HUE;
            case "bodyMaskTint" -> Composite.BODY_MASK_TINT;
            case "addHole" -> Composite.ADD_HOLE;
            case "removeHole" -> Composite.REMOVE_HOLE;
            default -> throw new IllegalArgumentException("Unsupported clothing shader");
          };
      // Validate native command semantics; never silently approximate a modded blend mode.
      if (command.blendSrc != (mode.overlay() ? 774 : 770)
          || command.blendDest != (mode == Composite.ADD_HOLE ? 0 : 771)
          || command.blendSrcA != (mode.overlay() ? 772 : 1)
          || command.blendDestA != 771)
        throw new IllegalArgumentException("Unsupported clothing blend");
      var params = new HashMap<String, Float>();
      if (command.shaderParams != null)
        for (var p : command.shaderParams) {
          if (p.min != p.max)
            throw new IllegalArgumentException("Random clothing parameter needs upstream sampling");
          if (!Set.of(
                  "R",
                  "G",
                  "B",
                  "HueChange",
                  "intensity",
                  "bloodDark",
                  "maskPaddingRadius",
                  "cutoffMin",
                  "cutoffMax")
              .contains(p.name))
            throw new IllegalArgumentException("Unknown clothing parameter " + p.name);
          params.put(p.name, p.min);
        }
      var defaults = ActorMaterial.Params.defaults(mode);
      var p =
          new ActorMaterial.Params(
              params.getOrDefault("R", 1f),
              params.getOrDefault("G", 1f),
              params.getOrDefault("B", 1f),
              params.getOrDefault("HueChange", 0f),
              params.getOrDefault("intensity", 1f),
              params.getOrDefault("bloodDark", .73f),
              params.getOrDefault("maskPaddingRadius", defaults.padding()),
              params.getOrDefault("cutoffMin", defaults.cutoffMin()),
              params.getOrDefault("cutoffMax", defaults.cutoffMax()));
      Node image = input(command.tex, false),
          mask = mode.masked() ? input(command.mask, true) : null;
      dependencies.add(image);
      if (mask != null) dependencies.add(mask);
      width = Math.max(width, image.pixels != null ? image.pixels.width : image.recipe.width());
      height = Math.max(height, image.pixels != null ? image.pixels.height : image.recipe.height());
      layers.add(
          new ActorMaterial.Layer(
              image.input,
              mask == null ? null : mask.input,
              mode,
              p,
              command.x == -1
                  ? ActorMaterial.Rect.FULL
                  : new ActorMaterial.Rect(command.x, command.y, command.w, command.h)));
    }
    var recipe =
        new ActorMaterial.Recipe(
            new Ref(Kind.TARGET, scope + "material-" + (sequence++), 1), width, height, layers);
    var node = new Node(new ActorMaterial.Input(recipe.target()), null, recipe, dependencies);
    node.plan(); // Validate the whole graph; submission caps are applied by its batch planner.
    return node;
  }
}
