// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.GL_ALWAYS;
import static org.lwjgl.opengl.GL11.GL_LESS;
import static org.lwjgl.opengl.GL11.GL_NEVER;
import static org.lwjgl.opengl.GL14.GL_DEPTH_COMPONENT16;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader;
import static org.lwjgl.util.shaderc.Shaderc.shaderc_vertex_shader;
import static org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;
import zombie.core.textures.TextureID;

/** Prepares stock chunk-model snapshots for the resident RGBA8/D16 pass. */
final class ChunkModelReplay {
  private static final int MAX_PROGRAMS = 6;
  private static final int MAX_DRAWS = 128;
  // The native material ABI reserves 4096 bytes. The stock door with 60
  // matrices needs 4192, so admit only poses whose weighted indices fit.
  private static final int MAX_DOOR_BONES = 58;
  private static final Pattern DOOR_PALETTE =
      Pattern.compile("\\buniform\\s+mat4\\s+MatrixPalette\\s*\\[\\s*60\\s*]\\s*;");
  private static final int CLIP = 4096 / Float.BYTES;
  private static final int ALPHA = 4112 / Float.BYTES;
  private static final Map<ChunkModelCapture.Sources, CompletableFuture<NativeModelProgram>>
      PROGRAMS = new HashMap<>();
  private static final java.util.concurrent.Executor COMPILER =
      Executors.newSingleThreadExecutor(
          task -> {
            var thread = new Thread(task, "PZ chunk model shaders");
            thread.setDaemon(true);
            return thread;
          });

  record Draw(int tileOffset, ChunkModelCapture.Snapshot snapshot) {
    Draw {
      if (tileOffset < 0) throw new IllegalArgumentException("Negative model tile offset");
      Objects.requireNonNull(snapshot);
    }
  }

  record TextureRequest(
      TextureID owner, NativeModelTexture sampling, ChunkAssets.Stamp stamp, long epoch) {
    boolean current() {
      return owner.isReady()
          && owner.getID() == stamp.glId()
          && WorldMipAtlas.revision(owner) == stamp.revision()
          && DirectAssetSources.currentEpoch(owner) == epoch;
    }
  }

  private ChunkModelReplay() {}

  static TextureRequest texture(ChunkModelCapture.Snapshot snapshot) {
    var shape = snapshot.sampling;
    if (shape.array()
        || shape.layers() != 1
        || shape.levels() < 1
        || snapshot.selectedTexture == null
        || snapshot.selectedTexture.getTextureId() != snapshot.texture
        || new PzUiAdapter.Source(snapshot.selectedTexture).dynamic()) {
      throw new UnsupportedOperationException("Unsupported chunk model texture");
    }
    return new TextureRequest(
        snapshot.texture,
        shape,
        new ChunkAssets.Stamp(
            shape.width(),
            shape.height(),
            shape.magLinear(),
            shape.repeat(),
            snapshot.textureRevision,
            shape.id()),
        snapshot.textureEpoch);
  }

  static boolean ready(ChunkModelCapture.Snapshot snapshot) {
    if (snapshot.geometry.requiredBones() > MAX_DOOR_BONES) {
      throw new UnsupportedOperationException("Chunk model matrix palette exceeds material budget");
    }
    return compiled(snapshot.sources) != null;
  }

  private static NativeModelProgram compiled(ChunkModelCapture.Sources sources) {
    CompletableFuture<NativeModelProgram> job;
    // The attachment order is irrelevant. Keep one job per exact set of units.
    var key =
        new ChunkModelCapture.Sources(
            sources.vertex(), sources.fragments().stream().sorted().toList());
    synchronized (PROGRAMS) {
      job = PROGRAMS.get(key);
      if (job == null) {
        if (PROGRAMS.size() >= MAX_PROGRAMS) {
          throw new UnsupportedOperationException("Chunk model shader count budget");
        }
        job = CompletableFuture.supplyAsync(() -> translate(sources), COMPILER);
        PROGRAMS.put(key, job);
      }
    }
    try {
      return job.getNow(null);
    } catch (CompletionException error) {
      throw new UnsupportedOperationException(
          "Chunk model shader translation: " + error.getCause().getMessage(), error.getCause());
    }
  }

  private static NativeModelProgram translate(ChunkModelCapture.Sources sources) {
    String vertex = NativeModelProgram.units(List.of(sources.vertex()), shaderc_vertex_shader);
    var palette = DOOR_PALETTE.matcher(vertex);
    if (palette.find())
      vertex = palette.replaceFirst("uniform mat4 MatrixPalette[" + MAX_DOOR_BONES + "];");
    String fragment = NativeModelProgram.units(sources.fragments(), shaderc_fragment_shader);
    var program = WorldPrograms.compile(vertex, fragment);
    if (!program.samplers.equals(List.of("Texture"))) {
      throw new UnsupportedOperationException("Unexpected chunk model samplers");
    }
    return program;
  }

  static List<ResidentChunkGpu.ModelSpan> spans(List<Draw> draws) {
    var spans = new ArrayList<ResidentChunkGpu.ModelSpan>();
    for (int first = 0; first < draws.size(); ) {
      int offset = draws.get(first).tileOffset();
      if (!spans.isEmpty() && offset < spans.get(spans.size() - 1).tileOffset()) {
        throw new IllegalArgumentException("Chunk model draw order");
      }
      int end = first + 1;
      while (end < draws.size() && draws.get(end).tileOffset() == offset) end++;
      spans.add(new ResidentChunkGpu.ModelSpan(offset, first, end));
      first = end;
    }
    return List.copyOf(spans);
  }

  /**
   * Returns null while a shader is compiling. The caller keeps the lease through the raster fence.
   */
  static SceneFrame prepare(TileFrame tiles, List<Draw> draws, ChunkAssets.Lease lease) {
    if (draws.isEmpty() || draws.size() > MAX_DRAWS || lease == null || lease.closed) {
      throw new IllegalArgumentException("Chunk model frame/lease budget");
    }
    var white = lease.pinned.get(null);
    if (white == null || white.image == null)
      throw new IllegalArgumentException("Chunk model lease owner");

    int lastOffset = -1;
    long bytes = 0;
    boolean pending = false;
    var programs = new ArrayList<NativeModelProgram>(draws.size());
    for (var draw : draws) {
      var snapshot = draw.snapshot();
      if (draw.tileOffset() < lastOffset || draw.tileOffset() > tiles.draws.size()) {
        throw new IllegalArgumentException("Chunk model draw order");
      }
      requireTarget(tiles, snapshot.state);
      bytes += snapshot.geometry.mesh().bytes();
      if (bytes > ActorBatchPacket.MAX_BYTES)
        throw new IllegalArgumentException("Chunk model geometry budget");
      lastOffset = draw.tileOffset();
      var program = compiled(snapshot.sources);
      programs.add(program);
      pending |= program == null;
    }
    if (pending) return null;

    var frame = new SceneFrame(tiles.width, tiles.height, (int) (bytes / SceneFrame.STRIDE));
    try {
      for (int i = 0; i < draws.size(); i++) {
        var snapshot = draws.get(i).snapshot();
        var request = texture(snapshot);
        var asset = lease.modelAsset(request.owner());
        if (asset == null
            || asset.image == null
            || asset.image.context != white.image.context
            || asset.key != request.owner()
            || asset.refs <= 0
            || asset.format != VK_FORMAT_R8G8B8A8_UNORM
            || asset.stamp.revision() != request.stamp().revision()
            || !asset.currentSource()
            || !request.current()
            || (request.sampling().levels() > 1
                && !ChunkMipSource.covers(request.owner(), request.sampling(), asset.mipStamp))) {
          throw new UnsupportedOperationException(
              "Chunk model texture is not pinned at its captured revision");
        }
        var image = new ActorSceneImage(asset, request.sampling());
        Object key = image.key();
        var previous = frame.textures.putIfAbsent(key, image);
        if (previous != null && !ActorBatchPacket.same(previous, image)) {
          throw new IllegalArgumentException("Chunk model sampler changed within frame");
        }
        var material = material(snapshot, programs.get(i), key);
        var state = snapshot.state;
        var mesh = snapshot.geometry.mesh();
        int first = frame.vertices.position() / SceneFrame.STRIDE;
        mesh.copyTo(frame.vertices);
        frame.draws.add(
            new SceneFrame.Draw(
                first,
                mesh.vertices,
                key,
                state.state,
                material,
                state.cull,
                state.front,
                null,
                state.sx,
                state.sy,
                state.sw,
                state.sh));
      }
      if (frame.textures.size() > 127)
        throw new IllegalArgumentException("Chunk model sampler count budget");
      frame.vertices.flip();
      frame.validate();
      return frame;
    } catch (Throwable failure) {
      frame.close();
      throw failure;
    }
  }

  private static void requireTarget(TileFrame tiles, WorldSceneState state) {
    if (state.format != GL_DEPTH_COMPONENT16
        || state.stencil != null
        || state.w != tiles.width
        || state.h != tiles.height
        || state.vx != 0
        || state.vy != 0
        || state.vw != tiles.width
        || state.vh != tiles.height
        || state.sw < 1
        || state.sh < 1
        || !state.state.depthTest()
        || !state.state.depthWrite()
        || state.state.depthFunc() != GL_LESS) {
      throw new UnsupportedOperationException("Chunk model viewport/depth contract");
    }
  }

  private static SceneFrame.Material material(
      ChunkModelCapture.Snapshot snapshot, NativeModelProgram program, Object texture) {
    var material = new SceneFrame.Material();
    Arrays.fill(material.values, 0.0f);
    for (var uniform : program.uniforms) {
      int count = uniform.count();
      if (uniform.name().equals("MatrixPalette")) {
        count = snapshot.geometry.requiredBones();
        if (!snapshot.geometry.skinned()
            || count < 1
            || count > uniform.count()
            || !uniform.type().equals("mat4")) {
          throw new UnsupportedOperationException("Chunk model matrix palette contract");
        }
      } else if (count != 1) {
        throw new UnsupportedOperationException(
            "Unexpected chunk model uniform array " + uniform.name());
      }
      for (int i = 0; i < count; i++) {
        String name = uniform.count() > 1 ? uniform.name() + "[" + i + "]" : uniform.name();
        var values = snapshot.uniform(name);
        // These two declarations are inactive in the stock basicEffect units.
        if (values == null && (name.equals("DepthBias") || name.equals("LightingAmount"))) continue;
        int components =
            switch (uniform.type()) {
              case "float" -> 1;
              case "vec2" -> 2;
              case "vec3" -> 3;
              case "vec4" -> 4;
              case "mat4" -> 16;
              default ->
                  throw new UnsupportedOperationException(
                      "Unexpected chunk model uniform type " + name);
            };
        int offset = (uniform.offset() + i * uniform.stride()) / Float.BYTES;
        if (values == null || values.length != components || offset + components > CLIP) {
          throw new UnsupportedOperationException(
              "Missing or incompatible chunk model uniform " + name);
        }
        System.arraycopy(values, 0, material.values, offset, components);
      }
    }
    if (snapshot.alphaFunction < GL_NEVER
        || snapshot.alphaFunction > GL_ALWAYS
        || !Float.isFinite(snapshot.alphaReference)
        || snapshot.alphaReference < 0.0f
        || snapshot.alphaReference > 1.0f) {
      throw new UnsupportedOperationException("Unsupported chunk model alpha state");
    }
    material.values[CLIP] = 1.0f;
    material.values[CLIP + 1] = 1.0f;
    material.values[ALPHA] = snapshot.alphaFunction;
    material.values[ALPHA + 1] = snapshot.alphaReference;
    material.nativeProgram = program;
    material.nativeTextures = new Object[] {texture};
    return material;
  }
}
