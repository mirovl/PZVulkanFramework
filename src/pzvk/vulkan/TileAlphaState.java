// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;

/**
 * Exact, bounded fixed-function alpha profiles in unused push-flag bits. Old bit 256 still means
 * GREATER 0. No float quantization or ABI change.
 */
final class TileAlphaState {
  static long extendedDraws, rejected;

  private TileAlphaState() {}

  static boolean enabled() {
    return FullFrameMode.enabled()
        && !"false".equalsIgnoreCase(System.getProperty("pz.vulkan.tileAlphaState", "true"));
  }

  static int flags(boolean active, int function, float reference) {
    if (!active) return 0;
    if (function == GL_GREATER && reference == 0) return 256;
    if (!enabled()) throw reject(function, reference, "extended profile disabled");
    if (!Float.isFinite(reference)) throw reject(function, reference, "nonfinite reference");
    // glAlphaFunc clamps its reference to [0,1] before the comparison. The
    // command-stream value may still be unclamped; use the same clamp here.
    float value = Math.max(0, Math.min(1, reference));
    int ref =
        value == 0
            ? 0
            : Float.floatToIntBits(value) == Float.floatToIntBits(.02f)
                ? 1
                : Float.floatToIntBits(value) == Float.floatToIntBits(.1f)
                    ? 2
                    : Float.floatToIntBits(value) == Float.floatToIntBits(.5f)
                        ? 3
                        : value == 1 ? 4 : -1;
    int compare =
        switch (function) {
          case GL_GREATER -> 0;
          case GL_LESS -> 1;
          case GL_EQUAL -> 2;
          case GL_LEQUAL -> 3;
          case GL_NOTEQUAL -> 4;
          case GL_GEQUAL -> 5;
          case GL_ALWAYS -> 6;
          case GL_NEVER -> 7;
          default -> -1;
        };
    if (ref < 0 || compare < 0) throw reject(function, reference, "unqualified function/reference");
    return 256 | (compare << 9) | (ref << 12);
  }

  private static UnsupportedOperationException reject(int function, float reference, String why) {
    rejected++;
    return new UnsupportedOperationException(
        "tile alpha test func=" + function + " ref=" + reference + ": " + why);
  }

  static void captured(int flags) {
    if ((flags & ~256) != 0) extendedDraws++;
  }

  static String stats() {
    return "tileAlphaExtendedDraws=" + extendedDraws + " tileAlphaRejected=" + rejected;
  }
}
