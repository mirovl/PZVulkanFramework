// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.Arrays;
import java.util.zip.DataFormatException;
import java.util.zip.Deflater;
import java.util.zip.Inflater;

/** Bounded lossless storage of original native R8 upload bytes. No GL or GPU. */
final class R8DepthCodec {
  static final int MAX_BYTES = 32768, MAX_STEPS = 64;

  static final class Encoded {
    private final int length;
    private final byte[] bytes;

    /** Package access permits malformed metadata/payload controls in CPU tests. */
    Encoded(int length, byte[] bytes) {
      if (bytes != null && bytes.length > MAX_BYTES) throw invalid("encoded byte budget");
      this.length = length;
      this.bytes = bytes == null ? null : bytes.clone();
    }

    private Encoded(int length, byte[] bytes, int used) {
      this.length = length;
      this.bytes = Arrays.copyOf(bytes, used);
    }

    int length() {
      return length;
    }

    int encodedBytes() {
      return bytes == null ? 0 : bytes.length;
    }

    byte[] bytes() {
      return bytes == null ? null : bytes.clone();
    }
  }

  private R8DepthCodec() {}

  private static IllegalArgumentException invalid(String reason) {
    return new IllegalArgumentException("R8 depth archive " + reason);
  }

  /** Unhelpful compression leaves the caller's existing eviction path intact. */
  static Encoded encode(byte[] raw) {
    if (raw == null || raw.length < 1 || raw.length > MAX_BYTES) return null;
    byte[] output = new byte[raw.length];
    var deflater = new Deflater(1, false);
    try {
      deflater.setInput(raw);
      deflater.finish();
      int used = 0;
      for (int step = 0; step < MAX_STEPS && !deflater.finished(); step++) {
        if (used == output.length) return null;
        int count = deflater.deflate(output, used, output.length - used);
        if (count <= 0) return null;
        used += count;
      }
      if (!deflater.finished() || used < 1 || used >= raw.length) return null;
      return new Encoded(raw.length, output, used);
    } finally {
      deflater.end();
    }
  }

  /** Decode only one complete zlib stream to its exact certified byte count. */
  static byte[] decode(Encoded encoded) {
    if (encoded == null
        || encoded.length < 1
        || encoded.length > MAX_BYTES
        || encoded.bytes == null
        || encoded.bytes.length < 1
        || encoded.bytes.length >= encoded.length
        || encoded.bytes.length > MAX_BYTES) throw invalid("dimensions or encoded byte budget");
    byte[] output = new byte[encoded.length];
    var inflater = new Inflater(false);
    try {
      inflater.setInput(encoded.bytes);
      int used = 0;
      for (int step = 0; step < MAX_STEPS && !inflater.finished(); step++) {
        int before = inflater.getRemaining();
        boolean full = used == output.length;
        // A full output may still need its stream trailer consumed.
        // Probe using its first byte: producing anything rejects this
        // result, so no overwritten array can escape to a consumer.
        int count = inflater.inflate(output, full ? 0 : used, full ? 1 : output.length - used);
        if (full && count != 0) throw invalid("decoded length exceeded");
        if (!full) used += count;
        if (inflater.finished()) break;
        if (inflater.needsDictionary() || inflater.needsInput())
          throw invalid("incomplete stream or dictionary");
        if (count == 0 && inflater.getRemaining() == before) throw invalid("stalled stream");
      }
      if (!inflater.finished() || used != output.length || inflater.getRemaining() != 0)
        throw invalid("incomplete, revised length or trailing stream");
      return output;
    } catch (DataFormatException error) {
      throw new IllegalArgumentException("R8 depth archive malformed zlib stream", error);
    } finally {
      inflater.end();
    }
  }
}
