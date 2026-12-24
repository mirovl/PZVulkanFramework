// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import zombie.core.skinnedmodel.model.IsoObjectModelDrawer;
import zombie.core.skinnedmodel.model.Model;
import zombie.core.skinnedmodel.model.ModelMesh;
import zombie.core.skinnedmodel.model.VertexBufferObject;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;
import zombie.debug.DebugOptions;
import zombie.iso.fboRenderChunk.FBORenderChunk;
import zombie.iso.fboRenderChunk.FBORenderChunkManager;

/** Observes the live stock mesh draw while the native chunk camera is active. */
public final class ChunkModelCapture {
  private static final ThreadLocal<Scope> ACTIVE = new ThreadLocal<>();
  private static final String MATH =
      "a4782d91080ce1b59418e0aa89314dde6b8c4db5f7ffa72ae95c8e26d77086fc";
  private static final String HUE_SHIFT =
      "fd531172bb89777a6ceee2ce3f179cbbee06205d0b6204707c88d8dc4b53d708";
  private static final int MAX_SOURCE_LENGTH = 8192;

  // Digests cover the compiled B42.21 sources, including the ShaderUnit header
  // expansions and the actual utility implementations in the fragment stage.
  private enum Stock {
    BASIC(
        "basicEffect",
        "8bbbdbfe08ffd15d54004613dd60235528773a8d038b1a7255e42f7c9490979e",
        "1a1270c9586f37e3bc22d72a3f1010320fcd61b7e57ae582fa9b235070aa6e2a",
        "9d8af32f5a5a0745a862f16932ad68c6dff82144411c021a9c5983e979ab81d5"),
    DOOR(
        "door",
        "24f77da5e88059b49a85a6d303669d633637a60feab6a232e10ddac7c824ee1b",
        "ff7620bd4707c4eb8c89df7e130e12ae41cc071cf09a4a6ad3f8137f560f4fa9",
        "1817432ba76eaff100c8a92353bd9b0b78875b82cd541c335df32d168fa42e35"),
    SKINNED_DOOR(
        "door",
        "298e1329b5c5bc13a23a0060b74aad281975140604db58304a5e5ec47378063a",
        DOOR.fragment,
        DOOR.combinedFragment);
    final String name, vertex, fragment, combinedFragment;

    Stock(String name, String vertex, String fragment, String combinedFragment) {
      this.name = name;
      this.vertex = vertex;
      this.fragment = fragment;
      this.combinedFragment = combinedFragment;
    }
  }

  record Sources(String vertex, List<String> fragments) {}

  private static final class Scope {
    final Scope previous;
    final IsoObjectModelDrawer drawer;
    final FBORenderChunk chunk;
    final int chunkX, chunkY;
    String shader = "";
    String reason;
    int meshCalls;
    Snapshot snapshot;

    Scope(Scope previous, IsoObjectModelDrawer drawer, FBORenderChunk chunk) {
      this.previous = previous;
      this.drawer = drawer;
      this.chunk = chunk;
      this.chunkX = chunk == null || chunk.chunk == null ? -1 : chunk.chunk.wx;
      this.chunkY = chunk == null || chunk.chunk == null ? -1 : chunk.chunk.wy;
    }
  }

  public record Outcome(
      int chunkX, int chunkY, String shader, int meshCalls, Snapshot snapshot, String reason) {}

  // The sampled TextureID identifies the source seen on GL. A later GPU
  // consumer must acquire and pin the corresponding texture revision.
  public static final class Snapshot {
    final ActorCpuAssets.Geometry geometry;
    final WorldSceneState state;
    final TextureID texture;
    final Texture selectedTexture;
    final long textureRevision, textureEpoch;
    final NativeModelTexture sampling;
    final Sources sources;
    final int alphaFunction;
    final float alphaReference, targetDepth, highResDepthMultiplier;
    private final Map<String, float[]> uniforms;

    Snapshot(
        ActorCpuAssets.Geometry geometry,
        WorldSceneState state,
        TextureID texture,
        Texture selectedTexture,
        NativeModelTexture sampling,
        Sources sources,
        Map<String, float[]> uniforms,
        int alphaFunction,
        float alphaReference,
        float targetDepth,
        float highResDepthMultiplier) {
      this.geometry = geometry;
      this.state = state;
      this.texture = texture;
      this.selectedTexture = selectedTexture;
      this.textureRevision = WorldMipAtlas.revision(texture);
      this.textureEpoch = DirectAssetSources.currentEpoch(texture);
      this.sampling = sampling;
      this.sources = sources;
      this.uniforms = Map.copyOf(uniforms);
      this.alphaFunction = alphaFunction;
      this.alphaReference = alphaReference;
      this.targetDepth = targetDepth;
      this.highResDepthMultiplier = highResDepthMultiplier;
    }

    float[] uniform(String name) {
      var values = uniforms.get(name);
      return values == null ? null : values.clone();
    }
  }

  private ChunkModelCapture() {}

  public static void begin(IsoObjectModelDrawer drawer) {
    var previous = ACTIVE.get();
    var chunk = FBORenderChunkManager.instance.renderThreadCurrent;
    if (previous == null && chunk == null) return;
    var scope = new Scope(previous, drawer, chunk);
    if (previous != null) {
      scope.reason = "nested chunk model drawer";
      previous.reason = scope.reason;
    }
    ACTIVE.set(scope);
  }

  public static void observe(ModelMesh mesh, Shader shader) {
    var scope = ACTIVE.get();
    if (scope == null) return;
    scope.meshCalls++;
    if (scope.meshCalls != 1) {
      scope.reason = "multiple mesh draws";
      return;
    }
    if (scope.reason != null) return;
    try {
      scope.shader = shader == null ? "" : shader.getName();
      scope.snapshot = capture(scope, mesh, shader);
    } catch (RuntimeException rejected) {
      scope.reason =
          rejected.getMessage() == null
              ? rejected.getClass().getSimpleName()
              : rejected.getMessage();
    }
  }

  public static Outcome end(Throwable nativeFailure) {
    var scope = ACTIVE.get();
    if (scope == null) return null;
    if (scope.previous == null) ACTIVE.remove();
    else ACTIVE.set(scope.previous);
    String reason =
        nativeFailure == null
            ? scope.reason
            : "native drawer threw " + nativeFailure.getClass().getSimpleName();
    if (reason == null && scope.snapshot == null) reason = "no mesh draw";
    return new Outcome(
        scope.chunkX,
        scope.chunkY,
        scope.shader,
        scope.meshCalls,
        reason == null ? scope.snapshot : null,
        reason);
  }

  private static Snapshot capture(Scope scope, ModelMesh mesh, Shader shader) {
    var chunk = scope.chunk;
    var drawer = scope.drawer;
    require(
        chunk != null
            && chunk == FBORenderChunkManager.instance.renderThreadCurrent
            && (boolean) ItemCpuAssets.field(drawer, "renderToChunkTexture")
            && !(boolean) ItemCpuAssets.field(drawer, "outline"),
        "unexpected chunk model scope");
    var debug = DebugOptions.instance;
    require(
        !debug.debugDrawSkipVboDraw.getValue()
            && !debug.model.render.attachments.getValue()
            && !debug.model.render.axis.getValue(),
        "chunk model debug rendering");
    var model = (Model) ItemCpuAssets.field(drawer, "model");
    require(
        model != null
            && model.mesh == mesh
            && model.effect == shader
            && shader != null
            && shader.isStatic() == model.isStatic
            && !shader.isInstanced(),
        "chunk model mesh or shader identity differs");
    Stock profile =
        switch (shader.getName()) {
          case "basicEffect" -> model.isStatic ? Stock.BASIC : null;
          case "door" -> model.isStatic ? Stock.DOOR : Stock.SKINNED_DOOR;
          default -> null;
        };
    require(profile != null, "unsupported chunk model shader " + shader.getName());
    var geometry = ActorCpuAssets.get(mesh);
    require(
        geometry != null
            && geometry.skinned() != model.isStatic
            && mesh.vb != null
            && mesh.vb.isStatic == model.isStatic,
        "chunk model CPU mesh absent or has different skinning");
    var handle = (VertexBufferObject.Vbo) ItemCpuAssets.field(mesh.vb, "handle");
    require(
        handle != null
            && !handle.faceDataOnly
            && handle.vboId > 0
            && handle.eboId > 0
            && geometry.mesh().vertices == handle.numElements,
        "chunk model CPU mesh does not match live draw");

    requireTarget(chunk);
    var state = new WorldSceneState();
    require(
        state.format == GL_DEPTH_COMPONENT16
            && state.stencil == null
            && state.state.depthTest()
            && state.state.depthWrite()
            && state.state.depthFunc() == GL_LESS
            && !glIsEnabled(GL_DEPTH_CLAMP),
        "chunk model requires D16 and stock depth state");
    int programId = shader.getID();
    require(
        programId > 0 && glGetInteger(GL_CURRENT_PROGRAM) == programId,
        "chunk model shader is inactive");
    var sources = requireStock(programId, profile);
    var uniforms = captureUniforms(programId, geometry.requiredBones());
    float targetDepth = scalar(uniforms, "targetDepth");
    float expectedDepth =
        (float) ItemCpuAssets.field(drawer, "squareDepth")
            - (VertexBufferObject.getDepthValueAt(0, 0, 0) + 1.0f) / 2.0f
            + 0.5f;
    float highRes = scalar(uniforms, "HighResDepthMultiplier");
    require(
        targetDepth == expectedDepth && highRes == (chunk.highRes ? 0.5f : 0.0f),
        "chunk model depth uniforms differ from the native chunk camera");

    var override = (Texture) ItemCpuAssets.field(drawer, "texture");
    var selected = override == null ? model.tex : override;
    var sampling = NativeModelTexture.capture(programId, "Texture");
    var texture = selected == null ? null : selected.getTextureId();
    require(
        texture != null
            && sampling != null
            && sampling.id() == texture.getID()
            && sampling.id() != chunk.tex.getID()
            && sampling.id() != chunk.depth.getID(),
        "chunk model bound texture differs from its selected source");
    boolean alphaTest = glIsEnabled(GL_ALPHA_TEST);
    int alphaFunction = alphaTest ? glGetInteger(GL_ALPHA_TEST_FUNC) : GL_ALWAYS;
    float alphaReference = alphaTest ? glGetFloat(GL_ALPHA_TEST_REF) : 0.0f;
    return new Snapshot(
        geometry,
        state,
        texture,
        selected,
        sampling,
        sources,
        uniforms,
        alphaFunction,
        alphaReference,
        targetDepth,
        highRes);
  }

  private static void requireTarget(FBORenderChunk chunk) {
    var target = chunk.fbo;
    require(
        target != null
            && chunk.tex != null
            && chunk.depth != null
            && target.getTexture() == chunk.tex
            && target.getDepthTexture() == chunk.depth
            && target.getBufferId() > 0
            && glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == target.getBufferId()
            && glGetInteger(GL_DRAW_BUFFER0) == GL_COLOR_ATTACHMENT0
            && glCheckFramebufferStatus(GL_DRAW_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE,
        "chunk model target does not match the bound FBO");
    require(
        attachmentMatches(GL_COLOR_ATTACHMENT0, chunk.tex.getID())
            && attachmentMatches(GL_DEPTH_ATTACHMENT, chunk.depth.getID())
            && glGetFramebufferAttachmentParameteri(
                    GL_DRAW_FRAMEBUFFER,
                    GL_STENCIL_ATTACHMENT,
                    GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE)
                == GL_NONE,
        "chunk model target attachment identity");
  }

  private static boolean attachmentMatches(int point, int id) {
    return id > 0
        && glGetFramebufferAttachmentParameteri(
                GL_DRAW_FRAMEBUFFER, point, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE)
            == GL_TEXTURE
        && glGetFramebufferAttachmentParameteri(
                GL_DRAW_FRAMEBUFFER, point, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME)
            == id
        && glGetFramebufferAttachmentParameteri(
                GL_DRAW_FRAMEBUFFER, point, GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL)
            == 0
        && glGetFramebufferAttachmentParameteri(
                GL_DRAW_FRAMEBUFFER, point, GL_FRAMEBUFFER_ATTACHMENT_LAYERED)
            == GL_FALSE;
  }

  // Freeze live values before the pooled drawer releases the pose. Shader
  // translation can use these values later without stalling the render thread.
  private static Map<String, float[]> captureUniforms(int program, int requiredBones) {
    int active = glGetProgrami(program, GL_ACTIVE_UNIFORMS);
    require(active > 0 && active <= 32, "chunk model uniform budget");
    var uniforms = new LinkedHashMap<String, float[]>();
    try (var stack = MemoryStack.stackPush()) {
      var size = stack.mallocInt(1);
      var type = stack.mallocInt(1);
      var values = stack.mallocFloat(16);
      for (int i = 0; i < active; i++) {
        String name = glGetActiveUniform(program, i, 128, size, type);
        if (type.get(0) == GL_SAMPLER_2D) {
          require(
              name.equals("Texture") && size.get(0) == 1, "unexpected chunk model sampler " + name);
          continue;
        }
        int components =
            switch (type.get(0)) {
              case GL_FLOAT -> 1;
              case GL_FLOAT_VEC2 -> 2;
              case GL_FLOAT_VEC3 -> 3;
              case GL_FLOAT_VEC4 -> 4;
              case GL_FLOAT_MAT4 -> 16;
              default ->
                  throw new IllegalArgumentException("unexpected chunk model uniform type " + name);
            };
        if (name.equals("MatrixPalette[0]")) {
          require(
              components == 16 && requiredBones > 0 && requiredBones <= size.get(0),
              "chunk model palette does not cover mesh");
          for (int bone = 0; bone < requiredBones; bone++) {
            String element = "MatrixPalette[" + bone + "]";
            uniforms.put(element, readUniform(program, element, values, components));
          }
        } else {
          require(
              size.get(0) == 1 && !name.endsWith("]"),
              "unexpected chunk model uniform array " + name);
          uniforms.put(name, readUniform(program, name, values, components));
        }
      }
    }
    require(
        requiredBones == 0 || uniforms.containsKey("MatrixPalette[0]"),
        "chunk model pose is absent");
    require(uniforms.containsKey("ModelViewProjection"), "chunk model camera uniform absent");
    // The game uploads this uniform in VBO.BeginDraw, after the mesh hook.
    var camera = new Matrix4f();
    VertexBufferObject.getModelViewProjection(camera);
    var matrix = camera.get(new float[16]);
    for (float value : matrix) require(Float.isFinite(value), "nonfinite chunk model camera");
    uniforms.put("ModelViewProjection", matrix);
    return uniforms;
  }

  private static float[] readUniform(
      int program, String name, java.nio.FloatBuffer scratch, int count) {
    int location = glGetUniformLocation(program, name);
    require(location >= 0, "chunk model uniform location absent " + name);
    glGetUniformfv(program, location, scratch);
    var values = new float[count];
    for (int i = 0; i < count; i++) {
      values[i] = scratch.get(i);
      require(Float.isFinite(values[i]), "nonfinite chunk model uniform " + name);
    }
    return values;
  }

  private static float scalar(Map<String, float[]> uniforms, String name) {
    var values = uniforms.get(name);
    require(values != null && values.length == 1, "missing chunk model uniform " + name);
    return values[0];
  }

  private static Sources requireStock(int program, Stock profile) {
    require(glGetProgrami(program, GL_LINK_STATUS) == GL_TRUE, "chunk model program is not linked");
    int count = glGetProgrami(program, GL_ATTACHED_SHADERS);
    require(count == 2 || count == 4, "unexpected chunk model shader count " + count);
    try (var stack = MemoryStack.stackPush()) {
      var actual = stack.mallocInt(1);
      var attached = stack.mallocInt(count);
      glGetAttachedShaders(program, actual, attached);
      require(actual.get(0) == count, "chunk model shader attachments changed");
      String vertex = null;
      var fragmentSources = new ArrayList<String>();
      var fragments = new HashSet<String>();
      for (int i = 0; i < count; i++) {
        int shader = attached.get(i);
        int length = glGetShaderi(shader, GL_SHADER_SOURCE_LENGTH);
        require(
            length > 1
                && length <= MAX_SOURCE_LENGTH
                && glGetShaderi(shader, GL_COMPILE_STATUS) == GL_TRUE,
            "chunk model shader source is absent, oversized or uncompiled");
        int type = glGetShaderi(shader, GL_SHADER_TYPE);
        String source = glGetShaderSource(shader, length);
        String hash = digest(source);
        if (type == GL_VERTEX_SHADER) {
          require(
              vertex == null && hash.equals(profile.vertex),
              "chunk model stock vertex mismatch " + hash);
          vertex = source;
        } else {
          require(
              type == GL_FRAGMENT_SHADER && fragments.add(hash),
              "chunk model fragment stage mismatch");
          fragmentSources.add(source);
        }
      }
      Set<String> expected =
          count == 2 ? Set.of(profile.combinedFragment) : Set.of(profile.fragment, MATH, HUE_SHIFT);
      require(
          vertex != null && fragments.equals(expected),
          "chunk model stock fragment mismatch " + fragments);
      return new Sources(vertex, List.copyOf(fragmentSources));
    }
  }

  private static String digest(String source) {
    var canonical = new StringBuilder(source.length());
    source.lines().forEach(line -> canonical.append(line.trim()).append('\n'));
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }

  private static void require(boolean valid, String reason) {
    if (!valid) throw new IllegalArgumentException(reason);
  }
}
