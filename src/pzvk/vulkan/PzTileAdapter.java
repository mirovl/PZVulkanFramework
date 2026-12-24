// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.*;
import static org.lwjgl.opengl.GL20.*;

import java.nio.*;
import org.lwjgl.system.MemoryStack;
import zombie.core.opengl.Shader;
import zombie.core.textures.*;

/** Captures a contiguous native draw group while its actual shader/uniform state is active. */
final class PzTileAdapter {
  static float uniform(int p, String name) {
    int loc = glGetUniformLocation(p, name);
    return loc < 0 ? 0 : glGetUniformf(p, loc);
  }

  static void capture(TileFrame f, TextureDraw[] draws, int begin, int end) {
    int program = glGetInteger(GL_CURRENT_PROGRAM);
    Shader shader = Shader.ShaderMap.get(program);
    String name = shader == null ? "unknown " + program : shader.getName();
    int kind =
        switch (name) {
          case "default" -> 0;
          case "tileWithDepth" -> 1;
          case "opaqueWithDepth" -> 2;
          case "seamFix2" -> 3;
          case "CircleStencil" -> 4;
          case "CutawayAttached" -> 6;
          default -> throw new UnsupportedOperationException("shader " + name);
        };
    if (kind == 4) {
      PzTileCommands.circleCaptureAttempts++;
      if (!PzTileCommands.circleEnabled())
        throw new UnsupportedOperationException("shader CircleStencil (alpha profile disabled)");
      CircleStencilProfile.requireStock(program);
    }
    if (kind == 6) {
      if (!PzTileCommands.circleEnabled())
        throw new UnsupportedOperationException("shader CutawayAttached (alpha profile disabled)");
      CutawayAttachedProfile.requireStock(program);
    }
    // An ALWAYS stencil test never rejects pixels. If a later group actually tests the
    // mask, the entire cache falls back, including these earlier mask-writing groups.
    if (glIsEnabled(GL_STENCIL_TEST) && glGetInteger(GL_STENCIL_FUNC) != GL_ALWAYS)
      throw new UnsupportedOperationException(
          "stencil comparison " + glGetInteger(GL_STENCIL_FUNC));
    boolean alpha = glIsEnabled(GL_ALPHA_TEST);
    int alphaFlags =
        TileAlphaState.flags(
            alpha,
            alpha ? glGetInteger(GL_ALPHA_TEST_FUNC) : GL_GREATER,
            alpha ? glGetFloat(GL_ALPHA_TEST_REF) : 0);
    try (MemoryStack stack = MemoryStack.stackPush()) {
      var viewport = stack.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, viewport);
      if (viewport.get(0) != 0
          || viewport.get(1) != 0
          || viewport.get(2) != f.width
          || viewport.get(3) != f.height) throw new UnsupportedOperationException("chunk viewport");
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        var box = stack.mallocInt(4);
        glGetIntegerv(GL_SCISSOR_BOX, box);
        if (box.get(0) > 0
            || box.get(1) > 0
            || box.get(0) + box.get(2) < f.width
            || box.get(1) + box.get(3) < f.height)
          throw new UnsupportedOperationException("scissored chunk");
      }
      int loc = glGetUniformLocation(program, "ModelViewProjection");
      if (loc < 0) throw new UnsupportedOperationException("missing tile projection");
      var m = stack.mallocFloat(16);
      glGetUniformfv(program, loc, m);
      float[] matrix = new float[16];
      m.get(matrix);
      var mask = stack.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, mask);
      int colorMask = 0;
      for (int i = 0; i < 4; i++) if (mask.get(i) != 0) colorMask |= 1 << i;
      TileFrame.State state =
          new TileFrame.State(
              glIsEnabled(GL_BLEND),
              glGetInteger(GL_BLEND_SRC_RGB),
              glGetInteger(GL_BLEND_DST_RGB),
              glGetInteger(GL_BLEND_SRC_ALPHA),
              glGetInteger(GL_BLEND_DST_ALPHA),
              glGetInteger(GL_BLEND_EQUATION_RGB),
              colorMask,
              glIsEnabled(GL_DEPTH_TEST),
              glGetBoolean(GL_DEPTH_WRITEMASK),
              glGetInteger(GL_DEPTH_FUNC),
              alpha);
      if (glGetInteger(GL_BLEND_EQUATION_ALPHA) != state.equation())
        throw new UnsupportedOperationException("separate blend equations");
      float from = uniform(program, "zDepthBlendZ"),
          to = uniform(program, "zDepthBlendToZ"),
          z = uniform(program, "zDepth"),
          discard = kind == 4 ? uniform(program, "discardValue") : 0;
      if (kind == 4) {
        if (!Float.isFinite(from) || !Float.isFinite(to) || !Float.isFinite(discard))
          throw new UnsupportedOperationException("nonfinite CircleStencil uniform");
        String[] names = {"texture", "CutawayStencil", "DEPTH"};
        for (int i = 0; i < 3; i++) {
          int location = glGetUniformLocation(program, names[i]);
          if (location < 0 || glGetUniformi(program, location) != i)
            throw new UnsupportedOperationException("CircleStencil sampler unit " + i);
        }
        for (String uniform : new String[] {"zDepthBlendZ", "zDepthBlendToZ", "discardValue"})
          if (glGetUniformLocation(program, uniform) < 0)
            throw new UnsupportedOperationException("missing CircleStencil uniform");
      }
      if (kind == 6) {
        if (!Float.isFinite(z) || !Float.isFinite(from) || !Float.isFinite(to))
          throw new UnsupportedOperationException("nonfinite CutawayAttached uniform");
        String[] names = {"DIFFUSE", "DEPTH", "MASK"};
        for (int i = 0; i < 3; i++) {
          int location = glGetUniformLocation(program, names[i]);
          if (location < 0 || glGetUniformi(program, location) != i)
            throw new UnsupportedOperationException("CutawayAttached sampler unit " + i);
        }
        for (String uniform : new String[] {"zDepth", "zDepthBlendZ", "zDepthBlendToZ"})
          if (glGetUniformLocation(program, uniform) < 0)
            throw new UnsupportedOperationException("missing CutawayAttached uniform");
      }
      for (int i = begin; i < end; i++) {
        TextureDraw d = draws[i];
        if (d.type == TextureDraw.Type.BeginProfile || d.type == TextureDraw.Type.EndProfile)
          continue;
        if (d.type != TextureDraw.Type.glDraw)
          throw new UnsupportedOperationException("non-draw in tile group");
        if ((kind != 3 && kind != 4 && kind != 6 && d.tex2 != null)
            || d.useAttribArray != -1
            || (kind != 0 && d.tex1 == null)
            || ((kind == 3 || kind == 4 || kind == 6) && d.tex2 == null)
            || ((kind == 4 || kind == 6) && d.tex == null))
          throw new UnsupportedOperationException("tile attributes " + d.useAttribArray);
        Object tex = texture(f, d.tex),
            depth = kind == 0 ? null : texture(f, d.tex1),
            maskTex = kind == 3 || kind == 4 || kind == 6 ? texture(f, d.tex2) : null;
        int first = f.vertices.position() / 36;
        int[] order =
            d.getColor(0) == d.getColor(2)
                ? new int[] {0, 1, 2, 0, 2, 3}
                : new int[] {1, 2, 3, 1, 3, 0};
        float[] x = {d.x0, d.x1, d.x2, d.x3},
            y = {d.y0, d.y1, d.y2, d.y3},
            u = {d.u0, d.u1, d.u2, d.u3},
            v = {d.v0, d.v1, d.v2, d.v3};
        float[] du = {d.tex1U0, d.tex1U1, d.tex1U2, d.tex1U3},
            dv = {d.tex1V0, d.tex1V1, d.tex1V2, d.tex1V3};
        float[] mu = {d.tex2U0, d.tex2U1, d.tex2U2, d.tex2U3},
            mv = {d.tex2V0, d.tex2V1, d.tex2V2, d.tex2V3};
        for (int n : order)
          f.vertex(
              x[n],
              y[n],
              u[d.flipped ? n ^ 1 : n],
              v[n],
              d.getColor(n),
              du[n],
              dv[n],
              mu[n],
              mv[n]);
        TileAlphaState.captured(alphaFlags);
        f.draws.add(
            new TileFrame.Draw(
                first,
                6,
                tex,
                depth,
                maskTex,
                state,
                (kind == 4 && discard > 0 ? 5 : kind) | (alphaFlags & ~256),
                kind == 4 ? 0 : kind == 0 ? d.z + d.chunkDepth : z,
                from,
                to,
                matrix));
      }
    }
  }

  private static Object texture(TileFrame f, Texture t) {
    if (t == null) return null;
    Object key = t.getTextureId();
    if (key == null) throw new UnsupportedOperationException("missing tile texture");
    f.textures.putIfAbsent(key, new PzUiAdapter.Source(t));
    return key;
  }
}
