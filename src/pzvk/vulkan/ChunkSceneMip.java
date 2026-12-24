// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

final class ChunkSceneMip {
  static void finish(VkCommandBuffer cmd, ChunkImages.Image image) {
    for (int level = 1; level < image.levels; level++)
      try (var s = MemoryStack.stackPush()) {
        barrier(
            cmd,
            image,
            level,
            VK_IMAGE_LAYOUT_UNDEFINED,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            0,
            VK_ACCESS_TRANSFER_WRITE_BIT);
        var blit = VkImageBlit.calloc(1, s);
        blit.srcSubresource().aspectMask(image.aspect).mipLevel(level - 1).layerCount(1);
        blit.dstSubresource().aspectMask(image.aspect).mipLevel(level).layerCount(1);
        blit.srcOffsets(1)
            .set(
                Math.max(1, image.width >> (level - 1)),
                Math.max(1, image.height >> (level - 1)),
                1);
        blit.dstOffsets(1)
            .set(Math.max(1, image.width >> level), Math.max(1, image.height >> level), 1);
        vkCmdBlitImage(
            cmd,
            image.image,
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            image.image,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            blit,
            VK_FILTER_LINEAR);
        barrier(
            cmd,
            image,
            level,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_ACCESS_TRANSFER_READ_BIT);
      }
    for (int level = 0; level < image.levels; level++)
      barrier(
          cmd,
          image,
          level,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          VK_ACCESS_TRANSFER_READ_BIT,
          VK_ACCESS_SHADER_READ_BIT);
  }

  static void barrier(
      VkCommandBuffer cmd,
      ChunkImages.Image image,
      int level,
      int oldLayout,
      int next,
      int src,
      int dst) {
    try (var s = MemoryStack.stackPush()) {
      var b =
          VkImageMemoryBarrier.calloc(1, s)
              .sType$Default()
              .image(image.image)
              .oldLayout(oldLayout)
              .newLayout(next)
              .srcAccessMask(src)
              .dstAccessMask(dst)
              .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
      b.subresourceRange().aspectMask(image.aspect).baseMipLevel(level).levelCount(1).layerCount(1);
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          0,
          null,
          null,
          b);
    }
  }
}
