// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.io.*;
import java.util.*;

/** Synthetic PNG preflight only. No asset decoding or wheel rendering. */
public final class NonpackedGrayPngTest {
  private static byte[] png(int depth, int color, int extra) throws IOException {
    return png(128, 128, depth, color, 0, 0, 0, extra, true, 0);
  }

  private static DirectAssetSources.PngShape parse(byte[] png, boolean nonpacked)
      throws IOException {
    return DirectAssetSources.preflight(new ByteArrayInputStream(png), nonpacked);
  }

  private static void rejected(byte[] png, boolean nonpacked) throws IOException {
    try {
      parse(png, nonpacked);
    } catch (IOException expected) {
      return;
    }
    throw new AssertionError("Unexpected admission");
  }

  public static void main(String[] args) throws Exception {
    parser();
    var gray = png(8, 0, 0);
    if (!parse(gray, true).equals(parse(png(8, 6, 0), true)))
      throw new AssertionError("Gray restoration must reserve the same RGBA decoder footprint");
    rejected(gray, false);
    rejected(png(16, 0, 0), true);
    rejected(png(8, 3, 0), true);
    rejected(png(8, 0, 0x6163544c), true);
    System.out.println("NONPACKED GRAY PNG PASS baseParser=true newCases=5");
  }

  interface Action {
    void run() throws Exception;
  }

  static void check(boolean value, String reason) {
    if (!value) throw new AssertionError(reason);
  }

  static void rejects(Action action, String message) throws Exception {
    boolean rejected = false;
    try {
      action.run();
    } catch (IOException
        | IllegalArgumentException
        | IllegalStateException
        | ArithmeticException expected) {
      rejected = true;
    }
    check(rejected, message);
  }

  static void chunk(DataOutputStream out, int type, byte[] payload) throws IOException {
    out.writeInt(payload.length);
    out.writeInt(type);
    out.write(payload);
    out.writeInt(0);
  }

  static byte[] header(
      int w, int h, int depth, int color, int compression, int filter, int interlace)
      throws IOException {
    var bytes = new ByteArrayOutputStream();
    var out = new DataOutputStream(bytes);
    out.writeInt(w);
    out.writeInt(h);
    out.writeByte(depth);
    out.writeByte(color);
    out.writeByte(compression);
    out.writeByte(filter);
    out.writeByte(interlace);
    return bytes.toByteArray();
  }

  static byte[] png(
      int w,
      int h,
      int depth,
      int color,
      int compression,
      int filter,
      int interlace,
      int extra,
      boolean data,
      int endLength)
      throws IOException {
    var bytes = new ByteArrayOutputStream();
    var out = new DataOutputStream(bytes);
    out.write(new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10});
    chunk(out, 0x49484452, header(w, h, depth, color, compression, filter, interlace));
    if (extra != 0) chunk(out, extra, new byte[0]);
    if (data) chunk(out, 0x49444154, new byte[] {1, 2, 3});
    chunk(out, 0x49454e44, new byte[endLength]);
    return bytes.toByteArray();
  }

  static byte[] png(int w, int h) throws IOException {
    return png(w, h, 8, 6, 0, 0, 0, 0, true, 0);
  }

  static DirectAssetSources.PngShape parse(byte[] bytes) throws IOException {
    return DirectAssetSources.preflight(new ByteArrayInputStream(bytes));
  }

  static long fullBytes(int w, int h) {
    long bytes = 0;
    for (; ; ) {
      bytes += (long) w * h * 4;
      if (w == 1 && h == 1) return bytes;
      w = Math.max(1, w >> 1);
      h = Math.max(1, h >> 1);
    }
  }

  static void parser() throws Exception {
    // Deliberately dummy IDAT/CRC bytes: these fixtures exercise preflight,
    // never assert that a decoder would accept or reproduce their pixels.
    var shape = parse(png(513, 17));
    check(
        shape.width() == 513
            && shape.height() == 17
            && shape.widthHw() == 1024
            && shape.heightHw() == 32
            && shape.levels() == 11
            && shape.bytes() == fullBytes(1024, 32),
        "Non-power-of-two padded PNG preflight differs");
    var axis = parse(png(1, 2, 8, 2, 0, 0, 1, 0, true, 0));
    check(
        axis.widthHw() == 1 && axis.heightHw() == 2 && axis.levels() == 2 && axis.bytes() == 12,
        "One-axis RGB/interlaced source shape differs");
    var largest = parse(png(8192, 512));
    check(
        largest.bytes() == fullBytes(8192, 512) && largest.bytes() <= DirectAssetSources.MAX_SOURCE,
        "Largest four-megapixel rectangular native chain rejected");
    for (int[] dimensions :
        new int[][] {
          {0, 16},
          {16, 0},
          {-1, 16},
          {16, -1},
          {Integer.MAX_VALUE, 16},
          {16, Integer.MAX_VALUE},
          {8193, 2},
          {2, 8193},
          {4096, 4096},
          {1, 1}
        }) {
      rejects(
          () -> parse(png(dimensions[0], dimensions[1])),
          "Unbounded/overflowing/one-level PNG dimensions admitted");
    }
    for (int[] format :
        new int[][] {
          {16, 6, 0, 0, 0}, {8, 3, 0, 0, 0}, {8, 6, 1, 0, 0}, {8, 6, 0, 1, 0}, {8, 6, 0, 0, 2}
        }) {
      rejects(
          () ->
              parse(png(16, 16, format[0], format[1], format[2], format[3], format[4], 0, true, 0)),
          "Unsupported PNG decoder shape/type admitted");
    }
    for (int type : new int[] {0x6163544c, 0x6663544c, 0x66644154, 0x49484452}) {
      rejects(
          () -> parse(png(16, 16, 8, 6, 0, 0, 0, type, true, 0)),
          "Animated PNG/duplicate original header admitted");
    }
    rejects(() -> parse(png(16, 16, 8, 6, 0, 0, 0, 0, false, 0)), "PNG without IDAT admitted");
    rejects(() -> parse(png(16, 16, 8, 6, 0, 0, 0, 0, true, 1)), "Nonempty IEND admitted");
    byte[] signature = png(16, 16);
    signature[0] = 0;
    rejects(() -> parse(signature), "Foreign signature admitted");
    byte[] truncated = png(16, 16);
    rejects(() -> parse(Arrays.copyOf(truncated, 20)), "Truncated PNG header admitted");
    for (int length : new int[] {-1, (int) DirectAssetSources.MAX_SOURCE}) {
      var bytes = new ByteArrayOutputStream();
      bytes.write(Arrays.copyOf(png(16, 16), 33));
      var out = new DataOutputStream(bytes);
      out.writeInt(length);
      out.writeInt(0x49444154);
      byte[] encoded = bytes.toByteArray();
      rejects(() -> parse(encoded), "Unsigned/cumulative encoded chunk budget overflow admitted");
    }
    var bytes = new ByteArrayOutputStream();
    var out = new DataOutputStream(bytes);
    out.write(Arrays.copyOf(png(16, 16), 33));
    chunk(out, 0x49444154, new byte[32771]);
    chunk(out, 0x49454e44, new byte[0]);
    final int[] maximum = {0};
    var input =
        new ByteArrayInputStream(bytes.toByteArray()) {
          @Override
          public synchronized int read(byte[] target, int offset, int length) {
            maximum[0] = Math.max(maximum[0], length);
            return super.read(target, offset, length);
          }
        };
    check(
        DirectAssetSources.preflight(input).widthHw() == 16
            && maximum[0] <= 8192
            && input.available() == 0,
        "Preflight retained an encoded chunk or used unbounded scratch reads");
  }
}
