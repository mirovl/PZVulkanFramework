// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Device-local sampled image. Hardware filtering matches the game's texture sampling rules. */
final class CompositionSource implements AutoCloseable {
  final ModelInterop context;
  final int w, h;
  long image, memory, view;
  final long[] samplers = new long[8];
  boolean initialized;

  CompositionSource(ModelInterop context, int w, int h) {
    this.context = context;
    this.w = w;
    this.h = h;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var ci =
          VkImageCreateInfo.calloc(s)
              .sType$Default()
              .imageType(VK_IMAGE_TYPE_2D)
              .format(VK_FORMAT_R8G8B8A8_UNORM)
              .mipLevels(1)
              .arrayLayers(1)
              .samples(VK_SAMPLE_COUNT_1_BIT)
              .tiling(VK_IMAGE_TILING_OPTIMAL)
              .usage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
              .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
      ci.extent().set(w, h, 1);
      check(vkCreateImage(context.device, ci, null, out), "composition source");
      image = out.get(0);
      var req = VkMemoryRequirements.calloc(s);
      vkGetImageMemoryRequirements(context.device, image, req);
      var props = VkPhysicalDeviceMemoryProperties.calloc(s);
      vkGetPhysicalDeviceMemoryProperties(context.physical, props);
      int type = -1;
      for (int i = 0; i < props.memoryTypeCount(); i++)
        if ((req.memoryTypeBits() & (1 << i)) != 0
            && (props.memoryTypes(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0) {
          type = i;
          break;
        }
      if (type < 0) throw new UnsupportedOperationException("composition source memory");
      check(
          vkAllocateMemory(
              context.device,
              VkMemoryAllocateInfo.calloc(s)
                  .sType$Default()
                  .allocationSize(req.size())
                  .memoryTypeIndex(type),
              null,
              out),
          "composition source memory");
      memory = out.get(0);
      check(vkBindImageMemory(context.device, image, memory, 0), "composition source bind");
      var iv =
          VkImageViewCreateInfo.calloc(s)
              .sType$Default()
              .image(image)
              .viewType(VK_IMAGE_VIEW_TYPE_2D)
              .format(VK_FORMAT_R8G8B8A8_UNORM);
      iv.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
      check(vkCreateImageView(context.device, iv, null, out), "composition source view");
      view = out.get(0);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  long sampler(boolean linear, int wrap) {
    int key = (linear ? 4 : 0) | (wrap & 3);
    if (samplers[key] != 0) return samplers[key];
    try (MemoryStack s = MemoryStack.stackPush()) {
      int filter = linear ? VK_FILTER_LINEAR : VK_FILTER_NEAREST;
      var ci =
          VkSamplerCreateInfo.calloc(s)
              .sType$Default()
              .magFilter(filter)
              .minFilter(filter)
              .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
              .addressModeU(
                  (wrap & 1) != 0
                      ? VK_SAMPLER_ADDRESS_MODE_REPEAT
                      : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
              .addressModeV(
                  (wrap & 2) != 0
                      ? VK_SAMPLER_ADDRESS_MODE_REPEAT
                      : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
              .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
              .maxLod(0);
      var out = s.mallocLong(1);
      check(vkCreateSampler(context.device, ci, null, out), "composition source sampler");
      return samplers[key] = out.get(0);
    }
  }

  void upload(VkCommandBuffer cmd, long buffer) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      barrier(
          cmd,
          s,
          initialized ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          initialized ? VK_ACCESS_SHADER_READ_BIT : 0,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          initialized ? VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT : VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      var copy = VkBufferImageCopy.calloc(1, s);
      copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      copy.imageExtent().set(w, h, 1);
      vkCmdCopyBufferToImage(cmd, buffer, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
      barrier(
          cmd,
          s,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_SHADER_READ_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
      initialized = true;
    }
  }

  void barrier(
      VkCommandBuffer cmd,
      MemoryStack s,
      int before,
      int after,
      int src,
      int dst,
      int srcStage,
      int dstStage) {
    var b =
        VkImageMemoryBarrier.calloc(1, s)
            .sType$Default()
            .image(image)
            .oldLayout(before)
            .newLayout(after)
            .srcAccessMask(src)
            .dstAccessMask(dst)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
    b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
    vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, null, null, b);
  }

  public void close() {
    for (int i = 0; i < samplers.length; i++)
      if (samplers[i] != 0) {
        vkDestroySampler(context.device, samplers[i], null);
        samplers[i] = 0;
      }
    if (view != 0) vkDestroyImageView(context.device, view, null);
    if (image != 0) vkDestroyImage(context.device, image, null);
    if (memory != 0) vkFreeMemory(context.device, memory, null);
    view = image = memory = 0;
  }
}
