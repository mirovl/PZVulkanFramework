// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;

import java.util.Map;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/** Vulkan-only crop. No resampling, shader rounding, GL objects or CPU readback. */
final class FoundationTargetCopy {
  static void record(
      VkCommandBuffer cmd,
      FoundationFrame.Pass pass,
      Map<String, FoundationResources.Resource> resources) {
    var source = (FoundationResources.Target) resources.get(pass.crop().source().key());
    var dest = (FoundationResources.Target) resources.get(pass.target().key());
    try (MemoryStack stack = MemoryStack.stackPush()) {
      copy(
          cmd,
          stack,
          source.color,
          dest.color,
          VK_IMAGE_ASPECT_COLOR_BIT,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          pass.crop().x(),
          pass.crop().y());
      copy(
          cmd,
          stack,
          source.depth,
          dest.depth,
          FoundationDepth.aspects(source.d.raster.depthFormat),
          VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
          pass.crop().x(),
          pass.crop().y());
    }
  }

  private static void copy(
      VkCommandBuffer cmd,
      MemoryStack stack,
      FoundationResources.Image source,
      FoundationResources.Image dest,
      int aspects,
      int layout,
      int x,
      int y) {
    barrier(
        cmd,
        stack,
        source,
        aspects,
        layout,
        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
        VK_ACCESS_TRANSFER_READ_BIT,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT);
    // The entire destination is overwritten. Keep the execution dependency even when
    // discarding its previous contents (it may have been sampled earlier in this frame).
    barrier(
        cmd,
        stack,
        dest,
        aspects,
        VK_IMAGE_LAYOUT_UNDEFINED,
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
        VK_ACCESS_TRANSFER_WRITE_BIT,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT);
    var region = VkImageCopy.calloc(1, stack);
    region.srcOffset().set(x, y, 0);
    region.extent().set(dest.w, dest.h, 1);
    for (int aspect :
        new int[] {
          VK_IMAGE_ASPECT_COLOR_BIT, VK_IMAGE_ASPECT_DEPTH_BIT, VK_IMAGE_ASPECT_STENCIL_BIT
        })
      if ((aspects & aspect) != 0) {
        region.srcSubresource().aspectMask(aspect).layerCount(1);
        region.dstSubresource().aspectMask(aspect).layerCount(1);
        vkCmdCopyImage(
            cmd,
            source.image,
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            dest.image,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            region);
      }
    barrier(
        cmd,
        stack,
        source,
        aspects,
        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        layout,
        VK_ACCESS_TRANSFER_READ_BIT,
        VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
    barrier(
        cmd,
        stack,
        dest,
        aspects,
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        layout,
        VK_ACCESS_TRANSFER_WRITE_BIT,
        VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
  }

  private static void barrier(
      VkCommandBuffer cmd,
      MemoryStack stack,
      FoundationResources.Image image,
      int aspects,
      int oldLayout,
      int newLayout,
      int srcAccess,
      int dstAccess,
      int srcStage,
      int dstStage) {
    var b =
        VkImageMemoryBarrier.calloc(1, stack)
            .sType$Default()
            .image(image.image)
            .oldLayout(oldLayout)
            .newLayout(newLayout)
            .srcAccessMask(srcAccess)
            .dstAccessMask(dstAccess)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
    b.subresourceRange().aspectMask(aspects).levelCount(1).layerCount(1);
    vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, null, null, b);
  }
}
