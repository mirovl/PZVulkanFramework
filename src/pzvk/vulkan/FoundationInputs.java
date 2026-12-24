// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.io.*;
import java.nio.*;
import java.nio.file.*;
import java.util.*;
import javax.imageio.ImageIO;

/**
 * CPU loading boundary. Call on an asset worker, then hand the immutable result to FoundationQueue.
 */
public final class FoundationInputs {
  private FoundationInputs() {}

  public static Texture png(Ref ref, Path path, boolean linear, boolean repeat) throws IOException {
    if (Files.size(path) > 64L * 1024 * 1024) throw new IOException("Encoded image budget");
    // FileImageInputStream avoids ImageIO's disk-cache temp files.
    try (var in = new javax.imageio.stream.FileImageInputStream(path.toFile())) {
      var readers = ImageIO.getImageReaders(in);
      if (!readers.hasNext()) throw new IOException("Unsupported image");
      var reader = readers.next();
      try {
        if (!reader.getFormatName().equalsIgnoreCase("png")) throw new IOException("Expected PNG");
        reader.setInput(in, true, true);
        int w = reader.getWidth(0), h = reader.getHeight(0);
        dimensions(w, h);
        if ((long) w * h * 4 > MAX_UPLOAD) throw new IOException("Decoded image budget");
        var image = reader.read(0);
        byte[] rgba = new byte[w * h * 4];
        int at = 0;
        // PNG texture channels are data, not display colors. getRGB() applies a gray -> sRGB
        // conversion for grayscale PNGs (e.g. 128 becomes 188), unlike the game decoder.
        var cm = image.getColorModel();
        var raster = image.getRaster();
        int colors = cm.getNumColorComponents();
        if ((colors != 1 && colors != 3) || cm.isAlphaPremultiplied())
          throw new IOException("Unsupported PNG color model");
        int[] components = new int[cm.getNumComponents()];
        Object pixel = null;
        for (int y = 0; y < h; y++)
          for (int x = 0; x < w; x++) {
            pixel = raster.getDataElements(x, y, pixel);
            cm.getComponents(pixel, components, 0);
            for (int channel = 0; channel < 3; channel++) {
              int band = colors == 1 ? 0 : channel;
              rgba[at++] = (byte) channel8(components[band], cm.getComponentSize(band));
            }
            rgba[at++] =
                (byte)
                    (cm.hasAlpha()
                        ? channel8(components[colors], cm.getComponentSize(colors))
                        : 255);
          }
        return new Texture(ref, w, h, linear, repeat, List.of(rgba));
      } finally {
        reader.dispose();
      }
    }
  }

  private static int channel8(int value, int bits) throws IOException {
    if (bits < 1 || bits > 16) throw new IOException("PNG channel precision");
    int max = (1 << bits) - 1;
    return (value * 255 + max / 2) / max;
  }

  /** Snapshot decoded indexed geometry before a game loader creates any VBO. */
  public static Mesh staticMesh(
      Ref ref,
      FloatBuffer positions,
      FloatBuffer normals,
      FloatBuffer texCoords,
      int uvComponents,
      IntBuffer indices) {
    Objects.requireNonNull(positions);
    Objects.requireNonNull(normals);
    Objects.requireNonNull(texCoords);
    Objects.requireNonNull(indices);
    int count = indices.remaining(), n = positions.remaining() / 3;
    if (n < 1
        || positions.remaining() % 3 != 0
        || normals.remaining() != n * 3
        || uvComponents < 2
        || uvComponents > 3
        || texCoords.remaining() != n * uvComponents
        || count < 1
        || count % 3 != 0
        || count > MAX_UPLOAD / STRIDE) throw new IllegalArgumentException("Decoded mesh layout");
    ByteBuffer packed = ByteBuffer.allocate(count * STRIDE).order(ByteOrder.nativeOrder());
    for (int f = indices.position(); f < indices.limit(); f++) {
      int i = indices.get(f);
      if (i < 0 || i >= n) throw new IllegalArgumentException("Decoded mesh index");
      for (int j = 0; j < 3; j++) packed.putFloat(positions.get(positions.position() + i * 3 + j));
      for (int j = 0; j < 3; j++) packed.putFloat(normals.get(normals.position() + i * 3 + j));
      for (int j = 0; j < 2; j++)
        packed.putFloat(texCoords.get(texCoords.position() + i * uvComponents + j));
      packed.putFloat(1).putFloat(0).putFloat(0).putFloat(0);
      for (int j = 0; j < 4; j++) packed.putFloat(0);
    }
    packed.flip();
    return new Mesh(ref, packed);
  }
}
