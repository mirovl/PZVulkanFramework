// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.ByteBuffer;
import java.util.Arrays;

/** Conservative per-bone bounds. Only the model's screen region crosses API ownership. */
final class ModelRegion {
  record Rect(int x, int y, int width, int height) {}

  static float[] bounds(ByteBuffer vertices) {
    float[] b = new float[61 * 6];
    for (int i = 0; i < 61; i++) {
      Arrays.fill(b, i * 6, i * 6 + 3, Float.POSITIVE_INFINITY);
      Arrays.fill(b, i * 6 + 3, i * 6 + 6, Float.NEGATIVE_INFINITY);
    }
    for (int p = 0; p < vertices.limit(); p += 64) {
      add(b, 60, vertices, p);
      float total = 0;
      for (int j = 0; j < 4; j++) {
        float weight = vertices.getFloat(p + 32 + j * 4);
        if (weight < 0) return null;
        total += weight;
        if (weight > 0) add(b, (int) vertices.getFloat(p + 48 + j * 4), vertices, p);
      }
      // Convex bone bounds are valid only for normalized, nonnegative weights.
      if (Math.abs(total - 1) > 0.00001f) return null;
    }
    return b;
  }

  private static void add(float[] b, int bone, ByteBuffer v, int p) {
    int a = bone * 6;
    for (int c = 0; c < 3; c++) {
      float x = v.getFloat(p + c * 4);
      b[a + c] = Math.min(b[a + c], x);
      b[a + c + 3] = Math.max(b[a + c + 3], x);
    }
  }

  static Rect select(
      float[] bounds,
      SceneFrame.Material material,
      int vx,
      int vy,
      int vw,
      int vh,
      int fw,
      int fh) {
    double minX = vx, minY = vy, maxX = (double) vx + vw, maxY = (double) vy + vh;
    float[] m = material.values;
    boolean skin = m[1043] > .5f;
    if (bounds != null) {
      double bx = Double.POSITIVE_INFINITY, by = bx, ex = Double.NEGATIVE_INFINITY, ey = ex;
      boolean valid = true;
      for (int bone = skin ? 0 : 60; bone < (skin ? 60 : 61) && valid; bone++) {
        int b = bone * 6;
        if (!Float.isFinite(bounds[b])) continue;
        int t = skin ? 32 + 16 * bone : 16;
        for (int corner = 0; corner < 8; corner++) {
          double x = bounds[b + ((corner & 1) != 0 ? 3 : 0)],
              y = bounds[b + 1 + ((corner & 2) != 0 ? 3 : 0)],
              z = bounds[b + 2 + ((corner & 4) != 0 ? 3 : 0)];
          double wx = (m[t] * x + m[t + 4] * y + m[t + 8] * z + m[t + 12]) * m[1040],
              wy = (m[t + 1] * x + m[t + 5] * y + m[t + 9] * z + m[t + 13]) * m[1040],
              wz = (m[t + 2] * x + m[t + 6] * y + m[t + 10] * z + m[t + 14]) * m[1040],
              ww = m[t + 3] * x + m[t + 7] * y + m[t + 11] * z + m[t + 15];
          double cw = m[3] * wx + m[7] * wy + m[11] * wz + m[15] * ww;
          if (cw <= 0.00001) {
            valid = false;
            break;
          }
          double sx = vx + ((m[0] * wx + m[4] * wy + m[8] * wz + m[12] * ww) / cw + 1) * vw * .5,
              sy = vy + ((m[1] * wx + m[5] * wy + m[9] * wz + m[13] * ww) / cw + 1) * vh * .5;
          bx = Math.min(bx, sx);
          by = Math.min(by, sy);
          ex = Math.max(ex, sx);
          ey = Math.max(ey, sy);
        }
      }
      if (valid
          && Double.isFinite(bx)
          && Double.isFinite(by)
          && Double.isFinite(ex)
          && Double.isFinite(ey)) {
        minX = Math.max(minX, Math.floor(bx) - 3);
        minY = Math.max(minY, Math.floor(by) - 3);
        maxX = Math.min(maxX, Math.ceil(ex) + 3);
        maxY = Math.min(maxY, Math.ceil(ey) + 3);
      }
    }
    int x = (int) Math.max(0, minX),
        y = (int) Math.max(0, minY),
        right = (int) Math.min(fw, maxX),
        top = (int) Math.min(fh, maxY);
    if (right <= x || top <= y) return null;
    int w = Math.min(fw, pot(right - x)), h = Math.min(fh, pot(top - y));
    x = Math.min(x, fw - w);
    y = Math.min(y, fh - h);
    return new Rect(x, y, w, h);
  }

  static void crop(SceneFrame.Material material, int vx, int vy, int vw, int vh, Rect r) {
    float sx = (float) vw / r.width,
        sy = (float) vh / r.height,
        tx = (2f * (vx - r.x) + vw - r.width) / r.width,
        ty = (2f * (vy - r.y) + vh - r.height) / r.height;
    float[] m = material.values;
    for (int col = 0; col < 4; col++) {
      int i = col * 4;
      m[i] = m[i] * sx + m[i + 3] * tx;
      m[i + 1] = m[i + 1] * sy + m[i + 3] * ty;
    }
  }

  private static int pot(int n) {
    return n <= 1 ? 1 : Integer.highestOneBit(n - 1) << 1;
  }

  private ModelRegion() {}
}
