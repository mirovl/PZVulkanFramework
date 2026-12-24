// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.nio.ByteBuffer;

/**
 * Raw D24S8 transport. External words use GL_UNSIGNED_INT_24_8: depth in bits 31..8 and stencil in
 * bits 7..0, following an RGBA8 plane. No shader or normalized floating-point depth texture
 * participates in this adapter.
 */
final class WorldD24Gl implements AutoCloseable {
  final int w, h;
  int color, depth, fbo;
  private boolean closed;

  WorldD24Gl(int w, int h) {
    if (w < 1 || h < 1 || w > 8192 || h > 8192 || (long) w * h > 4194304)
      throw new IllegalArgumentException("D24 transport extent budget");
    this.w = w;
    this.h = h;
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
    int unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    try {
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
      color = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE);
      depth = texture(GL_DEPTH24_STENCIL8, GL_DEPTH_STENCIL, GL_UNSIGNED_INT_24_8);
      fbo = glGenFramebuffers();
      glBindFramebuffer(GL_FRAMEBUFFER, fbo);
      glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
      glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
      // These selectors belong only to our private helper framebuffer.
      glDrawBuffer(GL_COLOR_ATTACHMENT0);
      glReadBuffer(GL_COLOR_ATTACHMENT0);
      if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
        throw new IllegalArgumentException("D24 transport helper framebuffer incomplete");
      SharedModelTarget.checkGl("D24 raw transport setup");
    } catch (Throwable error) {
      try {
        close();
      } catch (Throwable cleanup) {
        error.addSuppressed(cleanup);
      }
      throw error;
    } finally {
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindTexture(GL_TEXTURE_2D, texture);
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
      glActiveTexture(active);
    }
  }

  private int texture(int internal, int format, int type) {
    int result = glGenTextures();
    try {
      glBindTexture(GL_TEXTURE_2D, result);
      glTexImage2D(GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, (ByteBuffer) null);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
      return result;
    } catch (Throwable error) {
      if (result != 0) glDeleteTextures(result);
      throw error;
    }
  }

  private long validate(int buffer, int x, int y, ChunkSceneRegion region) {
    if (closed || fbo == 0 || color == 0 || depth == 0)
      throw new IllegalStateException("D24 transport closed");
    if (buffer <= 0
        || region == null
        || x != 0
        || y != 0
        || region.x() != 0
        || region.y() != 0
        || region.w() < 1
        || region.h() < 1
        || region.w() > w
        || region.h() > h) throw new IllegalArgumentException("D24 full-canvas transport contract");
    return (long) region.w() * region.h();
  }

  void capture(int buffer, int x, int y, ChunkSceneRegion region) {
    long pixels = validate(buffer, x, y, region);
    int pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    int[] names = {
      GL_PACK_ALIGNMENT,
      GL_PACK_ROW_LENGTH,
      GL_PACK_SKIP_PIXELS,
      GL_PACK_SKIP_ROWS,
      GL_PACK_SWAP_BYTES
    };
    int[] values = save(names);
    glPushAttrib(GL_PIXEL_MODE_BIT);
    try {
      if (draw == 0 || draw == fbo)
        throw new IllegalArgumentException("D24 native capture destination");
      glBindFramebuffer(GL_READ_FRAMEBUFFER, draw);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, buffer);
      if (glGetBufferParameteri(GL_PIXEL_PACK_BUFFER, GL_BUFFER_SIZE) < pixels * 8)
        throw new IllegalArgumentException("D24 capture buffer capacity");
      reset(names);
      identityTransfer();
      glReadPixels(0, 0, region.w(), region.h(), GL_RGBA, GL_UNSIGNED_BYTE, 0L);
      glReadPixels(
          0, 0, region.w(), region.h(), GL_DEPTH_STENCIL, GL_UNSIGNED_INT_24_8, pixels * 4);
      SharedModelTarget.checkGl("D24 raw GPU input");
    } finally {
      restore(names, values);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
      // GL_PIXEL_MODE_BIT also stores the read selector. Restore its
      // owning framebuffer before popping that state.
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glPopAttrib();
    }
  }

  void apply(int buffer, int x, int y, ChunkSceneRegion region) {
    long pixels = validate(buffer, x, y, region);
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int texture = glGetInteger(GL_TEXTURE_BINDING_2D),
        unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    int[] names = {
      GL_UNPACK_ALIGNMENT,
      GL_UNPACK_ROW_LENGTH,
      GL_UNPACK_SKIP_PIXELS,
      GL_UNPACK_SKIP_ROWS,
      GL_UNPACK_SWAP_BYTES
    };
    int[] values = save(names);
    glPushAttrib(GL_PIXEL_MODE_BIT | GL_ENABLE_BIT);
    try {
      if (draw == 0 || draw == fbo)
        throw new IllegalArgumentException("D24 native apply destination");
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, buffer);
      if (glGetBufferParameteri(GL_PIXEL_UNPACK_BUFFER, GL_BUFFER_SIZE) < pixels * 8)
        throw new IllegalArgumentException("D24 apply buffer capacity");
      reset(names);
      identityTransfer();
      glBindTexture(GL_TEXTURE_2D, color);
      glTexSubImage2D(
          GL_TEXTURE_2D, 0, 0, 0, region.w(), region.h(), GL_RGBA, GL_UNSIGNED_BYTE, 0L);
      glBindTexture(GL_TEXTURE_2D, depth);
      glTexSubImage2D(
          GL_TEXTURE_2D,
          0,
          0,
          0,
          region.w(),
          region.h(),
          GL_DEPTH_STENCIL,
          GL_UNSIGNED_INT_24_8,
          pixels * 4);
      glDisable(GL_SCISSOR_TEST);
      glDisable(GL_FRAMEBUFFER_SRGB);
      glDisable(GL_DITHER);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
      glBlitFramebuffer(
          0,
          0,
          region.w(),
          region.h(),
          0,
          0,
          region.w(),
          region.h(),
          GL_COLOR_BUFFER_BIT | GL_DEPTH_BUFFER_BIT | GL_STENCIL_BUFFER_BIT,
          GL_NEAREST);
      SharedModelTarget.checkGl("D24 raw GPU output");
    } finally {
      restore(names, values);
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
      glBindTexture(GL_TEXTURE_2D, texture);
      glActiveTexture(active);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glPopAttrib();
    }
  }

  /** Compatibility pixel-transfer state must not alter raw transport words. */
  private static void identityTransfer() {
    for (int name :
        new int[] {GL_RED_SCALE, GL_GREEN_SCALE, GL_BLUE_SCALE, GL_ALPHA_SCALE, GL_DEPTH_SCALE})
      glPixelTransferf(name, 1);
    for (int name :
        new int[] {GL_RED_BIAS, GL_GREEN_BIAS, GL_BLUE_BIAS, GL_ALPHA_BIAS, GL_DEPTH_BIAS})
      glPixelTransferf(name, 0);
    glPixelTransferi(GL_INDEX_SHIFT, 0);
    glPixelTransferi(GL_INDEX_OFFSET, 0);
    glPixelTransferi(GL_MAP_COLOR, GL_FALSE);
    glPixelTransferi(GL_MAP_STENCIL, GL_FALSE);
  }

  private static int[] save(int[] names) {
    int[] result = new int[names.length];
    for (int i = 0; i < names.length; i++) result[i] = glGetInteger(names[i]);
    return result;
  }

  private static void reset(int[] names) {
    for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 1 : 0);
  }

  private static void restore(int[] names, int[] values) {
    for (int i = 0; i < names.length; i++) glPixelStorei(names[i], values[i]);
  }

  public void close() {
    if (closed) return;
    if (fbo != 0) {
      glDeleteFramebuffers(fbo);
      fbo = 0;
    }
    if (color != 0) {
      glDeleteTextures(color);
      color = 0;
    }
    if (depth != 0) {
      glDeleteTextures(depth);
      depth = 0;
    }
    closed = true;
  }
}
