// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.security.*;
import java.util.*;

/**
 * Immutable geometry digest plus exact state and identity comparisons. No retained vertex buffers.
 */
final class ChunkFingerprint {
  final byte[] geometry;
  final List<Draw> draws = new ArrayList<>();
  final List<Source> sources = new ArrayList<>();

  record Source(Object key, ChunkAssets.Stamp stamp) {}

  record Draw(
      int first,
      int count,
      Object texture,
      Object depth,
      Object mask,
      TileFrame.State state,
      int shader,
      int z,
      int from,
      int to,
      int[] matrix) {}

  ChunkFingerprint(TileFrame frame) {
    try {
      var hash = MessageDigest.getInstance("SHA-256");
      hash.update(frame.vertices.duplicate());
      geometry = hash.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new AssertionError(e);
    }
    for (var d : frame.draws) {
      int[] m = new int[d.matrix().length];
      for (int i = 0; i < m.length; i++) m[i] = Float.floatToRawIntBits(d.matrix()[i]);
      draws.add(
          new Draw(
              d.first(),
              d.count(),
              d.texture(),
              d.depth(),
              d.mask(),
              d.state(),
              d.shader(),
              Float.floatToRawIntBits(d.z()),
              Float.floatToRawIntBits(d.from()),
              Float.floatToRawIntBits(d.to()),
              m));
    }
    for (var e : frame.textures.entrySet()) {
      if (e.getValue().dynamic()) throw new UnsupportedOperationException("dynamic chunk resource");
      sources.add(new Source(e.getKey(), ChunkAssets.Stamp.of(e.getValue())));
    }
  }

  boolean same(ChunkFingerprint b) {
    if (b == null
        || !Arrays.equals(geometry, b.geometry)
        || draws.size() != b.draws.size()
        || sources.size() != b.sources.size()) return false;
    for (int i = 0; i < sources.size(); i++) {
      var x = sources.get(i);
      var y = b.sources.get(i);
      if (x.key != y.key || !x.stamp.equals(y.stamp)) return false;
    }
    for (int i = 0; i < draws.size(); i++) {
      var x = draws.get(i);
      var y = b.draws.get(i);
      if (x.first != y.first
          || x.count != y.count
          || x.texture != y.texture
          || x.depth != y.depth
          || x.mask != y.mask
          || !x.state.equals(y.state)
          || x.shader != y.shader
          || x.z != y.z
          || x.from != y.from
          || x.to != y.to
          || !Arrays.equals(x.matrix, y.matrix)) return false;
    }
    return true;
  }
}
