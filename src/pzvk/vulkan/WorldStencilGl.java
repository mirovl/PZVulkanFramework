// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL21.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL33.*;

import java.nio.ByteBuffer;

/**
 * Temporary scene boundary: GPU buffer transfers of RGBA/D32/S8; no host pixel payload. Native
 * models/effects still need the current color and depth in their framebuffer.
 */
final class WorldStencilGl implements AutoCloseable {
  final int w, h;
  int color, depth, stencil, program, vao;

  WorldStencilGl(int w, int h) {
    this.w = w;
    this.h = h;
    if (!WorldStencil.exportSupported())
      throw new IllegalArgumentException("Stencil export extension unavailable");
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int texture = glGetInteger(GL_TEXTURE_BINDING_2D),
        pbo = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    int vs = 0, fs = 0;
    try {
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
      color = texture(GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE);
      depth = texture(GL_DEPTH_COMPONENT32F, GL_DEPTH_COMPONENT, GL_FLOAT);
      stencil = texture(GL_R8UI, GL_RED_INTEGER, GL_UNSIGNED_BYTE);
      vs =
          shader(
              GL_VERTEX_SHADER,
              "#version 330\n"
                  + "void main(){vec2"
                  + " p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(p*2-1,0,1);}");
      fs =
          shader(
              GL_FRAGMENT_SHADER,
              "#version 330\n"
                  + "#extension GL_ARB_shader_stencil_export : require\n"
                  + "uniform sampler2D c;uniform sampler2D d;uniform usampler2D mask;uniform ivec2"
                  + " origin;out vec4 result;void main(){ivec2"
                  + " p=ivec2(gl_FragCoord.xy)-origin;result=texelFetch(c,p,0);gl_FragDepth=texelFetch(d,p,0).r;gl_FragStencilRefARB=int(texelFetch(mask,p,0).r);}");
      program = glCreateProgram();
      glAttachShader(program, vs);
      glAttachShader(program, fs);
      glLinkProgram(program);
      if (glGetProgrami(program, GL_LINK_STATUS) == 0)
        throw new IllegalStateException(glGetProgramInfoLog(program));
      vao = glGenVertexArrays();
      SharedModelTarget.checkGl("chunk scene adapter setup");
    } catch (Throwable e) {
      close();
      throw e;
    } finally {
      if (vs != 0) glDeleteShader(vs);
      if (fs != 0) glDeleteShader(fs);
      glBindTexture(GL_TEXTURE_2D, texture);
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
      glActiveTexture(active);
    }
  }

  private int texture(int internal, int format, int type) {
    int id = glGenTextures();
    glBindTexture(GL_TEXTURE_2D, id);
    glTexImage2D(GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, (ByteBuffer) null);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    return id;
  }

  private static int shader(int type, String source) {
    int shader = glCreateShader(type);
    glShaderSource(shader, source);
    glCompileShader(shader);
    if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0) {
      String log = glGetShaderInfoLog(shader);
      glDeleteShader(shader);
      throw new IllegalStateException(log);
    }
    return shader;
  }

  void capture(int buffer, int x, int y) {
    capture(buffer, x, y, ChunkSceneRegion.full(w, h));
  }

  void capture(int buffer, int x, int y, ChunkSceneRegion region) {
    int pbo = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING),
        read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    int[]
        names =
            {
              GL_PACK_ALIGNMENT,
              GL_PACK_ROW_LENGTH,
              GL_PACK_SKIP_PIXELS,
              GL_PACK_SKIP_ROWS,
              GL_PACK_SWAP_BYTES
            },
        values = save(names);
    try {
      glBindFramebuffer(GL_READ_FRAMEBUFFER, draw);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, buffer);
      reset(names);
      glReadPixels(
          x + region.x(), y + region.y(), region.w(), region.h(), GL_RGBA, GL_UNSIGNED_BYTE, 0L);
      glReadPixels(
          x + region.x(),
          y + region.y(),
          region.w(),
          region.h(),
          GL_DEPTH_COMPONENT,
          GL_FLOAT,
          region.pixels() * 4);
      glReadPixels(
          x + region.x(),
          y + region.y(),
          region.w(),
          region.h(),
          GL_STENCIL_INDEX,
          GL_UNSIGNED_BYTE,
          region.pixels() * 8);
      SharedModelTarget.checkGl("chunk scene GPU input");
    } finally {
      restore(names, values);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
    }
  }

  void apply(int buffer, int x, int y) {
    apply(buffer, x, y, ChunkSceneRegion.full(w, h));
  }

  void apply(int buffer, int x, int y, ChunkSceneRegion region) {
    int active = glGetInteger(GL_ACTIVE_TEXTURE),
        pbo = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING),
        oldProgram = glGetInteger(GL_CURRENT_PROGRAM),
        oldVao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
    int[] textures = new int[3], samplers = new int[3];
    for (int i = 0; i < 3; i++) {
      glActiveTexture(GL_TEXTURE0 + i);
      textures[i] = glGetInteger(GL_TEXTURE_BINDING_2D);
      samplers[i] = glGetInteger(GL_SAMPLER_BINDING);
    }
    int[]
        names =
            {
              GL_UNPACK_ALIGNMENT,
              GL_UNPACK_ROW_LENGTH,
              GL_UNPACK_SKIP_PIXELS,
              GL_UNPACK_SKIP_ROWS,
              GL_UNPACK_SWAP_BYTES
            },
        values = save(names);
    glPushAttrib(GL_ALL_ATTRIB_BITS);
    try {
      reset(names);
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, buffer);
      glActiveTexture(GL_TEXTURE0);
      glBindSampler(0, 0);
      glBindTexture(GL_TEXTURE_2D, color);
      glTexSubImage2D(
          GL_TEXTURE_2D,
          0,
          region.x(),
          region.y(),
          region.w(),
          region.h(),
          GL_RGBA,
          GL_UNSIGNED_BYTE,
          0L);
      glActiveTexture(GL_TEXTURE1);
      glBindSampler(1, 0);
      glBindTexture(GL_TEXTURE_2D, depth);
      glTexSubImage2D(
          GL_TEXTURE_2D,
          0,
          region.x(),
          region.y(),
          region.w(),
          region.h(),
          GL_DEPTH_COMPONENT,
          GL_FLOAT,
          region.pixels() * 4);
      glActiveTexture(GL_TEXTURE2);
      glBindSampler(2, 0);
      glBindTexture(GL_TEXTURE_2D, stencil);
      glTexSubImage2D(
          GL_TEXTURE_2D,
          0,
          region.x(),
          region.y(),
          region.w(),
          region.h(),
          GL_RED_INTEGER,
          GL_UNSIGNED_BYTE,
          region.pixels() * 8);
      for (int cap :
          new int[] {
            GL_BLEND,
            GL_STENCIL_TEST,
            GL_ALPHA_TEST,
            GL_CULL_FACE,
            GL_SCISSOR_TEST,
            GL_FRAMEBUFFER_SRGB,
            GL_COLOR_LOGIC_OP,
            GL_POLYGON_OFFSET_FILL,
            GL_DITHER
          }) glDisable(cap);
      glEnable(GL_SCISSOR_TEST);
      glScissor(x + region.x(), y + region.y(), region.w(), region.h());
      glEnable(GL_STENCIL_TEST);
      glStencilMask(255);
      glStencilFunc(GL_ALWAYS, 0, 255);
      glStencilOp(GL_KEEP, GL_KEEP, GL_REPLACE);
      glEnable(GL_DEPTH_TEST);
      glDepthFunc(GL_ALWAYS);
      glDepthMask(true);
      glDepthRange(0, 1);
      glColorMask(true, true, true, true);
      glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
      glViewport(x, y, w, h);
      glUseProgram(program);
      glUniform1i(glGetUniformLocation(program, "c"), 0);
      glUniform1i(glGetUniformLocation(program, "d"), 1);
      glUniform1i(glGetUniformLocation(program, "mask"), 2);
      glUniform2i(glGetUniformLocation(program, "origin"), x, y);
      glBindVertexArray(vao);
      glDrawArrays(GL_TRIANGLES, 0, 3);
      SharedModelTarget.checkGl("chunk scene GPU output");
    } finally {
      glPopAttrib();
      glBindVertexArray(oldVao);
      glUseProgram(oldProgram);
      restore(names, values);
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
      for (int i = 0; i < 3; i++) {
        glActiveTexture(GL_TEXTURE0 + i);
        glBindTexture(GL_TEXTURE_2D, textures[i]);
        glBindSampler(i, samplers[i]);
      }
      glActiveTexture(active);
    }
  }

  private static int[] save(int[] names) {
    int[] values = new int[names.length];
    for (int i = 0; i < names.length; i++) values[i] = glGetInteger(names[i]);
    return values;
  }

  private static void reset(int[] names) {
    for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 1 : 0);
  }

  private static void restore(int[] names, int[] values) {
    for (int i = 0; i < names.length; i++) glPixelStorei(names[i], values[i]);
  }

  public void close() {
    if (vao != 0) glDeleteVertexArrays(vao);
    if (program != 0) glDeleteProgram(program);
    if (color != 0) glDeleteTextures(color);
    if (depth != 0) glDeleteTextures(depth);
    if (stencil != 0) glDeleteTextures(stencil);
    vao = program = color = depth = stencil = 0;
  }
}
