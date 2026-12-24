// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.util.ArrayList;
import java.util.List;
import org.lwjgl.system.MemoryStack;
import zombie.core.skinnedmodel.model.IsoObjectModelDrawer;
import zombie.core.skinnedmodel.model.ModelMesh;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.textures.TextureDraw;
import zombie.iso.fboRenderChunk.FBORenderChunk;
import zombie.iso.fboRenderChunk.FBORenderChunkManager;

/** Render-thread-only capture of one whole stock clear scope. */
public final class MixedChunkCapture implements AutoCloseable {
  static final int MAX_MODELS = 16;
  private static final ThreadLocal<MixedChunkCapture> CURRENT = new ThreadLocal<>();
  final FBORenderChunk chunk;
  final ChunkStore.Identity identity;
  final TileFrame tiles;
  final List<ChunkModelReplay.Draw> models = new ArrayList<>();
  private final List<IsoObjectModelDrawer> expected;
  private final int quads, framebuffer;
  String rejection;
  long modelBytes;

  MixedChunkCapture(
      FBORenderChunk chunk,
      ChunkStore.Identity identity,
      int quads,
      List<IsoObjectModelDrawer> expected) {
    this.chunk = chunk;
    this.identity = identity;
    this.quads = quads;
    this.expected = expected;
    framebuffer = chunk.fbo == null ? 0 : chunk.fbo.getBufferId();
    if (!targetBound()) throw new UnsupportedOperationException("mixed chunk native FBO not bound");
    TileStencilTarget.requireAbsent(framebuffer, identity.colorId(), identity.depthId());
    requireWholeClear(identity.w(), identity.h());
    tiles = new TileFrame(identity.w(), identity.h(), quads);
    CURRENT.set(this);
  }

  public static boolean active() {
    return CURRENT.get() != null;
  }

  private static void requireWholeClear(int width, int height) {
    try (var stack = MemoryStack.stackPush()) {
      var mask = stack.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, mask);
      for (int channel = 0; channel < 4; channel++)
        if (mask.get(channel) == 0)
          throw new UnsupportedOperationException("mixed chunk masked clear");
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        var box = stack.mallocInt(4);
        glGetIntegerv(GL_SCISSOR_BOX, box);
        if (box.get(0) > 0
            || box.get(1) > 0
            || (long) box.get(0) + box.get(2) < width
            || (long) box.get(1) + box.get(3) < height)
          throw new UnsupportedOperationException("mixed chunk scissored clear");
      }
    }
  }

  private boolean targetBound() {
    return framebuffer > 0
        && FBORenderChunkManager.instance.renderThreadCurrent == chunk
        && glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) == framebuffer;
  }

  void tiles(TextureDraw[] commands, int first, int last) {
    if (rejection != null) return;
    try {
      if (!targetBound()) throw new UnsupportedOperationException("mixed chunk tile FBO changed");
      // The surrounding stock commands have already applied their uniforms and GL state.
      // Texture coordinates, default Z, and texture identities still come from each queued draw.
      var interpreter =
          new PzTileCommands(tiles, framebuffer, identity.colorId(), identity.depthId());
      interpreter.capture(tiles, commands, first, last);
    } catch (RuntimeException error) {
      reject(error.getMessage());
    }
  }

  public static boolean beginDrawer(IsoObjectModelDrawer drawer) {
    var capture = CURRENT.get();
    if (capture == null || capture.rejection != null) return false;
    if (capture.models.size() >= capture.expected.size()
        || capture.expected.get(capture.models.size()) != drawer) {
      capture.reject("mixed chunk model order changed");
      return false;
    }
    ChunkModelCapture.begin(drawer);
    return true;
  }

  public static void mesh(ModelMesh mesh, Shader shader) {
    if (CURRENT.get() != null) ChunkModelCapture.observe(mesh, shader);
  }

  public static void endDrawer(Throwable failure) {
    var outcome = ChunkModelCapture.end(failure);
    var capture = CURRENT.get();
    if (capture == null || capture.rejection != null) return;
    if (outcome == null || outcome.snapshot() == null) {
      capture.reject(outcome == null ? "missing chunk model observation" : outcome.reason());
      return;
    }
    var snapshot = outcome.snapshot();
    long cost = snapshot.geometry.mesh().bytes() + 32768L;
    if (cost + capture.modelBytes > OwnedChunks.DEFERRED_JOB_LIMIT) {
      capture.reject("mixed chunk model geometry budget");
      return;
    }
    capture.models.add(new ChunkModelReplay.Draw(capture.tiles.draws.size(), snapshot));
    capture.modelBytes += cost;
  }

  boolean complete() {
    return rejection == null && tiles.draws.size() == quads && models.size() == expected.size();
  }

  private void reject(String reason) {
    if (rejection == null) rejection = reason == null ? "mixed chunk capture failed" : reason;
  }

  public void close() {
    if (CURRENT.get() == this) CURRENT.remove();
    tiles.close();
  }
}
