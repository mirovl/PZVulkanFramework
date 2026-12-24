// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;

/** Read this frame, not GL_FRONT left selected by Core.TakeScreenshot/thumbnail capture. */
final class WorldFrameCapture {
  static void readPixels(int x, int y, int width, int height, int format, int type, long offset) {
    int saved = glGetInteger(GL_READ_BUFFER);
    try {
      glReadBuffer(glGetBoolean(GL_DOUBLEBUFFER) ? GL_BACK : GL_FRONT);
      glReadPixels(x, y, width, height, format, type, offset);
    } finally {
      glReadBuffer(saved);
    }
  }

  private WorldFrameCapture() {}
}
