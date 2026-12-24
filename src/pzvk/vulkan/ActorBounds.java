// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.util.Arrays;

/** Static geometry has no normalized skin weights. Its bounds use positions only. */
final class ActorBounds {
  static float[] snapshot(ByteBuffer vertices, boolean skinned) {
    if (skinned) return ModelRegion.bounds(vertices);
    float[] bounds = new float[61 * 6];
    for (int i = 0; i < 61; i++) {
      Arrays.fill(bounds, i * 6, i * 6 + 3, Float.POSITIVE_INFINITY);
      Arrays.fill(bounds, i * 6 + 3, i * 6 + 6, Float.NEGATIVE_INFINITY);
    }
    for (int at = vertices.position(); at < vertices.limit(); at += 64)
      for (int c = 0; c < 3; c++) {
        float value = vertices.getFloat(at + c * 4);
        if (!Float.isFinite(value)) return null;
        bounds[360 + c] = Math.min(bounds[360 + c], value);
        bounds[363 + c] = Math.max(bounds[363 + c], value);
      }
    return bounds;
  }
}
