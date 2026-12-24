// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import org.lwjgl.system.*;

/** Admission for the still-legacy destination, before owning any scene work. */
final class WorldSceneState {
  final int destination, format, w, h, vx, vy, vw, vh, sx, sy, sw, sh, cull, front;
  final TileFrame.State state;
  final SceneFrame.Stencil stencil;

  WorldSceneState() {
    try (var s = MemoryStack.stackPush()) {
      if (glIsEnabled(GL_POLYGON_OFFSET_FILL)
          || glIsEnabled(GL_COLOR_LOGIC_OP)
          || glGetInteger(GL_SAMPLES) > 1
          || glGetInteger(GL_POLYGON_MODE) != GL_FILL)
        throw new IllegalArgumentException("World unsupported raster state");
      var range = s.mallocFloat(2);
      glGetFloatv(GL_DEPTH_RANGE, range);
      if (range.get(0) != 0 || range.get(1) != 1)
        throw new IllegalArgumentException("World depth range");
      destination = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
      var d = DirectModels.depthTarget(destination);
      format = d.format();
      w = d.width();
      h = d.height();
      if (DirectModels.srgbDrawTarget(destination)
          || (format != GL_DEPTH_COMPONENT16
              && format != GL_DEPTH24_STENCIL8
              && format != GL_DEPTH32F_STENCIL8
              && format != GL_DEPTH_COMPONENT32F)
          || !FullFrameMode.roundedCanvasBudget(w, h))
        throw new IllegalArgumentException("World destination format/size");
      stencil = WorldStencil.capture();
      var v = s.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, v);
      vx = v.get(0);
      vy = v.get(1);
      vw = v.get(2);
      vh = v.get(3);
      if (vw < 1 || vh < 1) throw new IllegalArgumentException("World viewport");
      int left = Math.max(0, vx),
          bottom = Math.max(0, vy),
          right = Math.min(w, vx + vw),
          top = Math.min(h, vy + vh);
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        glGetIntegerv(GL_SCISSOR_BOX, v);
        left = Math.max(left, v.get(0));
        bottom = Math.max(bottom, v.get(1));
        right = Math.min(right, v.get(0) + v.get(2));
        top = Math.min(top, v.get(1) + v.get(3));
      }
      sx = left;
      sy = bottom;
      sw = Math.max(0, right - left);
      sh = Math.max(0, top - bottom);
      int eq = glGetInteger(GL_BLEND_EQUATION_RGB);
      if (eq != glGetInteger(GL_BLEND_EQUATION_ALPHA))
        throw new IllegalArgumentException("World separate blend equations");
      var mask = s.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, mask);
      int bits = 0;
      for (int i = 0; i < 4; i++) if (mask.get(i) != 0) bits |= 1 << i;
      state =
          new TileFrame.State(
              glIsEnabled(GL_BLEND),
              glGetInteger(GL_BLEND_SRC_RGB),
              glGetInteger(GL_BLEND_DST_RGB),
              glGetInteger(GL_BLEND_SRC_ALPHA),
              glGetInteger(GL_BLEND_DST_ALPHA),
              eq,
              bits,
              glIsEnabled(GL_DEPTH_TEST),
              glGetBoolean(GL_DEPTH_WRITEMASK),
              glGetInteger(GL_DEPTH_FUNC),
              false);
      cull =
          !glIsEnabled(GL_CULL_FACE)
              ? 0
              : glGetInteger(GL_CULL_FACE_MODE) == GL_FRONT
                  ? 1
                  : glGetInteger(GL_CULL_FACE_MODE) == GL_BACK ? 2 : 3;
      front = glGetInteger(GL_FRONT_FACE) == GL_CCW ? 1 : 0;
    }
  }

  ActorBatchPacket.Contract contract() {
    return new ActorBatchPacket.Contract(destination, format, w, h, vx, vy, vw, vh);
  }

  boolean submit(SceneFrame frame, String kind) {
    return submit(frame, kind, 0, 0, false);
  }

  boolean submit(SceneFrame frame, String kind, int x, int y, boolean style) {
    frame.sx = Math.max(0, sx - x);
    frame.sy = Math.max(0, sy - y);
    frame.sw = Math.max(0, Math.min(x + frame.width, sx + sw) - x - frame.sx);
    frame.sh = Math.max(0, Math.min(y + frame.height, sy + sh) - y - frame.sy);
    if (frame.sw == 0 || frame.sh == 0) return true;
    try (var batch = new ActorBatchPacket(contract())) {
      batch.add(frame, x, y, style);
      return OwnedWorldSession.geometry(batch, kind);
    }
  }
}
