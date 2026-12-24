// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.nio.*;
import java.util.*;
import zombie.core.opengl.*;
import zombie.core.skinnedmodel.model.*;
import zombie.core.textures.*;

/** Copies renderRun CPU indices/vertices before the game clears them. Skips no unsupported run. */
public final class OwnedVboScene {
  static long accepted,
      rejected,
      triangles,
      trees,
      outlines,
      bodies,
      fog,
      nonpackedDraws,
      nonpackedSourceUses;
  static final Map<String, Long> reasons = new LinkedHashMap<>();

  static boolean enabled() {
    return OwnedWorldSession.enabled() && Boolean.getBoolean("pz.vulkan.worldConsumers");
  }

  static boolean reject(String s) {
    rejected++;
    if (reasons.size() < 24 || reasons.containsKey(s)) reasons.merge(s, 1L, Long::sum);
    ActorBatchSession.boundary("VBO rejected");
    return false;
  }

  public static boolean draw(VBORenderer renderer, Object run) {
    if (!enabled() || OwnedWorldSession.busy) return false;
    try {
      int count = (int) ItemCpuAssets.field(run, "vertexCount");
      if (count == 0) return true;
      var format = (VertexBufferObject.VertexFormat) ItemCpuAssets.field(run, "format");
      int mode = (int) ItemCpuAssets.field(run, "mode");
      if (mode != GL_TRIANGLES && mode != GL_QUADS)
        throw new IllegalArgumentException("VBO mode " + mode);
      var shader = (ShaderProgram) ItemCpuAssets.field(run, "shaderProgram");
      String name = shader == null ? "none" : shader.getName();
      if (!Set.of(
              "vboRenderer_PositionColor",
              "vboRenderer_PositionColorUV",
              "vboRenderer_PositionColorUVDepth",
              "skybox",
              "skybox_hires",
              "vboRenderer_Tree",
              "vboRenderer_SpriteOutline",
              "DeadBodyAtlas",
              "fog")
          .contains(name)) throw new IllegalArgumentException("VBO shader " + name);
      boolean fogPass = name.equals("fog");
      if (fogPass && (!OwnedFogScene.enabled() || !OwnedFogScene.active()))
        throw new IllegalArgumentException("Fog outside owned drawer scope");
      boolean body = name.equals("DeadBodyAtlas");
      if (body && !OwnedBodyAtlas.enabled())
        throw new IllegalArgumentException("DeadBody atlas disabled");
      if ((name.equals("vboRenderer_Tree") || name.equals("vboRenderer_SpriteOutline"))
          && !Boolean.getBoolean("pz.vulkan.worldContours"))
        throw new IllegalArgumentException("World contours disabled");
      var source = (ByteBuffer) ItemCpuAssets.field(renderer, "elements");
      var indices = (ByteBuffer) ItemCpuAssets.field(renderer, "indices");
      int first = (int) ItemCpuAssets.field(run, "startIndex");
      var snapshot = decode(source, indices, first, count, mode, format);
      if (name.startsWith("skybox")) return WorldSky.draw(snapshot, shader);
      var state = new WorldSceneState();
      if (state.sw == 0 || state.sh == 0) return true;
      var program = WorldPrograms.get(shader.getShaderID(), true);
      if (body) requireBodySamplers(program.samplers);
      if (fogPass && !program.samplers.equals(List.of("NoiseTexture")))
        throw new IllegalArgumentException("Fog requires exactly NoiseTexture");
      var material = new SceneFrame.Material();
      program.capture(shader.getShaderID(), material, false);
      material.nativeTextures = new Object[program.samplers.size()];
      try (var frame = new SceneFrame(state.w, state.h, snapshot)) {
        var tid = (TextureID) ItemCpuAssets.field(run, "textureId");
        for (int i = 0; i < program.samplers.size(); i++) {
          String sampler = program.samplers.get(i);
          var shape =
              body && sampler.equals("DEPTH")
                  ? OwnedBodyAtlas.captureDepth(shader.getShaderID(), sampler)
                  : NativeModelTexture.capture(shader.getShaderID(), sampler);
          if (shape == null)
            throw new IllegalArgumentException("VBO inactive texture sampler " + sampler);
          TextureID sourceId =
              fogPass
                  ? OwnedFogScene.texture()
                  : body || tid == null ? WorldSources.find(shape.id()) : tid;
          if (sourceId != null && sourceId.getID() != shape.id())
            throw new IllegalArgumentException("VBO sampler source identity " + sampler);
          if (fogPass) OwnedFogScene.sourceFormat(shader.getShaderID());
          var image = WorldSources.image(sourceId, shape);
          Object key = image.key();
          material.nativeTextures[i] = key;
          frame.textures.put(key, image);
        }
        if (body) validateBodySources(program, material, frame);
        Object key =
            material.nativeTextures.length == 0
                ? null
                : material.nativeTextures[body ? program.samplers.indexOf("DIFFUSE") : 0];
        frame.draws.add(
            new SceneFrame.Draw(
                0,
                snapshot.remaining() / 64,
                key,
                state.state,
                material,
                state.cull,
                state.front,
                state.stencil));
        int nonpacked = nonpackedUses(frame);
        boolean result = state.submit(frame, "vbo");
        if (result) {
          accepted++;
          if (nonpacked > 0) {
            nonpackedDraws++;
            nonpackedSourceUses += nonpacked;
          }
          if (name.equals("vboRenderer_Tree")) trees++;
          if (name.equals("vboRenderer_SpriteOutline")) outlines++;
          if (body) bodies++;
          if (fogPass) fog++;
          triangles += snapshot.remaining() / 192;
        }
        return result;
      }
    } catch (IllegalArgumentException | UnsupportedOperationException e) {
      if (WorldSky.committed) {
        WorldSky.failed = true;
        throw new IllegalStateException("Sky failure after submission", e);
      }
      return reject(e.getMessage());
    } catch (Exception e) {
      if (WorldSky.committed) WorldSky.failed = true;
      throw new IllegalStateException("VBO source capture failed before admission", e);
    }
  }

  static int nonpackedUses(SceneFrame frame) {
    var seen = Collections.newSetFromMap(new IdentityHashMap<ChunkAssets.Asset, Boolean>());
    for (var image : frame.textures.values())
      if (image instanceof ActorSceneImage source
          && source.atlas != null
          && source.atlas.directNonpacked) seen.add(source.atlas);
    return seen.size();
  }

  static void requireBodySamplers(List<String> samplers) {
    if (samplers.size() != 2 || !new HashSet<>(samplers).equals(Set.of("DIFFUSE", "DEPTH")))
      throw new IllegalArgumentException("DeadBody atlas requires exactly DIFFUSE and DEPTH");
  }

  static void validateBodySources(
      NativeModelProgram program, SceneFrame.Material material, SceneFrame frame) {
    requireBodySamplers(program.samplers);
    if (material.nativeTextures == null || material.nativeTextures.length != 2)
      throw new IllegalArgumentException("DeadBody atlas sampler snapshot");
    var color = frame.textures.get(material.nativeTextures[program.samplers.indexOf("DIFFUSE")]);
    var depth = frame.textures.get(material.nativeTextures[program.samplers.indexOf("DEPTH")]);
    if (!(color instanceof ActorSceneImage diffuse)
        || !(depth instanceof ActorSceneImage z)
        || diffuse.body == null
        || z.body != diffuse.body
        || diffuse.depthPlane
        || !z.depthPlane
        || diffuse.generation != z.generation
        || diffuse.contentVersion != z.contentVersion
        || diffuse.view == z.view)
      throw new IllegalArgumentException("DeadBody atlas color/depth owner mismatch");
    diffuse.valid();
    z.valid();
  }

  static ByteBuffer decode(
      ByteBuffer source,
      ByteBuffer indices,
      int first,
      int count,
      int mode,
      VertexBufferObject.VertexFormat format) {
    int unit = mode == GL_QUADS ? 4 : mode == GL_TRIANGLES ? 3 : 0;
    if (unit == 0
        || count <= 0
        || count % unit != 0
        || first < 0
        || (long) (first + count) * 2 > indices.limit())
      throw new IllegalArgumentException("VBO index shape");
    int vertices = mode == GL_QUADS ? Math.multiplyExact(count / 4, 6) : count;
    if ((long) vertices * 64 > 16 * 1024 * 1024)
      throw new IllegalArgumentException("VBO byte budget");
    int p = format.indexOf(VertexBufferObject.VertexType.VertexArray),
        c = format.indexOf(VertexBufferObject.VertexType.ColorArray),
        uv = format.indexOf(VertexBufferObject.VertexType.TextureCoordArray),
        depth = format.indexOf(VertexBufferObject.VertexType.Depth);
    if (p < 0 || c < 0) throw new IllegalArgumentException("VBO input format");
    var input = source.duplicate().order(ByteOrder.nativeOrder());
    var ind = indices.duplicate().order(ByteOrder.nativeOrder());
    var out = ByteBuffer.allocate(vertices * 64).order(ByteOrder.nativeOrder());
    int[] corners = unit == 4 ? new int[] {0, 1, 3, 1, 2, 3} : new int[] {0, 1, 2};
    for (int at = 0; at < count; at += unit)
      for (int corner : corners) {
        int index = Short.toUnsignedInt(ind.getShort((first + at + corner) * 2));
        int offset = Math.multiplyExact(index, format.getStride());
        if ((long) offset + format.getStride() > source.limit())
          throw new IllegalArgumentException("VBO vertex outside snapshot");
        for (int k = 0; k < 3; k++)
          out.putFloat(input.getFloat(offset + format.getElement(p).byteOffset + k * 4));
        out.putFloat(depth < 0 ? 0 : input.getFloat(offset + format.getElement(depth).byteOffset))
            .putFloat(0)
            .putFloat(0);
        for (int k = 0; k < 2; k++)
          out.putFloat(
              uv < 0 ? 0 : input.getFloat(offset + format.getElement(uv).byteOffset + k * 4));
        for (int k = 0; k < 4; k++)
          out.putFloat(input.getFloat(offset + format.getElement(c).byteOffset + k * 4));
        for (int k = 0; k < 4; k++) out.putFloat(0);
      }
    return out.flip();
  }

  static String stats() {
    return "vboDraws="
        + accepted
        + " treeOwned="
        + trees
        + " spriteOutlineOwned="
        + outlines
        + " deadBodyOwned="
        + bodies
        + " fogOwned="
        + fog
        + " nonpackedAssetDraws="
        + nonpackedDraws
        + " nonpackedAssetSourceUses="
        + nonpackedSourceUses
        + " vboTriangles="
        + triangles
        + " vboRejected="
        + rejected
        + " vboReasons="
        + reasons;
  }
}
