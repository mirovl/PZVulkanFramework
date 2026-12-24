// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;

/** Attachment aspects and transfer size come from the format, never from a caller. */
final class FoundationDepth {
  static boolean stencil(int format) {
    return switch (format) {
      case VK_FORMAT_D16_UNORM, VK_FORMAT_D32_SFLOAT -> false;
      case VK_FORMAT_D24_UNORM_S8_UINT, VK_FORMAT_D32_SFLOAT_S8_UINT -> true;
      default -> throw new IllegalArgumentException("Unsupported depth format " + format);
    };
  }

  static int aspects(int format) {
    return VK_IMAGE_ASPECT_DEPTH_BIT | (stencil(format) ? VK_IMAGE_ASPECT_STENCIL_BIT : 0);
  }

  static int bytes(int format) {
    stencil(format);
    return format == VK_FORMAT_D16_UNORM ? 2 : 4;
  }
}
