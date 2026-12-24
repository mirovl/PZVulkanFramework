// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL45.*;

import org.lwjgl.opengl.GL;

/** A recorded chunk targets its own FBO, which vanilla binds after capture. */
final class TileStencilTarget {
  static long acceptedFrames, acceptedDraws;
  static int firstFramebuffer, firstOuterFramebuffer;

  private TileStencilTarget() {}

  static void requireAbsent(int framebuffer, int colorTexture, int depthTexture) {
    if (!FullFrameMode.enabled() || framebuffer <= 0 || colorTexture <= 0 || depthTexture <= 0) {
      throw unsupported("unknown or disabled");
    }
    var capabilities = GL.getCapabilities();
    if (capabilities.glCheckNamedFramebufferStatus == 0
        || capabilities.glGetNamedFramebufferAttachmentParameteriv == 0) {
      throw unsupported("named queries unavailable");
    }
    if (!glIsFramebuffer(framebuffer)
        || glCheckNamedFramebufferStatus(framebuffer, GL_DRAW_FRAMEBUFFER)
            != GL_FRAMEBUFFER_COMPLETE) {
      throw unsupported("invalid or incomplete FBO " + framebuffer);
    }
    int type =
        attachment(framebuffer, GL_STENCIL_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
    if (type != GL_NONE) {
      throw unsupported("FBO " + framebuffer + " has stencil attachment type " + type);
    }
    if (!textureMatches(framebuffer, GL_COLOR_ATTACHMENT0, colorTexture)
        || !textureMatches(framebuffer, GL_DEPTH_ATTACHMENT, depthTexture)) {
      throw unsupported("FBO " + framebuffer + " attachment identity");
    }
  }

  private static boolean textureMatches(int framebuffer, int point, int texture) {
    return attachment(framebuffer, point, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE) == GL_TEXTURE
        && attachment(framebuffer, point, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME) == texture
        && attachment(framebuffer, point, GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL) == 0
        && attachment(framebuffer, point, GL_FRAMEBUFFER_ATTACHMENT_LAYERED) == GL_FALSE;
  }

  private static int attachment(int framebuffer, int point, int parameter) {
    return glGetNamedFramebufferAttachmentParameteri(framebuffer, point, parameter);
  }

  private static UnsupportedOperationException unsupported(String detail) {
    return new UnsupportedOperationException("stencil comparison: chunk target " + detail);
  }

  static void captured(int framebuffer, int draws) {
    if (acceptedFrames++ == 0) {
      firstFramebuffer = framebuffer;
      firstOuterFramebuffer = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    }
    acceptedDraws += draws;
  }

  static String stats() {
    return "chunkStencilAbsentFrames="
        + acceptedFrames
        + " chunkStencilAbsentDraws="
        + acceptedDraws
        + " firstChunkFramebuffer="
        + firstFramebuffer
        + " firstOuterFramebuffer="
        + firstOuterFramebuffer;
  }
}
