// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.nio.*;
import java.util.*;
import zombie.core.opengl.*;
import zombie.core.textures.*;

/** Guarded standard RingBuffer sprites. Snapshot lifetime never extends a mapped GL pointer. */
public final class OwnedSpriteScene {
  static final class Scope {
    final Object ring;
    final WorldSpriteSnapshot data;
    Object run;

    Scope(Object r, WorldSpriteSnapshot s) {
      ring = r;
      data = s;
    }
  }

  private static final ThreadLocal<ArrayDeque<Scope>> scopes =
      ThreadLocal.withInitial(ArrayDeque::new);
  static long accepted, rejected, snapshots, snapshotBytes, triangles, untextured, chunkSuppressed;
  static final Map<String, Long> reasons = new LinkedHashMap<>();

  static boolean enabled() {
    return OwnedVboScene.enabled() && Boolean.getBoolean("pz.vulkan.worldSprites");
  }

  public static void begin(Object ring) {
    if (!enabled()) return;
    var stack = scopes.get();
    WorldSpriteSnapshot data = null;
    try {
      if (stack.size() >= 4) throw new IllegalArgumentException("Sprite nesting budget");
      int seq = (int) ItemCpuAssets.field(ring, "sequence");
      var vb = (ByteBuffer[]) ItemCpuAssets.field(ring, "verticesBytes");
      var ib = (ByteBuffer[]) ItemCpuAssets.field(ring, "indicesBytes");
      var vf = (FloatBuffer[]) ItemCpuAssets.field(ring, "vertices");
      var ix = (ShortBuffer[]) ItemCpuAssets.field(ring, "indices");
      if (seq < 0
          || seq >= vb.length
          || seq >= ib.length
          || seq >= vf.length
          || seq >= ix.length
          || vf[seq] != ItemCpuAssets.field(ring, "currentVertices")
          || ix[seq] != ItemCpuAssets.field(ring, "currentIndices"))
        throw new IllegalArgumentException("Sprite mapping identity");
      int count = (int) ItemCpuAssets.field(ring, "vertexCursor"),
          indices = (int) ItemCpuAssets.field(ring, "indexCursor");
      long size = (long) count * 36 + (long) indices * 2;
      if (size + stack.stream().filter(x -> x.data != null).mapToLong(x -> x.data.bytes()).sum()
          > 16 * 1024 * 1024) throw new IllegalArgumentException("Sprite scope byte budget");
      data = new WorldSpriteSnapshot(ring, seq, vb[seq], count, ib[seq], indices);
      snapshots++;
      snapshotBytes += data.bytes();
    } catch (IllegalArgumentException e) {
      reason(e.getMessage());
    }
    stack.push(new Scope(ring, data));
  }

  public static void end(Object ring) {
    var stack = scopes.get();
    if (stack.isEmpty()) return;
    var scope = stack.pop();
    if (scope.ring != ring) throw new IllegalStateException("Sprite scope order changed");
    if (stack.isEmpty()) scopes.remove();
  }

  public static void run(Object run) {
    var stack = scopes.get();
    if (!stack.isEmpty()) stack.peek().run = run;
  }

  public static void endRun(Object run) {
    var stack = scopes.get();
    if (!stack.isEmpty() && stack.peek().run == run) stack.peek().run = null;
  }

  static void reason(String s) {
    if (reasons.size() < 24 || reasons.containsKey(s)) reasons.merge(s, 1L, Long::sum);
  }

  static boolean reject(String why) {
    rejected++;
    reason(why);
    ActorBatchSession.boundary("sprite rejected");
    return false;
  }

  static Scope scope() {
    return scopes.get().peek();
  }

  public static boolean draw(Object ring, int start, int length, int first, int end) {
    if (!enabled() || OwnedWorldSession.busy || MixedChunkCapture.active()) return false;
    // The base chunk adapter already owns these draws and would skip their native body.
    // Do not reject their nondefault shader and flush the just-enqueued chunk packet.
    if (OwnedChunks.skipDraw()) {
      chunkSuppressed++;
      return true;
    }
    String diagnosticShader = "unresolved";
    int diagnosticFbo = -1;
    try {
      var scope = scope();
      if (scope == null
          || scope.ring != ring
          || scope.data == null
          || scope.run == null
          || scope.data.sequence != (int) ItemCpuAssets.field(ring, "sequence")
          || scope.data.vertices != (int) ItemCpuAssets.field(ring, "vertexCursor")
          || scope.data.indices != (int) ItemCpuAssets.field(ring, "indexCursor"))
        throw new IllegalArgumentException("Sprite snapshot missing/stale");
      Object run = scope.run;
      if (ItemCpuAssets.field(run, "this$0") != ring
          || !((List<?>) ItemCpuAssets.field(run, "ops")).isEmpty()
          || start != (int) ItemCpuAssets.field(run, "start")
          || length != (int) ItemCpuAssets.field(run, "length")
          || first != (int) ItemCpuAssets.field(run, "startIndex")
          || end != (int) ItemCpuAssets.field(run, "endIndex"))
        throw new IllegalArgumentException("Sprite active run mismatch");
      // Window/menu/HUD presentation already has a separate Vulkan consumer. This adapter owns
      // offscreen world sprites only.
      if ((diagnosticFbo = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING)) == 0)
        throw new IllegalArgumentException("Sprite window/UI target outside world adapter");
      if (glGetInteger(GL_DRAW_BUFFER0) != GL_COLOR_ATTACHMENT0
          || glGetInteger(GL_DRAW_BUFFER1) != GL_NONE)
        throw new IllegalArgumentException("Sprite color attachment routing unsupported");
      int id = glGetInteger(GL_CURRENT_PROGRAM);
      var shader = ShaderPrograms.getInstance().getProgramByID(id);
      diagnosticShader = shader == null ? "unknown-" + id : shader.getName();
      var special =
          WorldSpecialSprites.enabled() ? WorldSpecialSprites.family(diagnosticShader) : null;
      if (shader == null || !diagnosticShader.equals("default") && special == null)
        throw new IllegalArgumentException("Sprite nondefault shader");
      if (special == null
          && (ItemCpuAssets.field(run, "texture1") != null
              || ItemCpuAssets.field(run, "texture2") != null))
        throw new IllegalArgumentException("Sprite extra texture coordinates");
      var program = special == null ? WorldPrograms.sprite(id) : WorldPrograms.specialSprite(id);
      int use = 1;
      if (special == null) {
        if (!program.samplers.equals(List.of("DIFFUSE")))
          throw new IllegalArgumentException("Sprite sampler contract");
        int location = glGetUniformLocation(id, "useTexture");
        if (location < 0) throw new IllegalArgumentException("Sprite texture uniform missing");
        use = glGetUniformi(id, location);
        if (use != 0 && use != 1) throw new IllegalArgumentException("Sprite texture switch");
      } else WorldSpecialSprites.requireSamplers(special, program.samplers, program.samplerTypes);
      var bytes =
          scope.data.decode(start, length, first, end, special == null ? 0 : special.extraUvMask());
      var state = new WorldSceneState();
      if (state.sw == 0 || state.sh == 0) return true;
      var material = new SceneFrame.Material();
      program.capture(id, material, true);
      try (var frame = new SceneFrame(state.w, state.h, bytes)) {
        int avoided = 0;
        if (special != null) {
          avoided = WorldSpecialSprites.sources(special, program, id, run, frame, material);
        } else {
          ActorSceneImage image;
          if (use == 0) image = WorldSources.white();
          else {
            var shape = NativeModelTexture.capture(id, "DIFFUSE");
            if (shape == null) throw new IllegalArgumentException("Sprite source inactive");
            var tex = (Texture) ItemCpuAssets.field(run, "texture0");
            image =
                WorldSources.image(
                    tex == null ? WorldSources.find(shape.id()) : tex.getTextureId(), shape);
          }
          Object key = image.key();
          material.nativeTextures = new Object[] {key};
          frame.textures.put(key, image);
        }
        Object key = material.nativeTextures[0];
        frame.draws.add(
            new SceneFrame.Draw(
                0,
                bytes.remaining() / 64,
                key,
                state.state,
                material,
                state.cull,
                state.front,
                state.stencil));
        boolean result = state.submit(frame, "sprite");
        if (result) {
          accepted++;
          triangles += (end - first) / 3;
          if (special == null && use == 0) untextured++;
          if (special != null) WorldSpecialSprites.admitted(special, frame, avoided);
        }
        return result;
      }
    } catch (IllegalArgumentException | UnsupportedOperationException e) {
      WorldSpecialSprites.rejected(diagnosticShader, diagnosticFbo, e.getMessage());
      return reject(e.getMessage());
    } catch (Exception e) {
      throw new IllegalStateException("Sprite capture failed", e);
    }
  }

  static String stats() {
    return "spriteDraws="
        + accepted
        + " spriteUntextured="
        + untextured
        + " spriteTriangles="
        + triangles
        + " spriteSnapshots="
        + snapshots
        + " spriteSnapshotBytes="
        + snapshotBytes
        + " spriteRejected="
        + rejected
        + " spriteChunkSuppressed="
        + chunkSuppressed
        + " spriteReasons="
        + reasons
        + " "
        + WorldSpecialSprites.stats();
  }
}
