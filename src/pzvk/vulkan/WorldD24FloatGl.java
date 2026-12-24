// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.EXTDepthBoundsTest.GL_DEPTH_BOUNDS_TEST_EXT;
import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL12.*;
import static org.lwjgl.opengl.GL42.*;
import static org.lwjgl.opengl.GL45.*;

/**
 * Identity legacy pixel transfer around the existing RGBA/F32/S8 adapter. The delegate owns its
 * textures, PBO bindings, draw state and completion. No pixel payload is read on the CPU, and no
 * attribute-stack entry is added.
 */
final class WorldD24FloatGl {
  private static final int[] FLOAT_TRANSFER = {
    GL_RED_SCALE, GL_RED_BIAS, GL_GREEN_SCALE, GL_GREEN_BIAS,
    GL_BLUE_SCALE, GL_BLUE_BIAS, GL_ALPHA_SCALE, GL_ALPHA_BIAS,
    GL_DEPTH_SCALE, GL_DEPTH_BIAS
  };
  private static final int[] INTEGER_TRANSFER = {
    GL_INDEX_SHIFT, GL_INDEX_OFFSET, GL_MAP_COLOR, GL_MAP_STENCIL
  };
  private static final int[] PIXEL_STORE = {
    GL_PACK_ALIGNMENT,
    GL_PACK_ROW_LENGTH,
    GL_PACK_SKIP_PIXELS,
    GL_PACK_SKIP_ROWS,
    GL_PACK_SWAP_BYTES,
    GL_PACK_LSB_FIRST,
    GL_PACK_IMAGE_HEIGHT,
    GL_PACK_SKIP_IMAGES,
    GL_PACK_COMPRESSED_BLOCK_WIDTH,
    GL_PACK_COMPRESSED_BLOCK_HEIGHT,
    GL_PACK_COMPRESSED_BLOCK_DEPTH,
    GL_PACK_COMPRESSED_BLOCK_SIZE,
    GL_UNPACK_ALIGNMENT,
    GL_UNPACK_ROW_LENGTH,
    GL_UNPACK_SKIP_PIXELS,
    GL_UNPACK_SKIP_ROWS,
    GL_UNPACK_SWAP_BYTES,
    GL_UNPACK_LSB_FIRST,
    GL_UNPACK_IMAGE_HEIGHT,
    GL_UNPACK_SKIP_IMAGES,
    GL_UNPACK_COMPRESSED_BLOCK_WIDTH,
    GL_UNPACK_COMPRESSED_BLOCK_HEIGHT,
    GL_UNPACK_COMPRESSED_BLOCK_DEPTH,
    GL_UNPACK_COMPRESSED_BLOCK_SIZE
  };

  private WorldD24FloatGl() {}

  static void capture(WorldStencilGl adapter, int buffer, int x, int y, ChunkSceneRegion region) {
    transfer(adapter, buffer, x, y, region, true);
  }

  static void apply(WorldStencilGl adapter, int buffer, int x, int y, ChunkSceneRegion region) {
    transfer(adapter, buffer, x, y, region, false);
  }

  private static void transfer(
      WorldStencilGl adapter, int buffer, int x, int y, ChunkSceneRegion region, boolean input) {
    if (adapter == null || region == null)
      throw new IllegalArgumentException("D24 float adapter/region");
    float[] floats = new float[FLOAT_TRANSFER.length];
    int[] integers = new int[INTEGER_TRANSFER.length], stores = new int[PIXEL_STORE.length];
    for (int i = 0; i < floats.length; i++) floats[i] = glGetFloat(FLOAT_TRANSFER[i]);
    for (int i = 0; i < integers.length; i++) integers[i] = glGetInteger(INTEGER_TRANSFER[i]);
    for (int i = 0; i < stores.length; i++) stores[i] = glGetInteger(PIXEL_STORE[i]);
    int[] drawCaps = null;
    boolean[] drawEnabled = null;
    int clipOrigin = 0, clipDepthMode = 0;
    if (!input) {
      int clips = glGetInteger(GL_MAX_CLIP_DISTANCES);
      boolean depthBounds = org.lwjgl.opengl.GL.getCapabilities().GL_EXT_depth_bounds_test;
      drawCaps = new int[clips + 2 + (depthBounds ? 1 : 0)];
      drawEnabled = new boolean[drawCaps.length];
      drawCaps[0] = GL_RASTERIZER_DISCARD;
      drawCaps[1] = GL_POLYGON_STIPPLE;
      for (int i = 0; i < clips; i++) drawCaps[i + 2] = GL_CLIP_DISTANCE0 + i;
      if (depthBounds) drawCaps[drawCaps.length - 1] = GL_DEPTH_BOUNDS_TEST_EXT;
      for (int i = 0; i < drawCaps.length; i++) drawEnabled[i] = glIsEnabled(drawCaps[i]);
      clipOrigin = glGetInteger(GL_CLIP_ORIGIN);
      clipDepthMode = glGetInteger(GL_CLIP_DEPTH_MODE);
    }
    try {
      for (int i = 0; i < floats.length; i++)
        glPixelTransferf(FLOAT_TRANSFER[i], (i & 1) == 0 ? 1 : 0);
      for (int name : INTEGER_TRANSFER) glPixelTransferi(name, 0);
      for (int name : PIXEL_STORE)
        glPixelStorei(name, name == GL_PACK_ALIGNMENT || name == GL_UNPACK_ALIGNMENT ? 1 : 0);
      if (!input) {
        for (int cap : drawCaps) glDisable(cap);
        glClipControl(GL_LOWER_LEFT, GL_NEGATIVE_ONE_TO_ONE);
      }
      if (input) adapter.capture(buffer, x, y, region);
      else adapter.apply(buffer, x, y, region);
    } finally {
      // Restore explicit values even if the delegate rejects or throws.
      if (!input) {
        glClipControl(clipOrigin, clipDepthMode);
        for (int i = 0; i < drawCaps.length; i++) {
          if (drawEnabled[i]) glEnable(drawCaps[i]);
          else glDisable(drawCaps[i]);
        }
      }
      for (int i = 0; i < stores.length; i++) glPixelStorei(PIXEL_STORE[i], stores[i]);
      for (int i = 0; i < integers.length; i++) glPixelTransferi(INTEGER_TRANSFER[i], integers[i]);
      for (int i = 0; i < floats.length; i++) glPixelTransferf(FLOAT_TRANSFER[i], floats[i]);
    }
  }
}
