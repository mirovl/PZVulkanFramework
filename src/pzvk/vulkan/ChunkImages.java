// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/** Private device-local images. These are never imported into OpenGL. */
final class ChunkImages {
  static int memoryType(ModelInterop context, int bits, int flags, MemoryStack s) {
    var props = VkPhysicalDeviceMemoryProperties.calloc(s);
    vkGetPhysicalDeviceMemoryProperties(context.physical, props);
    for (int i = 0; i < props.memoryTypeCount(); i++)
      if ((bits & (1 << i)) != 0 && (props.memoryTypes(i).propertyFlags() & flags) == flags)
        return i;
    throw new UnsupportedOperationException("chunk memory type " + flags);
  }

  static final class Image implements AutoCloseable {
    final ModelInterop context;
    final int width, height, aspect, levels;
    long image, memory, view, sampledView, bytes;

    Image(
        ModelInterop context,
        int width,
        int height,
        int format,
        int aspect,
        int usage,
        long budget) {
      this(context, width, height, format, aspect, usage, budget, 1);
    }

    Image(
        ModelInterop context,
        int width,
        int height,
        int format,
        int aspect,
        int usage,
        long budget,
        int levels) {
      this.levels = levels;
      this.context = context;
      this.width = width;
      this.height = height;
      this.aspect = aspect;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        var ci =
            VkImageCreateInfo.calloc(s)
                .sType$Default()
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format)
                .mipLevels(levels)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(usage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        ci.extent().set(width, height, 1);
        check(vkCreateImage(context.device, ci, null, out), "chunk private image");
        image = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetImageMemoryRequirements(context.device, image, req);
        bytes = req.size();
        if (bytes > budget)
          throw new UnsupportedOperationException("chunk image allocation budget");
        check(
            vkAllocateMemory(
                context.device,
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .allocationSize(bytes)
                    .memoryTypeIndex(
                        memoryType(
                            context, req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, s)),
                null,
                out),
            "chunk image memory");
        memory = out.get(0);
        check(vkBindImageMemory(context.device, image, memory, 0), "chunk image bind");
        var vi =
            VkImageViewCreateInfo.calloc(s)
                .sType$Default()
                .image(image)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(format);
        vi.subresourceRange().aspectMask(aspect).levelCount(1).layerCount(1);
        check(vkCreateImageView(context.device, vi, null, out), "chunk image view");
        view = out.get(0);
        sampledView = view;
        if (levels > 1) {
          vi.subresourceRange().levelCount(levels);
          check(vkCreateImageView(context.device, vi, null, out), "chunk sampled mip view");
          sampledView = out.get(0);
        }
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    void barrier(
        VkCommandBuffer cmd,
        int oldLayout,
        int next,
        int srcAccess,
        int dstAccess,
        int srcStage,
        int dstStage) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        var b =
            VkImageMemoryBarrier.calloc(1, s)
                .sType$Default()
                .image(image)
                .oldLayout(oldLayout)
                .newLayout(next)
                .srcAccessMask(srcAccess)
                .dstAccessMask(dstAccess)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        b.subresourceRange().aspectMask(aspect).levelCount(1).layerCount(1);
        vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, null, null, b);
      }
    }

    public void close() {
      if (sampledView != 0 && sampledView != view)
        vkDestroyImageView(context.device, sampledView, null);
      sampledView = 0;
      if (view != 0) vkDestroyImageView(context.device, view, null);
      if (image != 0) vkDestroyImage(context.device, image, null);
      if (memory != 0) vkFreeMemory(context.device, memory, null);
      image = memory = view = 0;
    }
  }

  private ChunkImages() {}
}
