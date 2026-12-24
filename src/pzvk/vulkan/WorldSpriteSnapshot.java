// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;

/** Immutable CPU ring data, captured only while the game's mapping is still valid. */
final class WorldSpriteSnapshot {
  static final int STRIDE = 36, MAX_BYTES = 8 * 1024 * 1024;
  final Object ring;
  final int sequence, vertices, indices;
  private final byte[] vertexBytes, indexBytes;

  WorldSpriteSnapshot(
      Object ring, int sequence, ByteBuffer v, int vertices, ByteBuffer i, int indices) {
    long vb = (long) vertices * STRIDE, ib = (long) indices * 2;
    if (ring == null
        || sequence < 0
        || vertices < 0
        || vertices > 65536
        || indices < 0
        || vb + ib > MAX_BYTES
        || v == null
        || i == null
        || vb > v.limit()
        || ib > i.limit()) throw new IllegalArgumentException("Sprite snapshot bounds");
    this.ring = ring;
    this.sequence = sequence;
    this.vertices = vertices;
    this.indices = indices;
    vertexBytes = new byte[(int) vb];
    indexBytes = new byte[(int) ib];
    v.duplicate().position(0).get(vertexBytes);
    i.duplicate().position(0).get(indexBytes);
  }

  int bytes() {
    return vertexBytes.length + indexBytes.length;
  }

  ByteBuffer decode(int start, int length, int first, int end) {
    return decode(start, length, first, end, 0);
  }

  ByteBuffer decode(int start, int length, int first, int end, int extraUvMask) {
    if ((extraUvMask & ~3) != 0) throw new IllegalArgumentException("Sprite extra UV mask");
    long last = (long) start + length, count = (long) end - first;
    if (start < 0
        || length < 1
        || last > vertices
        || first < 0
        || end > indices
        || count < 1
        || count % 3 != 0
        || count * 64 > 16 * 1024 * 1024) throw new IllegalArgumentException("Sprite run bounds");
    var v = ByteBuffer.wrap(vertexBytes).order(ByteOrder.nativeOrder());
    var i = ByteBuffer.wrap(indexBytes).order(ByteOrder.nativeOrder());
    var out = ByteBuffer.allocate((int) count * 64).order(ByteOrder.nativeOrder());
    for (int n = first; n < end; n++) {
      int index = Short.toUnsignedInt(i.getShort(n * 2));
      if (index < start || index >= last)
        throw new IllegalArgumentException("Sprite index outside run");
      int at = index * STRIDE;
      for (int k = 0; k < 2; k++) {
        float f = v.getFloat(at + k * 4);
        if (!Float.isFinite(f)) throw new IllegalArgumentException("Sprite nonfinite position");
        out.putFloat(f);
      }
      out.putFloat(0);
      out.putFloat(0).putFloat(0).putFloat(0);
      for (int k = 0; k < 2; k++) {
        float f = v.getFloat(at + 8 + k * 4);
        if (!Float.isFinite(f)) throw new IllegalArgumentException("Sprite nonfinite UV");
        out.putFloat(f);
      }
      for (int k = 0; k < 4; k++) out.putFloat((v.get(at + 16 + k) & 255) / 255f);
      for (int k = 0; k < 4; k++) {
        float f = 0;
        if ((extraUvMask & (k < 2 ? 1 : 2)) != 0) {
          f = v.getFloat(at + 20 + k * 4);
          if (!Float.isFinite(f)) throw new IllegalArgumentException("Sprite nonfinite extra UV");
        }
        out.putFloat(f);
      }
    }
    return out.flip();
  }
}
