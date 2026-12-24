// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.nio.*;
import java.util.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;

/** Replaces the screen shader's world quad, before cursors, Lua effects and UI. */
public final class WorldComposition {
  private static CompositionGpu gpu;
  private static boolean failed;
  private static long frames, fallbacks, nextReport;
  private static final Map<String, Long> reasons = new TreeMap<>();
  private static final boolean AUDIT = Boolean.getBoolean("pz.vulkan.compositionAudit");
  private static byte[] auditPixels;
  private static int ax, ay, aw, ah, afbo;
  private static long audits;

  public static String status() {
    return "Vulkan composition frames="
        + frames
        + " fallback="
        + fallbacks
        + " "
        + reasons
        + " | "
        + Upscaling.status();
  }

  public static boolean draw(int start, int length, int startIndex, int endIndex) {
    if (!MenuBridge.ownsRenderer() || failed || Boolean.getBoolean("pz.vulkan.compositionOff")) {
      WorldPresenter.compositionFallback("composition disabled");
      return false;
    }
    var shader = zombie.core.SceneShaderStore.weatherShader;
    if (shader == null || shader.getID() != glGetInteger(GL_CURRENT_PROGRAM)) {
      WorldPresenter.compositionFallback("native screen shader");
      return false;
    }
    try (MemoryStack s = MemoryStack.stackPush()) {
      if (!ModelInterop.supported())
        throw new UnsupportedOperationException("GPU sharing unavailable");
      if (length != 4 || endIndex - startIndex != 6)
        throw new UnsupportedOperationException("not a world quad");
      if (glIsEnabled(GL_STENCIL_TEST)
          || glIsEnabled(GL_COLOR_LOGIC_OP)
          || glIsEnabled(GL_CULL_FACE)
          || glIsEnabled(GL_FRAMEBUFFER_SRGB)
          || glGetInteger(GL_SAMPLES) > 1)
        throw new UnsupportedOperationException("screen raster state");
      if (glIsEnabled(GL_DEPTH_TEST)
          && (glGetInteger(GL_DEPTH_FUNC) != GL_ALWAYS || glGetBoolean(GL_DEPTH_WRITEMASK)))
        throw new UnsupportedOperationException("screen depth test/write");
      if (glIsEnabled(GL_ALPHA_TEST)) {
        int fn = glGetInteger(GL_ALPHA_TEST_FUNC);
        float ref = glGetFloat(GL_ALPHA_TEST_REF);
        if (fn != GL_ALWAYS && !(fn == GL_GREATER && ref < 1) && !(fn == GL_GEQUAL && ref <= 1))
          throw new UnsupportedOperationException("screen alpha test");
      }
      // Output alpha is one; only native overwrite/source-alpha-over are equivalent.
      if (glIsEnabled(GL_BLEND)
          && (glGetInteger(GL20.GL_BLEND_EQUATION_RGB) != GL14.GL_FUNC_ADD
              || !Set.of(GL_ONE, GL_SRC_ALPHA).contains(glGetInteger(GL14.GL_BLEND_SRC_RGB))
              || !Set.of(GL_ZERO, GL_ONE_MINUS_SRC_ALPHA)
                  .contains(glGetInteger(GL14.GL_BLEND_DST_RGB))))
        throw new UnsupportedOperationException("screen blend state");
      if (glIsEnabled(GL_BLEND)
          && (glGetInteger(GL20.GL_BLEND_EQUATION_ALPHA) != GL14.GL_FUNC_ADD
              || !Set.of(GL_ONE, GL_SRC_ALPHA).contains(glGetInteger(GL14.GL_BLEND_SRC_ALPHA))
              || !Set.of(GL_ZERO, GL_ONE_MINUS_SRC_ALPHA)
                  .contains(glGetInteger(GL14.GL_BLEND_DST_ALPHA))))
        throw new UnsupportedOperationException("screen alpha blend state");
      var mask = s.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, mask);
      for (int i = 0; i < 4; i++)
        if (mask.get(i) == 0) throw new UnsupportedOperationException("screen color mask");
      zombie.core.ShaderHelper.setModelViewProjection();
      int program = shader.getID();
      var translated = CompositionProgram.get(program);
      ByteBuffer values = s.calloc(1216).order(ByteOrder.nativeOrder());
      translated.capture(program, values);
      var viewport = s.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, viewport);
      var matrix = s.mallocFloat(16);
      glGetUniformfv(program, glGetUniformLocation(program, "ModelViewProjection"), matrix);
      int vbo = glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING),
          stride = glGetVertexAttribi(0, GL_VERTEX_ATTRIB_ARRAY_STRIDE);
      if (vbo == 0
          || stride != 36
          || glGetVertexAttribPointer(0, GL_VERTEX_ATTRIB_ARRAY_POINTER) != 0
          || glGetVertexAttribPointer(1, GL_VERTEX_ATTRIB_ARRAY_POINTER) != 8
          || glGetVertexAttribPointer(2, GL_VERTEX_ATTRIB_ARRAY_POINTER) != 16)
        throw new UnsupportedOperationException("screen vertex layout");
      for (int attr = 0; attr < 3; attr++)
        if (glGetVertexAttribi(attr, GL_VERTEX_ATTRIB_ARRAY_ENABLED) == 0
            || glGetVertexAttribi(attr, GL_VERTEX_ATTRIB_ARRAY_BUFFER_BINDING) != vbo
            || glGetVertexAttribi(attr, GL_VERTEX_ATTRIB_ARRAY_STRIDE) != 36
            || glGetVertexAttribi(attr, GL_VERTEX_ATTRIB_ARRAY_SIZE) != (attr == 2 ? 4 : 2)
            || glGetVertexAttribi(attr, GL_VERTEX_ATTRIB_ARRAY_TYPE)
                != (attr == 2 ? GL_UNSIGNED_BYTE : GL_FLOAT)
            || glGetVertexAttribi(attr, GL_VERTEX_ATTRIB_ARRAY_NORMALIZED) != (attr == 2 ? 1 : 0))
          throw new UnsupportedOperationException("screen vertex attributes");
      if (startIndex < 0
          || glGetInteger(GL_ELEMENT_ARRAY_BUFFER_BINDING) == 0
          || (long) endIndex * 2 > glGetBufferParameteri(GL_ELEMENT_ARRAY_BUFFER, GL_BUFFER_SIZE))
        throw new UnsupportedOperationException("screen index range");
      var indices = s.malloc(12).order(ByteOrder.nativeOrder());
      glGetBufferSubData(GL_ELEMENT_ARRAY_BUFFER, (long) startIndex * 2, indices);
      int[] pattern = {0, 1, 2, 0, 2, 3};
      for (int i = 0; i < 6; i++)
        if (Short.toUnsignedInt(indices.getShort(i * 2)) != start + pattern[i])
          throw new UnsupportedOperationException("screen triangle topology");
      int old = glGetInteger(GL_ARRAY_BUFFER_BINDING);
      ByteBuffer vertices = s.malloc(144).order(ByteOrder.nativeOrder());
      try {
        glBindBuffer(GL_ARRAY_BUFFER, vbo);
        if (start < 0
            || (long) (start + 4) * 36 > glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE))
          throw new UnsupportedOperationException("screen vertex range");
        glGetBufferSubData(GL_ARRAY_BUFFER, (long) start * 36, vertices);
      } finally {
        glBindBuffer(GL_ARRAY_BUFFER, old);
      }
      for (int i = 0; i < 16; i++) values.putFloat(1088 + i * 4, matrix.get(i));
      for (int i = 0; i < 4; i++)
        for (int j = 0; j < 4; j++)
          values.putFloat(1152 + i * 16 + j * 4, vertices.getFloat(i * 36 + j * 4));
      float[][] points = new float[4][4];
      for (int i = 0; i < 4; i++) {
        float x = vertices.getFloat(i * 36),
            y = vertices.getFloat(i * 36 + 4),
            cw = matrix.get(3) * x + matrix.get(7) * y + matrix.get(15);
        if (!Float.isFinite(cw) || Math.abs(cw - 1) > 1e-5)
          throw new UnsupportedOperationException("screen perspective");
        points[i][0] =
            viewport.get(0)
                + ((matrix.get(0) * x + matrix.get(4) * y + matrix.get(12)) + 1)
                    * viewport.get(2)
                    / 2;
        points[i][1] =
            viewport.get(1)
                + ((matrix.get(1) * x + matrix.get(5) * y + matrix.get(13)) + 1)
                    * viewport.get(3)
                    / 2;
        points[i][2] = vertices.getFloat(i * 36 + 8);
        points[i][3] = vertices.getFloat(i * 36 + 12);
        if (vertices.getInt(i * 36 + 16) != -1)
          throw new UnsupportedOperationException("tinted screen quad");
      }
      float left = Float.POSITIVE_INFINITY,
          bottom = left,
          right = Float.NEGATIVE_INFINITY,
          top = right;
      for (var p : points) {
        left = Math.min(left, p[0]);
        right = Math.max(right, p[0]);
        bottom = Math.min(bottom, p[1]);
        top = Math.max(top, p[1]);
      }
      float u0 = 0, v0 = 0, u1 = 0, v1 = 0;
      boolean[] corners = new boolean[4];
      for (int i = 0; i < 4; i++) {
        var p = points[i];
        boolean l = Math.abs(p[0] - left) < .01f, b = Math.abs(p[1] - bottom) < .01f;
        if ((!l && Math.abs(p[0] - right) > .01f) || (!b && Math.abs(p[1] - top) > .01f))
          throw new UnsupportedOperationException("rotated screen quad");
        int corner = (l ? 0 : 1) + (b ? 0 : 2);
        values.putFloat(1072 + i * 4, corner);
        if (corners[corner]) throw new UnsupportedOperationException("degenerate screen quad");
        corners[corner] = true;
        if (corner == 0) {
          u0 = p[2];
          v0 = p[3];
        }
        if (corner == 3) {
          u1 = p[2];
          v1 = p[3];
        }
      }
      for (var p : points)
        if (Math.abs(p[2] - (Math.abs(p[0] - left) < .01 ? u0 : u1)) > 1e-6
            || Math.abs(p[3] - (Math.abs(p[1] - bottom) < .01 ? v0 : v1)) > 1e-6)
          throw new UnsupportedOperationException("screen UV shear");
      int x = Math.max(viewport.get(0), (int) Math.ceil(left - .01f)),
          y = Math.max(viewport.get(1), (int) Math.ceil(bottom - .01f)),
          ex = Math.min(viewport.get(0) + viewport.get(2), (int) Math.floor(right + .01f)),
          ey = Math.min(viewport.get(1) + viewport.get(3), (int) Math.floor(top + .01f));
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        var sc = s.mallocInt(4);
        glGetIntegerv(GL_SCISSOR_BOX, sc);
        x = Math.max(x, sc.get(0));
        y = Math.max(y, sc.get(1));
        ex = Math.min(ex, sc.get(0) + sc.get(2));
        ey = Math.min(ey, sc.get(1) + sc.get(3));
      }
      if (x != viewport.get(0)
          || y != viewport.get(1)
          || ex - x != viewport.get(2)
          || ey - y != viewport.get(3))
        throw new UnsupportedOperationException("composition viewport subset");
      int w = ex - x, h = ey - y;
      if (w <= 0 || h <= 0) return true;
      if (Math.abs(x - left) > .01f
          || Math.abs(y - bottom) > .01f
          || Math.abs(ex - right) > .01f
          || Math.abs(ey - top) > .01f)
        throw new UnsupportedOperationException("clipped composition quad");
      if (Math.abs(left - Math.round(left)) > .01
          || Math.abs(bottom - Math.round(bottom)) > .01
          || Math.abs(right - Math.round(right)) > .01
          || Math.abs(top - Math.round(top)) > .01)
        throw new UnsupportedOperationException("fractional screen bounds");
      int active = glGetInteger(GL13.GL_ACTIVE_TEXTURE), source, tw, th, wrapFlags;
      boolean linear;
      try {
        GL13.glActiveTexture(
            GL13.GL_TEXTURE0 + glGetUniformi(program, glGetUniformLocation(program, "DIFFUSE")));
        source = glGetInteger(GL_TEXTURE_BINDING_2D);
        tw = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
        th = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
        int fmt = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT),
            min = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER),
            mag = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER);
        if (source == 0
            || (fmt != GL_RGBA8 && fmt != GL_RGBA)
            || min != mag
            || (min != GL_LINEAR && min != GL_NEAREST)
            || glGetInteger(GL33.GL_SAMPLER_BINDING) != 0)
          throw new UnsupportedOperationException(
              "screen texture format/filter " + fmt + "/" + min + "/" + mag);
        for (int component :
            new int[] {
              GL_TEXTURE_RED_SIZE,
              GL_TEXTURE_GREEN_SIZE,
              GL_TEXTURE_BLUE_SIZE,
              GL_TEXTURE_ALPHA_SIZE
            })
          if (glGetTexLevelParameteri(GL_TEXTURE_2D, 0, component) != 8)
            throw new UnsupportedOperationException("screen channel format");
        int ws = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S),
            wt = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T);
        for (int wrap : new int[] {ws, wt})
          if (wrap != GL_REPEAT
              && wrap != GL12.GL_CLAMP_TO_EDGE
              && !(wrap == GL_CLAMP && mag == GL_NEAREST))
            throw new UnsupportedOperationException("screen texture wrap " + ws + "/" + wt);
        linear = mag == GL_LINEAR;
        wrapFlags = (ws == GL_REPEAT ? 1 : 0) + (wt == GL_REPEAT ? 2 : 0);
      } finally {
        GL13.glActiveTexture(active);
      }
      source = WorldPresenter.compositionSource(source, tw, th);
      values.putFloat(1024, x).putFloat(1028, y).putFloat(1032, w).putFloat(1036, h);
      values
          .putFloat(1040, u0 + (u1 - u0) * (x - left) / (right - left))
          .putFloat(1044, v0 + (v1 - v0) * (y - bottom) / (top - bottom))
          .putFloat(1048, u0 + (u1 - u0) * (ex - left) / (right - left))
          .putFloat(1052, v0 + (v1 - v0) * (ey - bottom) / (top - bottom));
      values
          .putFloat(1056, tw)
          .putFloat(1060, th)
          .putFloat(1064, linear ? 1 : 0)
          .putFloat(1068, wrapFlags);
      int destination = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),
          output = WorldPresenter.compositionDestination(destination, w, h);
      if (gpu == null) gpu = new CompositionGpu();

      boolean upscale = Upscaling.scaled(source);
      if (!(upscale
          ? gpu.draw(
              translated,
              values,
              source,
              output,
              x,
              y,
              w,
              h,
              tw,
              th,
              Upscaling.renderW,
              Upscaling.renderH,
              Upscaling.scaleX,
              Upscaling.scaleY,
              Upscaling.sharpness)
          : gpu.draw(translated, values, source, output, x, y, w, h, tw, th)))
        throw new UnsupportedOperationException("composition slots busy");
      if (upscale) Upscaling.presented();
      if (Upscaling.needsPreparation()) {
        try {
          if (gpu.prepareFsr()) Upscaling.prepared();
        } catch (Throwable e) {
          Upscaling.disable(e.toString());
        }
      }
      WorldPresenter.compositionWritten(destination, output);
      frames++;
      report();
      if (AUDIT && (frames <= 8 || frames % 120 == 0)) {
        auditPixels = DirectModels.readColor(destination, x, y, w, h);
        ax = x;
        ay = y;
        aw = w;
        ah = h;
        afbo = destination;
        return false;
      }
      return true;
    } catch (UnsupportedOperationException e) {
      Upscaling.recover();
      fallbacks++;
      reasons.merge(e.getMessage(), 1L, Long::sum);
      WorldPresenter.compositionFallback(e.getMessage());
      report();
      return false;
    } catch (Throwable e) {
      Upscaling.recover();
      Upscaling.disable(e.toString());
      failed = true;
      WorldPresenter.compositionFallback("composition error");
      MenuBridge.log("World composition disabled: " + e);
      e.printStackTrace();
      return false;
    }
  }

  public static void auditNative() {
    if (auditPixels == null) return;
    byte[] vk = auditPixels;
    auditPixels = null;
    byte[] gl = DirectModels.readColor(afbo, ax, ay, aw, ah);
    int bad = 0, max = 0;
    long sum = 0;
    for (int i = 0; i < vk.length; i++) {
      int error = Math.abs((vk[i] & 255) - (gl[i] & 255));
      sum += error;
      max = Math.max(max, error);
      if (error > 3) bad++;
    }
    audits++;
    if (audits <= 8 || audits % 120 == 0 || bad > 0)
      MenuBridge.log(
          "COMPOSITION ORACLE "
              + aw
              + "x"
              + ah
              + " badChannels="
              + bad
              + " max="
              + max
              + " mean="
              + ((double) sum / vk.length)
              + " samples="
              + audits);
  }

  private static void report() {
    if (System.nanoTime() > nextReport) {
      nextReport = System.nanoTime() + 10_000_000_000L;
      MenuBridge.log(status());
    }
  }

  public static void close() {
    Upscaling.close();
    if (gpu != null) {
      gpu.close();
      gpu = null;
    }
    CompositionProgram.close();
    MenuBridge.log(status());
  }

  private WorldComposition() {}
}
