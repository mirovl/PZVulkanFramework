// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.nio.file.*;
import java.util.List;
import zombie.core.textures.ImageData;

/** Uses the game's CPU decoder/mip preparation, before and independently of GL upload. */
final class ItemPng {
  record Prepared(Texture texture, float uvX, float uvY) {}

  /**
   * Source preparation for generated materials: dimensions and pixels never come from a GL texture.
   */
  static Prepared source(Ref ref, Path path, int maxSize, boolean linear) throws Exception {
    dimensions(maxSize, maxSize);
    if (Files.size(path) > 64L * 1024 * 1024) throw new IllegalArgumentException("Item PNG budget");
    ImageData image = null;
    try (var stream = Files.newInputStream(path)) {
      image = new ImageData(stream, false);
      dimensions(image.getWidthHW(), image.getHeightHW());
      if ((long) image.getWidthHW() * image.getHeightHW() * 4 > MAX_UPLOAD)
        throw new IllegalArgumentException("Source PNG budget");
      int index = 0;
      var level = image.getData();
      if (image.getWidth() > maxSize || image.getHeight() > maxSize) {
        image.preserveTransparentColor = true;
        while (level.width > maxSize || level.height > maxSize)
          level = image.getMipMapData(++index);
      }
      byte[] rgba = new byte[level.width * level.height * 4];
      var bytes = level.getBuffer().duplicate();
      bytes.position(0);
      bytes.get(rgba);
      return new Prepared(
          new Texture(ref, level.width, level.height, linear, true, List.of(rgba)),
          (float) (image.getWidth() >> index) / level.width,
          (float) (image.getHeight() >> index) / level.height);
    } finally {
      if (image != null) image.dispose();
    }
  }

  static Texture load(Ref ref, Path path, int width, int height) throws Exception {
    dimensions(width, height);
    if ((long) width * height * 4 > MAX_UPLOAD || Files.size(path) > 64L * 1024 * 1024)
      throw new IllegalArgumentException("Item PNG budget");
    ImageData image = null;
    try (var stream = Files.newInputStream(path)) {
      image = new ImageData(stream, false);
      dimensions(image.getWidthHW(), image.getHeightHW());
      if ((long) image.getWidthHW() * image.getHeightHW() * 4 > MAX_UPLOAD)
        throw new IllegalArgumentException("Source PNG budget");
      // Match TextureID.limitMaxSize's CPU mip policy. Do not resample encoded data via getRGB.
      boolean reduced = image.getWidthHW() != width || image.getHeightHW() != height;
      if (reduced) image.preserveTransparentColor = true;
      var level = image.getData();
      int index = 0;
      while (level.width > width || level.height > height) {
        if (++index >= image.getMipMapCount())
          throw new IllegalArgumentException("Item texture mip size");
        level = image.getMipMapData(index);
      }
      if (level.width != width || level.height != height)
        throw new IllegalArgumentException("Item texture layout differs from CPU image");
      byte[] rgba = new byte[width * height * 4];
      var bytes = level.getBuffer().duplicate();
      bytes.position(0);
      bytes.get(rgba);
      return new Texture(ref, width, height, true, true, List.of(rgba));
    } finally {
      if (image != null) image.dispose();
    }
  }
}
