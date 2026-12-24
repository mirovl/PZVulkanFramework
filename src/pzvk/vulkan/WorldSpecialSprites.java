// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.util.*;
import java.util.regex.*;
import zombie.core.textures.*;

/** Exact stock RingBuffer families with captured sources or complete original GPU mip chains. */
final class WorldSpecialSprites {
  static final String TREE_TEXTURE = "_pzWorldSpecialTexture";

  record Family(String name, int extraUvMask, List<String> nativeSamplers) {
    List<String> compiledSamplers() {
      return nativeSamplers.stream().map(n -> name.equals("tree") ? TREE_TEXTURE : n).toList();
    }

    int unit(String compiled) {
      int unit = compiledSamplers().indexOf(compiled);
      if (unit < 0) throw new IllegalArgumentException("Special sprite sampler " + compiled);
      return unit;
    }

    String nativeSampler(String compiled) {
      return nativeSamplers.get(unit(compiled));
    }
  }

  private static final Map<String, Family> families =
      Map.of(
          "tileWithDepth", new Family("tileWithDepth", 1, List.of("DIFFUSE", "DEPTH")),
          "opaqueWithDepth", new Family("opaqueWithDepth", 1, List.of("DIFFUSE", "DEPTH")),
          "seamFix2", new Family("seamFix2", 3, List.of("DIFFUSE", "DEPTH", "MASK")),
          "CutawayAttached", new Family("CutawayAttached", 3, List.of("DIFFUSE", "DEPTH", "MASK")),
          "floorTile", new Family("floorTile", 0, List.of("Texture")),
          "tree", new Family("tree", 0, List.of("texture")));
  static final Map<String, Long> accepted = new LinkedHashMap<>(),
      rejections = new LinkedHashMap<>();
  static long sharedSourceUses,
      sharedDraws,
      avoidedFallbackImports,
      directSourceUses,
      directDraws,
      rehydratedSourceUses,
      rehydratedDraws,
      typedR8Draws,
      typedR8SourceUses;

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.worldSpecialSprites");
  }

  static Family family(String name) {
    return name == null ? null : families.get(name);
  }

  static void requireSamplers(Family family, List<String> names, List<String> types) {
    if (family == null
        || names.size() != family.nativeSamplers.size()
        || new HashSet<>(names).size() != names.size()
        || !new HashSet<>(names).equals(new HashSet<>(family.compiledSamplers()))
        || types.size() != names.size()
        || types.stream().anyMatch(t -> !t.equals("sampler2D")))
      throw new IllegalArgumentException(
          "Special sprite sampler contract " + (family == null ? "unknown" : family.name));
  }

  /**
   * Return the run slot for this sampler after validating the actual native uniform unit.
   * Declaration order does not determine texture identity.
   */
  static int unit(Family family, String sampler, int nativeUnit) {
    int unit = family.unit(sampler);
    if (nativeUnit != unit)
      throw new IllegalArgumentException(
          "Special sprite sampler unit " + family.nativeSampler(sampler));
    return unit;
  }

  static int sources(
      Family family,
      NativeModelProgram program,
      int nativeProgram,
      Object run,
      SceneFrame frame,
      SceneFrame.Material material)
      throws Exception {
    requireSamplers(family, program.samplers, program.samplerTypes);
    int count = program.samplers.size();
    var owners = new TextureID[count];
    var shapes = new NativeModelTexture[count];
    var redSources = new boolean[count];
    // Establish every source before admitting GPU work. Depth availability is
    // checked first: a missing native R8 snapshot must not churn packed atlases.
    for (int phase = 0; phase < 2; phase++)
      for (int i = 0; i < count; i++) {
        String sampler = program.samplers.get(i), nativeName = family.nativeSampler(sampler);
        if (nativeName.equals("DEPTH") != (phase == 0)) continue;
        int location = glGetUniformLocation(nativeProgram, nativeName);
        if (location < 0)
          throw new IllegalArgumentException("Special sprite inactive sampler " + nativeName);
        int unit = unit(family, sampler, glGetUniformi(nativeProgram, location));
        var texture = (Texture) ItemCpuAssets.field(run, "texture" + unit);
        TextureID textureId = texture == null ? null : texture.getTextureId();
        if (textureId == null || textureId.getID() <= 0)
          throw new IllegalArgumentException("Special sprite unready source " + nativeName);
        var red =
            nativeName.equals("DEPTH")
                ? WorldSpriteDepth.shapeForConsumer(nativeProgram, nativeName, textureId)
                : null;
        var shape = red != null ? red : NativeModelTexture.capture(nativeProgram, nativeName);
        if (shape == null || shape.id() != textureId.getID())
          throw new IllegalArgumentException("Special sprite source identity " + nativeName);
        owners[i] = textureId;
        shapes[i] = shape;
        redSources[i] = red != null;
      }
    var fallbackReady = new boolean[count];
    for (int i = 0; i < count; i++)
      if (!redSources[i]) fallbackReady[i] = WorldMipAtlas.ready(owners[i], shapes[i]);
    var prepared = new ActorSceneImage[count];
    for (int i = 0; i < count; i++) {
      var image =
          redSources[i]
              ? WorldSpriteDepth.image(owners[i], shapes[i])
              : WorldAtlas.prepareShared(owners[i], shapes[i]);
      if (image == null && !redSources[i]) image = WorldMipAtlas.image(owners[i], shapes[i]);
      if (image == null) image = WorldSources.image(owners[i], shapes[i]);
      prepared[i] = image;
    }
    for (int i = 0; i < count; i++)
      if (!redSources[i]) WorldMipAtlas.retireShared(owners[i], shapes[i]);
    var current = currentSources(owners, shapes, redSources, prepared);
    // No admissions after selection and before immediate packet submission/pins.
    var keys = new Object[count];
    var textures = new LinkedHashMap<Object, ActorSceneImage>();
    var avoided = Collections.newSetFromMap(new IdentityHashMap<TextureID, Boolean>());
    for (int i = 0; i < count; i++) {
      keys[i] = current[i].key();
      textures.put(keys[i], current[i]);
      if (!fallbackReady[i]
          && current[i].atlas != null
          && current[i].levels > 1
          && prepared[i].atlas == current[i].atlas) avoided.add(owners[i]);
    }
    frame.textures.putAll(textures);
    material.nativeTextures = keys;
    return avoided.size();
  }

  static ActorSceneImage[] currentSources(
      TextureID[] owners,
      NativeModelTexture[] shapes,
      boolean[] redSources,
      ActorSceneImage[] prepared) {
    if (owners.length != shapes.length
        || owners.length != redSources.length
        || owners.length != prepared.length)
      throw new IllegalArgumentException("Special sprite source set contract");
    var current = new ActorSceneImage[owners.length];
    for (int i = 0; i < current.length; i++) {
      if (owners[i] == null
          || shapes[i] == null
          || owners[i].getID() <= 0
          || owners[i].getID() != shapes[i].id()
          || shapes[i].array()
          || shapes[i].layers() != 1)
        throw new IllegalArgumentException(
            "Special sprite source identity changed before publication");
      ActorSceneImage image;
      if (redSources[i]) {
        image = WorldSpriteDepth.readyImage(owners[i], shapes[i]);
        if (image == null)
          throw new IllegalArgumentException("Special sprite R8 source evicted before publication");
      } else if (WorldMipAtlas.known(owners[i], shapes[i])
          || shapes[i].levels() > 1 && prepared[i] != null && prepared[i].originalMip != null) {
        if (!owners[i].isReady())
          throw new IllegalArgumentException(
              "Special sprite source identity changed before publication");
        image = WorldAtlas.readyShared(owners[i], shapes[i]);
        if (image == null) image = WorldMipAtlas.readyImage(owners[i], shapes[i]);
        if (image == null)
          throw new IllegalArgumentException(
              "Special sprite packed source evicted before publication");
      } else {
        image = prepared[i];
        if (image != null && image.atlas != null)
          image = WorldAtlas.readyBase(owners[i], shapes[i]);
        if (image == null)
          throw new IllegalArgumentException("Special sprite source evicted before publication");
      }
      image.valid();
      current[i] = image;
    }
    return current;
  }

  private static final Pattern ATTRIBUTE =
      Pattern.compile(
          "(?m)(?:layout\\s*\\([^)]*\\)\\s*)?\\b(?:in|attribute)\\s+(\\w+)\\s+(\\w+)\\s*;");

  /**
   * Keep three independent native UV streams in the existing 64-byte scene ABI. Packed RGBA
   * occupies boneWeights; UV2/UV3 occupy boneIndices.xy/zw.
   */
  static String vertex(String source, Family family) {
    if (family == null)
      throw new IllegalArgumentException("Unknown special sprite attribute family");
    var attributes = new LinkedHashMap<String, String>();
    var match = ATTRIBUTE.matcher(source);
    while (match.find())
      if (attributes.put(match.group(2), match.group(1)) != null)
        throw new IllegalArgumentException("Duplicate special sprite attribute");
    var expected = new LinkedHashMap<String, String>();
    if (family.name.equals("tree")) {
      expected.put("aPosition", "vec2");
      expected.put("aUV", "vec2");
      expected.put("aColor", "vec4");
    } else {
      expected.put("vPos", "vec2");
      expected.put("vUV", "vec2");
      expected.put("vCol", "vec4");
      if ((family.extraUvMask & 1) != 0) expected.put("vUV2", "vec2");
      if ((family.extraUvMask & 2) != 0) expected.put("vUV3", "vec2");
    }
    if (!attributes.equals(expected))
      throw new IllegalArgumentException(
          "Special sprite attribute family " + family.name + " " + attributes);
    return vertex(source);
  }

  static String vertex(String source) {
    var attributes = new LinkedHashMap<String, String>();
    var match = ATTRIBUTE.matcher(source);
    while (match.find())
      if (attributes.put(match.group(2), match.group(1)) != null)
        throw new IllegalArgumentException("Duplicate special sprite attribute");
    boolean tree = attributes.containsKey("aPosition");
    var expected = new LinkedHashMap<String, String>();
    if (tree) {
      expected.put("aPosition", "vec2");
      expected.put("aUV", "vec2");
      expected.put("aColor", "vec4");
    } else {
      expected.put("vPos", "vec2");
      expected.put("vUV", "vec2");
      expected.put("vCol", "vec4");
      if (attributes.containsKey("vUV2")) expected.put("vUV2", "vec2");
      if (attributes.containsKey("vUV3")) expected.put("vUV3", "vec2");
    }
    if (!attributes.equals(expected)
        || attributes.containsKey("vUV3") && !attributes.containsKey("vUV2"))
      throw new IllegalArgumentException("Special sprite attribute contract " + attributes);
    if (tree)
      return source
          .replaceAll("\\baPosition\\b", "vertex")
          .replaceAll("\\baUV\\b", "uv")
          .replaceAll("\\baColor\\b", "boneWeights");
    boolean extras = attributes.containsKey("vUV2");
    if (extras) {
      source =
          source.replaceAll(
              "(?m)(?:layout\\s*\\([^)]*\\)\\s*)?\\b(?:in|attribute)\\s+vec2\\s+vUV[23]\\s*;", "");
      source = "in vec4 boneIndices;\n" + source;
      source =
          source
              .replaceAll("\\bvUV2\\b", "boneIndices.xy")
              .replaceAll("\\bvUV3\\b", "boneIndices.zw");
    }
    return WorldPrograms.spriteVertex(source);
  }

  /**
   * The stock tree uses `texture` as both a sampler name and a function parameter. Keep an explicit
   * native-name alias while avoiding collision with modern texture().
   */
  static String fragment(String source) {
    if (source.matches("(?s).*\\b(?:varying|in)\\s+vec3\\s+vertNormal\\s*;.*"))
      source = WorldWaterShader.deadNormal(source);
    if (source.matches("(?s).*\\buniform\\s+sampler2D\\s+texture\\s*;.*"))
      return source.replaceAll("\\btexture\\b", TREE_TEXTURE);
    return source;
  }

  static void admitted(Family family) {
    accepted.merge(family.name, 1L, Long::sum);
  }

  static void admitted(Family family, SceneFrame frame, int avoided) {
    admitted(family);
    int uses = 0, direct = 0, rehydrated = 0, typed = 0;
    for (var draw : frame.draws)
      for (Object key : draw.material().nativeTextures) {
        var source = (ActorSceneImage) frame.textures.get(key);
        if (source.atlas != null && source.atlas.mipStamp != null && source.levels > 1) uses++;
        if (source.atlas != null && source.atlas.directEpoch != 0) direct++;
        if (source.atlas != null && source.atlas.directRehydrated) rehydrated++;
        if (source.atlas != null
            && source.atlas.r8Version > 0
            && source.atlas.format == org.lwjgl.vulkan.VK10.VK_FORMAT_R8_UNORM) typed++;
      }
    if (uses > 0) {
      sharedDraws++;
      sharedSourceUses += uses;
      avoidedFallbackImports += avoided;
    }
    if (direct > 0) {
      directDraws++;
      directSourceUses += direct;
    }
    if (rehydrated > 0) {
      rehydratedDraws++;
      rehydratedSourceUses += rehydrated;
    }
    if (typed > 0) {
      typedR8Draws++;
      typedR8SourceUses += typed;
    }
  }

  static void rejected(String shader, int framebuffer, String why) {
    if (!enabled() || family(shader) == null) return;
    String category =
        why != null && why.startsWith("CPU source absent: @pack@/")
            ? "CPU packed source absent"
            : why;
    String key = "shader=" + shader + " reason=" + category;
    if (rejections.containsKey(key)) {
      rejections.merge(key, 1L, Long::sum);
      return;
    }
    if (rejections.size() < 32) {
      rejections.put(key, 1L);
      System.out.println(
          "WORLD SPRITE REJECT " + key + " firstFbo=" + framebuffer + " detail=" + why);
    }
  }

  static String stats() {
    return "spriteSpecialDraws="
        + accepted.values().stream().mapToLong(Long::longValue).sum()
        + " spriteSpecialFamilies="
        + accepted
        + " spriteSpecialRejects="
        + rejections
        + " sharedMipDraws="
        + sharedDraws
        + " sharedMipSourceUses="
        + sharedSourceUses
        + " sharedMipAvoidedFallbackImports="
        + avoidedFallbackImports
        + " directAssetDraws="
        + directDraws
        + " directAssetSourceUses="
        + directSourceUses
        + " rehydratedAssetDraws="
        + rehydratedDraws
        + " rehydratedAssetSourceUses="
        + rehydratedSourceUses
        + " typedR8Draws="
        + typedR8Draws
        + " typedR8SourceUses="
        + typedR8SourceUses;
  }
}
