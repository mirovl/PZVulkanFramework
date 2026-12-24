// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.*;

import java.nio.*;
import org.lwjgl.opengl.*;
import zombie.core.Styles.TransparentStyle;
import zombie.core.opengl.Shader;
import zombie.core.sprite.SpriteRenderState;
import zombie.core.textures.*;

/**
 * Validates the complete batch before any native command is consumed. Unsupported batches use PZ.
 */
public final class PzUiAdapter {
  private static final java.util.Map<TextureID, Long> revisions =
      java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

  public static void textureChanged(TextureID id) {
    synchronized (revisions) {
      revisions.put(id, revisions.getOrDefault(id, 0L) + 1);
    }
  }

  private boolean blend = true, stencil = false, alpha = true, hud;
  private int src = 770,
      dst = 771,
      srcA = 770,
      dstA = 771,
      eq = 32774,
      mask = 15,
      compare = 519,
      fail = 7680,
      depthFail = 7680,
      pass = 7680,
      ref = 0,
      readMask = 255,
      writeMask = 255,
      alphaFunc = 516;
  private float alphaRef = 0, r = 0, g = 0, b = 0, a = 1;
  private static final int[] STANDARD = {0, 1, 2, 0, 2, 3}, ALTERNATE = {1, 2, 3, 1, 3, 0};

  public static UiFrame capture(SpriteRenderState s, int w, int h) {
    if (s.stateUi.numSprites != 0) throw new UnsupportedOperationException("UI framebuffer batch");
    return captureBatch(s, w, h, false);
  }

  /**
   * World HUD / UI-FBO batch. FBO bind commands are ignored; geometry is drawn into the Vulkan
   * target.
   */
  public static UiFrame captureHud(zombie.core.sprite.GenericSpriteRenderState s, int w, int h) {
    return captureBatch(s, w, h, true);
  }

  private static UiFrame captureBatch(
      zombie.core.sprite.GenericSpriteRenderState s, int w, int h, boolean hud) {
    // Buffered geometry belongs to the recorded projection, not a newer main-thread resize.
    for (int i = 0; i < s.numSprites; i++) {
      var d = s.sprite[i];
      if ((d.type == TextureDraw.Type.glDoStartFrame
              || d.type == TextureDraw.Type.glDoStartFrameText)
          && d.c == -1) {
        if (d.a <= 0 || d.b <= 0 || d.f1 != 1)
          throw new UnsupportedOperationException("invalid menu projection");
        w = d.a;
        h = d.b;
        break;
      }
    }
    UiFrame frame = new UiFrame(w, h, s.numSprites);
    try {
      PzUiAdapter p = new PzUiAdapter();
      p.hud = hud;
      for (int i = 0; i < s.numSprites; i++) p.add(frame, s.sprite[i], s.style[i]);
      frame.vertices.flip();
      return frame;
    } catch (Throwable e) {
      frame.close();
      throw e;
    }
  }

  private UiFrame.State state() {
    return new UiFrame.State(
        blend,
        src,
        dst,
        srcA,
        dstA,
        eq,
        mask,
        stencil,
        compare,
        fail,
        depthFail,
        pass,
        ref,
        readMask,
        writeMask,
        alpha ? alphaFunc : 519,
        alphaRef);
  }

  private void add(UiFrame frame, TextureDraw d, zombie.core.Styles.Style style) {
    switch (d.type) {
      case glDraw -> {
        if (!(style instanceof TransparentStyle)
            || d.tex1 != null
            || d.tex2 != null
            || d.useAttribArray != -1) unsupported(d, "custom style/multitexture");
        Object key = null;
        if (d.tex != null) {
          key = d.tex.getTextureId();
          if (key == null) unsupported(d, "texture without ID");
          frame.textures.putIfAbsent(key, new Source(d.tex));
        }
        int first = frame.vertices.position() / 20;
        int[] order = d.getColor(0) == d.getColor(2) ? STANDARD : ALTERNATE;
        for (int n : order) {
          float x =
              switch (n) {
                case 0 -> d.x0;
                case 1 -> d.x1;
                case 2 -> d.x2;
                default -> d.x3;
              };
          float y =
              switch (n) {
                case 0 -> d.y0;
                case 1 -> d.y1;
                case 2 -> d.y2;
                default -> d.y3;
              };
          int un = d.flipped ? (n ^ 1) : n;
          float u =
              switch (un) {
                case 0 -> d.u0;
                case 1 -> d.u1;
                case 2 -> d.u2;
                default -> d.u3;
              };
          float v =
              switch (n) {
                case 0 -> d.v0;
                case 1 -> d.v1;
                case 2 -> d.v2;
                default -> d.v3;
              };
          frame.vertex(x, y, u, v, d.getColor(n));
        }
        frame.draws.add(new UiFrame.Draw(first, 6, key, state(), 0, 0, 0, 0, 0));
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
      case glBlendEquation -> eq = d.a;
      case glEnable, glDisable -> {
        boolean on = d.type == TextureDraw.Type.glEnable;
        switch (d.a) {
          case 3042 -> blend = on;
          case 2960 -> stencil = on;
          case 3008 -> alpha = on;
          case 2929 -> {
            if (on) unsupported(d, "depth testing");
          }
          case 3553 -> {}
          default -> unsupported(d, "capability " + d.a);
        }
      }
      case glAlphaFunc -> {
        alphaFunc = d.a;
        alphaRef = d.f1;
      }
      case glStencilFunc -> {
        compare = d.a;
        ref = d.b;
        readMask = d.c;
      }
      case glStencilOp -> {
        fail = d.a;
        depthFail = d.b;
        pass = d.c;
      }
      case glStencilMask -> writeMask = d.a;
      case glColorMask ->
          mask = (d.a != 0 ? 1 : 0) | (d.b != 0 ? 2 : 0) | (d.c != 0 ? 4 : 0) | (d.x0 != 0 ? 8 : 0);
      case glClearColor -> {
        r = d.col0 / 255f;
        g = d.col1 / 255f;
        b = d.col2 / 255f;
        a = d.col3 / 255f;
      }
      case glClear -> {
        int bits = hud ? d.a & ~GL_COLOR_BUFFER_BIT : d.a;
        if ((bits & (GL_COLOR_BUFFER_BIT | GL_STENCIL_BUFFER_BIT)) != 0)
          frame.draws.add(new UiFrame.Draw(0, 0, null, state(), bits, r, g, b, a));
      }
      case StartShader -> {
        Shader shader = Shader.ShaderMap.get(d.a);
        if (d.a != 0 && (shader == null || shader != zombie.core.SceneShaderStore.defaultShader))
          unsupported(d, "shader " + (shader == null ? d.a : shader.getName()));
      }
      case glDoStartFrame, glDoStartFrameText -> {
        if (d.c == -1 && (d.a != frame.width || d.b != frame.height || d.f1 != 1))
          unsupported(d, "scaled UI projection");
      }
      case glViewport -> {
        if (d.a != 0 || d.b != 0 || d.c != frame.width || d.d != frame.height)
          unsupported(d, "custom viewport");
      }
      case glBindFramebuffer -> {
        if (!hud && d.b != 0) unsupported(d, "offscreen framebuffer");
      }
      case glBuffer -> {
        if (!hud) unsupported(d, "UI buffer bind");
      }
      case glDoEndFrame,
          glClearDepth,
          glDepthMask,
          glDepthFunc,
          NewFrame,
          glLoadIdentity,
          BeginProfile,
          EndProfile -> {}
      default -> unsupported(d, "not implemented");
    }
  }

  private static void unsupported(TextureDraw d, String why) {
    throw new UnsupportedOperationException(d.type + ": " + why);
  }

  static final class Source implements UiFrame.TextureSource {
    final Texture texture;
    int w, h;
    boolean linear, repeat;

    Source(Texture t) {
      texture = t;
    }

    private void inspect() {
      if (w != 0) return;
      withBinding(
          () -> {
            w = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
            h = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
            linear = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER) == GL_LINEAR;
            repeat = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S) == GL_REPEAT;
          });
      if (w <= 0 || h <= 0)
        throw new UnsupportedOperationException(
            "Texture not ready: " + texture.getClass().getName());
    }

    public int width() {
      inspect();
      return w;
    }

    public int height() {
      inspect();
      return h;
    }

    public boolean linear() {
      inspect();
      return linear;
    }

    public boolean repeat() {
      inspect();
      return repeat;
    }

    public boolean dynamic() {
      return texture instanceof VideoTexture;
    }

    public long revision() {
      return revisions.getOrDefault(texture.getTextureId(), 0L);
    }

    private void withBinding(Runnable action) {
      int active = glGetInteger(GL13.GL_ACTIVE_TEXTURE);
      GL13.glActiveTexture(GL13.GL_TEXTURE0);
      int bound = glGetInteger(GL_TEXTURE_BINDING_2D);
      int cached = Texture.lastTextureID;
      try {
        if (texture.getID() == -1) texture.getTextureId().bindalways();
        glBindTexture(GL_TEXTURE_2D, texture.getID());
        action.run();
      } finally {
        glBindTexture(GL_TEXTURE_2D, bound);
        Texture.lastTextureID = cached;
        GL13.glActiveTexture(active);
      }
    }

    void readToPbo(long offset) {
      withBinding(() -> glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, offset));
    }

    public void read(ByteBuffer out) {
      withBinding(
          () -> {
            int pbo = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING),
                alignment = glGetInteger(GL_PACK_ALIGNMENT),
                row = glGetInteger(GL_PACK_ROW_LENGTH),
                sx = glGetInteger(GL_PACK_SKIP_PIXELS),
                sy = glGetInteger(GL_PACK_SKIP_ROWS);
            try {
              glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
              glPixelStorei(GL_PACK_ALIGNMENT, 1);
              glPixelStorei(GL_PACK_ROW_LENGTH, 0);
              glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
              glPixelStorei(GL_PACK_SKIP_ROWS, 0);
              glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, out);
            } finally {
              glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
              glPixelStorei(GL_PACK_ALIGNMENT, alignment);
              glPixelStorei(GL_PACK_ROW_LENGTH, row);
              glPixelStorei(GL_PACK_SKIP_PIXELS, sx);
              glPixelStorei(GL_PACK_SKIP_ROWS, sy);
            }
          });
    }
  }
}
