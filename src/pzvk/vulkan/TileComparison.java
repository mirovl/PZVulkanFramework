// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.ByteBuffer;

/** Compare the union of occupied color/depth pixels, never dilute errors with cache padding. */
final class TileComparison {
  record Result(int covered, int colorErrors, int depthErrors, int bad, int invalid) {
    double fraction() {
      return covered == 0 ? 0 : bad / (double) covered;
    }

    boolean accepted() {
      return invalid == 0 && fraction() <= 0.002;
    }
  }

  static Result compare(ByteBuffer a, ByteBuffer az, ByteBuffer b, ByteBuffer bz, int pixels) {
    int covered = 0, colors = 0, depths = 0, bad = 0, invalidCount = 0;
    for (int p = 0; p < pixels; p++) {
      int off = p * 4, aa = a.get(off + 3) & 255, ba = b.get(off + 3) & 255;
      float ad = az.getFloat(off), bd = bz.getFloat(off);
      boolean invalid =
          !Float.isFinite(ad) || !Float.isFinite(bd) || ad < 0 || ad > 1 || bd < 0 || bd > 1;
      if (aa == 0 && ba == 0 && ad == 1 && bd == 1 && !invalid) continue;
      covered++;
      if (invalid) invalidCount++;
      boolean ce = Math.abs(aa - ba) > 3, de = invalid || Math.abs(ad - bd) > 0.00002f;
      if (aa > 0 || ba > 0)
        for (int ch = 0; ch < 3; ch++)
          if (Math.abs((a.get(off + ch) & 255) - (b.get(off + ch) & 255)) > 3) ce = true;
      if (ce) colors++;
      if (de) depths++;
      if (ce || de) bad++;
    }
    return new Result(covered, colors, depths, bad, invalidCount);
  }
}
