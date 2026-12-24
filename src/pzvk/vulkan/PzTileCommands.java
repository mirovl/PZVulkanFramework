// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.*;
import static org.lwjgl.opengl.GL20.*;

import java.util.*;
import org.joml.Matrix4f;
import org.lwjgl.system.MemoryStack;
import zombie.core.Core;
import zombie.core.SceneShaderStore;
import zombie.core.opengl.Shader;
import zombie.core.textures.*;

/**
 * Reads the initial state once, then interprets tile commands on CPU. Executes no GL draw/state
 * commands.
 */
final class PzTileCommands {
  static long circleCapturedDraws, circleCaptureAttempts;

  static boolean circleEnabled() {
    return FullFrameMode.enabled()
        && !"false".equalsIgnoreCase(System.getProperty("pz.vulkan.circleStencil", "true"));
  }

  private boolean captured;
  private boolean blend, depthTest, depthWrite, alpha, stencil;
  private int src,
      dst,
      srcA,
      dstA,
      equation,
      colorMask,
      depthFunc,
      alphaFunc,
      stencilFunc,
      backStencilFunc,
      program;
  private final int framebuffer, colorTexture, depthTexture;
  private int stencilComparisons;
  private float alphaRef;
  private final float[] matrix = new float[16];

  private static final class Uniforms {
    final Shader shader;
    final String name;
    final int kind, fromLoc, toLoc, discardLoc;
    int zLoc;
    float from, to, z, discard;
    final int[] samplerLoc, samplerValue;

    Uniforms(int id) {
      shader = Shader.ShaderMap.get(id);
      name = shader == null ? "unknown " + id : shader.getName();
      kind =
          switch (name) {
            case "default" -> 0;
            case "tileWithDepth" -> 1;
            case "opaqueWithDepth" -> 2;
            case "seamFix2" -> 3;
            case "CircleStencil" -> 4;
            case "CutawayAttached" -> 6;
            default -> throw new UnsupportedOperationException("shader " + name);
          };
      fromLoc = glGetUniformLocation(id, "zDepthBlendZ");
      toLoc = glGetUniformLocation(id, "zDepthBlendToZ");
      zLoc = glGetUniformLocation(id, "zDepth");
      z = zLoc < 0 ? 0 : glGetUniformf(id, zLoc);
      from = fromLoc < 0 ? 0 : glGetUniformf(id, fromLoc);
      to = toLoc < 0 ? 0 : glGetUniformf(id, toLoc);
      if (kind == 4 || kind == 6) CutawayShaderCallback.require(name, shader);
      if (kind == 4) {
        circleCaptureAttempts++;
        if (!circleEnabled()) unsupported("shader CircleStencil (alpha profile disabled)");
        CircleStencilProfile.requireStock(id);
      }
      if (kind == 6) {
        if (!circleEnabled()) unsupported("shader CutawayAttached (alpha profile disabled)");
        CutawayAttachedProfile.requireStock(id);
      }
      discardLoc = kind == 4 ? glGetUniformLocation(id, "discardValue") : -1;
      discard = discardLoc < 0 ? 0 : glGetUniformf(id, discardLoc);
      samplerLoc =
          kind == 4
              ? new int[] {
                glGetUniformLocation(id, "texture"),
                glGetUniformLocation(id, "CutawayStencil"),
                glGetUniformLocation(id, "DEPTH")
              }
              : kind == 6
                  ? new int[] {
                    glGetUniformLocation(id, "DIFFUSE"),
                    glGetUniformLocation(id, "DEPTH"),
                    glGetUniformLocation(id, "MASK")
                  }
                  : new int[0];
      samplerValue = new int[samplerLoc.length];
      for (int i = 0; i < samplerLoc.length; i++) {
        if (samplerLoc[i] < 0) unsupported(name + " missing sampler");
        samplerValue[i] = glGetUniformi(id, samplerLoc[i]);
      }
      if (kind == 6 && (zLoc < 0 || fromLoc < 0 || toLoc < 0))
        unsupported("missing CutawayAttached uniform");
      if (kind == 4 && (discardLoc < 0 || fromLoc < 0 || toLoc < 0))
        unsupported("missing CircleStencil uniform");
    }
  }

  private final Map<Integer, Uniforms> uniforms = new HashMap<>();

  PzTileCommands(TileFrame f) {
    this(f, 0, 0, 0);
  }

  PzTileCommands(TileFrame f, int framebuffer, int colorTexture, int depthTexture) {
    this.framebuffer = framebuffer;
    this.colorTexture = colorTexture;
    this.depthTexture = depthTexture;
    try (var stack = MemoryStack.stackPush()) {
      var v = stack.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, v);
      if (v.get(0) != 0 || v.get(1) != 0 || v.get(2) != f.width || v.get(3) != f.height)
        throw new UnsupportedOperationException("chunk viewport");
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        glGetIntegerv(GL_SCISSOR_BOX, v);
        if (v.get(0) > 0
            || v.get(1) > 0
            || v.get(0) + v.get(2) < f.width
            || v.get(1) + v.get(3) < f.height)
          throw new UnsupportedOperationException("scissored chunk");
      }
      var mask = stack.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, mask);
      for (int i = 0; i < 4; i++) if (mask.get(i) != 0) colorMask |= 1 << i;
    }
    var core = Core.getInstance();
    var m = new Matrix4f();
    if (!core.modelViewMatrixStack.isEmpty())
      m.set(core.projectionMatrixStack.peek()).mul(core.modelViewMatrixStack.peek());
    m.get(matrix);
    blend = glIsEnabled(GL_BLEND);
    depthTest = glIsEnabled(GL_DEPTH_TEST);
    depthWrite = glGetBoolean(GL_DEPTH_WRITEMASK);
    alpha = glIsEnabled(GL_ALPHA_TEST);
    stencil = glIsEnabled(GL_STENCIL_TEST);
    src = glGetInteger(GL_BLEND_SRC_RGB);
    dst = glGetInteger(GL_BLEND_DST_RGB);
    srcA = glGetInteger(GL_BLEND_SRC_ALPHA);
    dstA = glGetInteger(GL_BLEND_DST_ALPHA);
    equation = glGetInteger(GL_BLEND_EQUATION_RGB);
    if (equation != glGetInteger(GL_BLEND_EQUATION_ALPHA))
      throw new UnsupportedOperationException("separate blend equations");
    depthFunc = glGetInteger(GL_DEPTH_FUNC);
    alphaFunc = glGetInteger(GL_ALPHA_TEST_FUNC);
    alphaRef = glGetFloat(GL_ALPHA_TEST_REF);
    stencilFunc = glGetInteger(GL_STENCIL_FUNC);
    program = glGetInteger(GL_CURRENT_PROGRAM);
    backStencilFunc = glGetInteger(GL_STENCIL_BACK_FUNC);
  }

  void capture(TileFrame f, TextureDraw[] input, int begin, int end) {
    if (captured) throw new IllegalStateException("Tile command capture is one-shot");
    captured = true;
    for (int i = begin; i < end; i++) {
      var d = input[i];
      switch (d.type) {
        case glDraw -> {
          TileAlphaState.flags(alpha, alphaFunc, alphaRef);
          if (stencil && (stencilFunc != GL_ALWAYS || backStencilFunc != GL_ALWAYS)) {
            if (stencilComparisons == 0)
              TileStencilTarget.requireAbsent(framebuffer, colorTexture, depthTexture);
            stencilComparisons++;
          }
          var u = uniforms.computeIfAbsent(program, Uniforms::new);
          emit(f, d, u);
        }
        case StartShader -> {
          program = d.a == 0 ? SceneShaderStore.defaultShaderId : d.a;
          var u = uniforms.computeIfAbsent(program, Uniforms::new);
          if (u.kind == 4 || u.kind == 6)
            CutawayShaderCallback.resetSamplers(u.name, u.shader, u.samplerValue);
          if (d.drawer != null) TileUniformChain.read(d.drawer, this::uniform);
        }
        case ShaderUpdate -> {
          program = d.a;
          uniform(d.b, d.c, d.u0, d.d);
        }
        case glBlendFunc -> {
          src = srcA = d.a;
          dst = dstA = d.b;
        }
        case glBlendFuncSeparate -> {
          src = d.a;
          dst = d.b;
          srcA = d.c;
          dstA = d.d;
        }
        case glBlendEquation -> equation = d.a;
        case glEnable, glDisable -> {
          boolean on = d.type == TextureDraw.Type.glEnable;
          switch (d.a) {
            case GL_BLEND -> blend = on;
            case GL_DEPTH_TEST -> depthTest = on;
            case GL_STENCIL_TEST -> stencil = on;
            case GL_ALPHA_TEST -> alpha = on;
            case GL_TEXTURE_2D -> {}
            default -> unsupported("tile capability " + d.a);
          }
        }
        case glDepthMask -> depthWrite = d.a == 1;
        case glDepthFunc -> depthFunc = d.a;
        case glColorMask ->
            colorMask =
                (d.a != 0 ? 1 : 0) | (d.b != 0 ? 2 : 0) | (d.c != 0 ? 4 : 0) | (d.x0 != 0 ? 8 : 0);
        case glAlphaFunc -> {
          alphaFunc = d.a;
          alphaRef = d.f1;
        }
        case glStencilFunc -> stencilFunc = backStencilFunc = d.a;
        case glStencilOp, glStencilMask, BeginProfile, EndProfile, BindActiveTexture -> {}
        default -> unsupported("tile command " + d.type);
      }
    }
    if (stencilComparisons > 0) TileStencilTarget.captured(framebuffer, stencilComparisons);
  }

  private void uniform(int loc, int components, float number, int integer) {
    if (loc < 0) return;
    var u = uniforms.computeIfAbsent(program, Uniforms::new);
    if (components == 1) {
      if ((u.kind == 4 || u.kind == 6) && !Float.isFinite(number))
        unsupported((u.kind == 6 ? "CutawayAttached" : "CircleStencil") + " nonfinite uniform");
      if (loc == u.fromLoc) {
        u.from = number;
        return;
      }
      if (loc == u.toLoc) {
        u.to = number;
        return;
      }
      if (loc == u.zLoc) {
        u.z = number;
        return;
      }
      if (u.kind == 4 && loc == u.discardLoc) {
        u.discard = number;
        return;
      }
    }
    // These samplers are fixed by the supported native shader start callbacks.
    if (components == -1) {
      if (u.kind == 4 || u.kind == 6) {
        for (int i = 0; i < u.samplerLoc.length; i++)
          if (loc == u.samplerLoc[i]) {
            u.samplerValue[i] = integer;
            return;
          }
      } else {
        String[] names = {"DIFFUSE", "DEPTH", "MASK"};
        for (int i = 0; i < names.length; i++)
          if (loc == glGetUniformLocation(program, names[i]) && integer == i) return;
      }
    }
    unsupported("unknown tile uniform " + loc + " components=" + components + " shader=" + program);
  }

  private void emit(TileFrame f, TextureDraw d, Uniforms u) {
    int kind = u.kind, alphaFlags = TileAlphaState.flags(alpha, alphaFunc, alphaRef);
    if ((kind != 3 && kind != 4 && kind != 6 && d.tex2 != null)
        || d.useAttribArray != -1
        || (kind != 0 && d.tex1 == null)
        || ((kind == 3 || kind == 4 || kind == 6) && d.tex2 == null))
      unsupported("tile attributes " + d.useAttribArray);
    if (kind == 4) {
      if (d.tex == null) unsupported("missing CircleStencil diffuse");
      for (int i = 0; i < 3; i++)
        if (u.samplerValue[i] != i) unsupported("CircleStencil sampler unit " + i);
      if (!Float.isFinite(u.discard) || !Float.isFinite(u.from) || !Float.isFinite(u.to))
        unsupported("nonfinite CircleStencil uniform");
    }
    if (kind == 6) {
      if (d.tex == null) unsupported("missing CutawayAttached diffuse");
      for (int i = 0; i < 3; i++)
        if (u.samplerValue[i] != i) unsupported("CutawayAttached sampler unit " + i);
      if (!Float.isFinite(u.z) || !Float.isFinite(u.from) || !Float.isFinite(u.to))
        unsupported("nonfinite CutawayAttached uniform");
    }
    // CircleStencil keeps native unit/UV order: tex1 is the cutaway mask and
    // tex2 is depth. Kinds 4/5 encode only the native discardValue > 0 predicate.
    Object tex = texture(f, d.tex),
        depth = kind == 0 ? null : texture(f, d.tex1),
        mask = kind == 3 || kind == 4 || kind == 6 ? texture(f, d.tex2) : null;
    int first = f.vertices.position() / 36;
    int[] order =
        d.getColor(0) == d.getColor(2)
            ? new int[] {0, 1, 2, 0, 2, 3}
            : new int[] {1, 2, 3, 1, 3, 0};
    float[] x = {d.x0, d.x1, d.x2, d.x3},
        y = {d.y0, d.y1, d.y2, d.y3},
        tu = {d.u0, d.u1, d.u2, d.u3},
        tv = {d.v0, d.v1, d.v2, d.v3},
        du = {d.tex1U0, d.tex1U1, d.tex1U2, d.tex1U3},
        dv = {d.tex1V0, d.tex1V1, d.tex1V2, d.tex1V3},
        mu = {d.tex2U0, d.tex2U1, d.tex2U2, d.tex2U3},
        mv = {d.tex2V0, d.tex2V1, d.tex2V2, d.tex2V3};
    for (int n : order)
      f.vertex(
          x[n], y[n], tu[d.flipped ? n ^ 1 : n], tv[n], d.getColor(n), du[n], dv[n], mu[n], mv[n]);
    var state =
        new TileFrame.State(
            blend,
            src,
            dst,
            srcA,
            dstA,
            equation,
            colorMask,
            depthTest,
            depthWrite,
            depthFunc,
            alpha);
    f.draws.add(
        new TileFrame.Draw(
            first,
            6,
            tex,
            depth,
            mask,
            state,
            (kind == 4 && u.discard > 0 ? 5 : kind) | (alphaFlags & ~256),
            kind == 4 ? 0 : kind == 0 ? d.z + d.chunkDepth : u.z,
            u.from,
            u.to,
            matrix));
    TileAlphaState.captured(alphaFlags);
    if (kind == 4) circleCapturedDraws++;
  }

  private static Object texture(TileFrame f, Texture t) {
    if (t == null) return null;
    Object key = t.getTextureId();
    if (key == null) throw new UnsupportedOperationException("missing tile texture");
    f.textures.putIfAbsent(key, new PzUiAdapter.Source(t));
    return key;
  }

  private static void unsupported(String why) {
    throw new UnsupportedOperationException(why);
  }
}
