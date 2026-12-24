// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.List;

/** Conservative pixel coverage. The original viewport/projection is never rescaled. */
record ChunkSceneRegion(int x, int y, int w, int h) {
  // Reduced bandwidth did not improve frame times on the measured GPU. Keep the
  // independently testable experiment opt-in instead of changing existing users.
  static final boolean ENABLED =
      Boolean.parseBoolean(System.getProperty("pz.vulkan.sceneRegions", "false"));

  long pixels() {
    return (long) w * h;
  }

  boolean empty() {
    return w == 0 || h == 0;
  }

  static ChunkSceneRegion full(int w, int h) {
    return new ChunkSceneRegion(0, 0, w, h);
  }

  static ChunkSceneRegion bounds(List<ChunkSceneGpu.Draw> draws, int width, int height) {
    int left = width, bottom = height, right = 0, top = 0;
    for (var draw : draws) {
      var q = draw.quad();
      float[] p = q.positions(), m = draw.matrix();
      // Stock caches use an affine screen projection. Unusual mod projections
      // keep the original full-frame route, including near-plane crossings.
      if (m[3] != 0 || m[7] != 0) return full(width, height);
      double minX = Double.POSITIVE_INFINITY, minY = minX, maxX = -minX, maxY = -minX;
      for (int i = 0; i < p.length; i += 2) {
        double px = p[i], py = p[i + 1], cw = m[3] * px + m[7] * py + m[15];
        // Perspective crossing/non-finite matrices cannot safely use a corner AABB.
        if (!Double.isFinite(cw) || cw <= 0) return full(width, height);
        double roundX =
            (Math.abs(m[0] * px) + Math.abs(m[4] * py) + Math.abs(m[12])) * width / cw * 1e-6;
        double roundY =
            (Math.abs(m[1] * px) + Math.abs(m[5] * py) + Math.abs(m[13])) * height / cw * 1e-6;
        if (roundX > 1 || roundY > 1) return full(width, height);
        double x = ((m[0] * px + m[4] * py + m[12]) / cw + 1) * width * .5;
        double y = ((m[1] * px + m[5] * py + m[13]) / cw + 1) * height * .5;
        if (!Double.isFinite(x) || !Double.isFinite(y)) return full(width, height);
        minX = Math.min(minX, x);
        maxX = Math.max(maxX, x);
        minY = Math.min(minY, y);
        maxY = Math.max(maxY, y);
      }
      // Extra pixels cover floating-point projection/rasterization rounding. Clip to scissor.
      int l = (int) Math.max(0, Math.min(width, Math.floor(minX) - 2));
      int b = (int) Math.max(0, Math.min(height, Math.floor(minY) - 2));
      int r = (int) Math.max(0, Math.min(width, Math.ceil(maxX) + 2));
      int t = (int) Math.max(0, Math.min(height, Math.ceil(maxY) + 2));
      l = Math.max(l, q.scissorX());
      b = Math.max(b, q.scissorY());
      r = (int) Math.min(r, (long) q.scissorX() + q.scissorW());
      t = (int) Math.min(t, (long) q.scissorY() + q.scissorH());
      if (r <= l || t <= b) continue;
      left = Math.min(left, l);
      bottom = Math.min(bottom, b);
      right = Math.max(right, r);
      top = Math.max(top, t);
    }
    if (right <= left || top <= bottom) return new ChunkSceneRegion(0, 0, 0, 0);
    // Keep packed rows and image offsets tile-aligned. Narrow, odd-width rows
    // can be slower than a full image on the GL/Vulkan transfer path.
    left &= ~31;
    bottom &= ~31;
    right = Math.min(width, (right + 31) & ~31);
    top = Math.min(height, (top + 31) & ~31);
    return new ChunkSceneRegion(left, bottom, right - left, top - bottom);
  }
}
