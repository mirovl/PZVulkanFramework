// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.*;
import static org.lwjgl.opengl.GL30.*;

import java.nio.ByteBuffer;

/** Copy Vulkan RGBA into the existing game window; all touched GL state is restored. */
final class GlUiOutput implements AutoCloseable {
  private final boolean legacy;

  GlUiOutput() {
    this(
        !(org.lwjgl.opengl.GL.getCapabilities().OpenGL30
            || org.lwjgl.opengl.GL.getCapabilities().GL_ARB_framebuffer_object));
  }

  GlUiOutput(boolean legacy) {
    this.legacy = legacy;
  }

  private int texture, fbo, w, h;

  void show(ByteBuffer pixels, int width, int height) {
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int tex = glGetInteger(GL_TEXTURE_BINDING_2D),
        pbo = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    int[]
        names =
            {
              GL_UNPACK_ALIGNMENT,
              GL_UNPACK_ROW_LENGTH,
              GL_UNPACK_SKIP_PIXELS,
              GL_UNPACK_SKIP_ROWS,
              GL_UNPACK_SWAP_BYTES
            },
        values = new int[names.length];
    for (int i = 0; i < names.length; i++) values[i] = glGetInteger(names[i]);
    try {
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 1 : 0);
      if (texture == 0) texture = glGenTextures();
      glBindTexture(GL_TEXTURE_2D, texture);
      if (w != width || h != height) {
        glTexImage2D(
            GL_TEXTURE_2D,
            0,
            GL_RGBA8,
            width,
            height,
            0,
            GL_RGBA,
            GL_UNSIGNED_BYTE,
            (ByteBuffer) null);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        w = width;
        h = height;
      }
      glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
      if (legacy) legacyQuad();
      else blit();
    } finally {
      glBindTexture(GL_TEXTURE_2D, tex);
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], values[i]);
      glActiveTexture(active);
    }
  }

  private void blit() {
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    boolean scissor = glIsEnabled(GL_SCISSOR_TEST), srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
    try {
      if (fbo == 0) fbo = glGenFramebuffers();
      glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
      glFramebufferTexture2D(GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
      glReadBuffer(GL_COLOR_ATTACHMENT0);
      if (glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
        throw new IllegalStateException("Portable UI framebuffer incomplete");
      glDisable(GL_SCISSOR_TEST);
      glDisable(GL_FRAMEBUFFER_SRGB);
      glBlitFramebuffer(0, h, w, 0, 0, 0, w, h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    } finally {
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
      if (scissor) glEnable(GL_SCISSOR_TEST);
      if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
    }
  }

  /** Only the final image copy uses compatibility GL on Apple's legacy game context. */
  private void legacyQuad() {
    int program = glGetInteger(org.lwjgl.opengl.GL20.GL_CURRENT_PROGRAM),
        matrix = glGetInteger(GL_MATRIX_MODE);
    glPushAttrib(GL_ALL_ATTRIB_BITS);
    glMatrixMode(GL_PROJECTION);
    glPushMatrix();
    glLoadIdentity();
    glOrtho(0, w, h, 0, -1, 1);
    glMatrixMode(GL_MODELVIEW);
    glPushMatrix();
    glLoadIdentity();
    glMatrixMode(GL_TEXTURE);
    glPushMatrix();
    glLoadIdentity();
    try {
      org.lwjgl.opengl.GL20.glUseProgram(0);
      for (int unit = 0; unit < glGetInteger(GL_MAX_TEXTURE_UNITS); unit++) {
        glActiveTexture(GL_TEXTURE0 + unit);
        glDisable(GL_TEXTURE_1D);
        glDisable(GL_TEXTURE_2D);
        glDisable(GL_TEXTURE_3D);
        glDisable(GL_TEXTURE_CUBE_MAP);
        glDisable(GL_TEXTURE_GEN_S);
        glDisable(GL_TEXTURE_GEN_T);
        glDisable(GL_TEXTURE_GEN_R);
        glDisable(GL_TEXTURE_GEN_Q);
      }
      glActiveTexture(GL_TEXTURE0);
      glEnable(GL_TEXTURE_2D);
      glTexEnvi(GL_TEXTURE_ENV, GL_TEXTURE_ENV_MODE, GL_REPLACE);
      for (int cap :
          new int[] {
            GL_LIGHTING,
            GL_FOG,
            GL_DEPTH_TEST,
            GL_STENCIL_TEST,
            GL_ALPHA_TEST,
            GL_CULL_FACE,
            GL_SCISSOR_TEST,
            GL_BLEND,
            GL_COLOR_LOGIC_OP,
            GL_POLYGON_STIPPLE
          }) glDisable(cap);
      for (int i = 0; i < glGetInteger(GL_MAX_CLIP_PLANES); i++) glDisable(GL_CLIP_PLANE0 + i);
      var caps = org.lwjgl.opengl.GL.getCapabilities();
      if (caps.OpenGL30 || caps.GL_EXT_framebuffer_sRGB || caps.GL_ARB_framebuffer_sRGB)
        glDisable(GL_FRAMEBUFFER_SRGB);
      glViewport(0, 0, w, h);
      glColorMask(true, true, true, true);
      glDepthMask(false);
      glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
      glBegin(GL_QUADS);
      glTexCoord2f(0, 0);
      glVertex2f(0, 0);
      glTexCoord2f(1, 0);
      glVertex2f(w, 0);
      glTexCoord2f(1, 1);
      glVertex2f(w, h);
      glTexCoord2f(0, 1);
      glVertex2f(0, h);
      glEnd();
    } finally {
      glActiveTexture(GL_TEXTURE0);
      glMatrixMode(GL_TEXTURE);
      glPopMatrix();
      glMatrixMode(GL_MODELVIEW);
      glPopMatrix();
      glMatrixMode(GL_PROJECTION);
      glPopMatrix();
      glMatrixMode(matrix);
      glPopAttrib();
      org.lwjgl.opengl.GL20.glUseProgram(program);
    }
  }

  public void close() {
    if (fbo != 0) {
      glDeleteFramebuffers(fbo);
      fbo = 0;
    }
    if (texture != 0) {
      glDeleteTextures(texture);
      texture = 0;
    }
    w = h = 0;
  }
}
