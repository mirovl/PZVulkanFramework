// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Portable Vulkan UI target. Top-down RGBA pixels, no native window or GL calls. */
public final class OffscreenUi implements AutoCloseable {
  private OffscreenContext context;
  private UiGpu gpu;
  private long image, memory, buffer, bufferMemory;
  private ByteBuffer mapped, pixels;
  private int width, height;
  public long frames;
  private boolean clearTransparent;

  public OffscreenUi() {
    try {
      context = new OffscreenContext();
      gpu = new UiGpu(context.device, context.physical);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  public String device() {
    return context.name;
  }

  public void clearTransparent(boolean value) {
    clearTransparent = value;
    if (gpu != null) gpu.clearTransparent(value);
  }

  private long allocate(VkMemoryRequirements req, int flags, MemoryStack s) {
    var props = VkPhysicalDeviceMemoryProperties.calloc(s);
    vkGetPhysicalDeviceMemoryProperties(context.physical, props);
    int index = -1;
    for (int i = 0; i < props.memoryTypeCount(); i++)
      if ((req.memoryTypeBits() & (1 << i)) != 0
          && (props.memoryTypes(i).propertyFlags() & flags) == flags) {
        index = i;
        break;
      }
    if (index < 0) throw new IllegalStateException("UI memory type " + flags);
    var out = s.mallocLong(1);
    check(
        vkAllocateMemory(
            context.device,
            VkMemoryAllocateInfo.calloc(s)
                .sType$Default()
                .allocationSize(req.size())
                .memoryTypeIndex(index),
            null,
            out),
        "UI memory");
    return out.get(0);
  }

  public void resize(int w, int h) {
    if (w == width && h == height) return;
    if (w < 1 || h < 1 || (long) w * h > 16_777_216)
      throw new IllegalArgumentException("UI target dimensions");
    // Previous execute has completed; destroy GPU views before their image.
    gpu.close();
    gpu = null;
    release();
    gpu = new UiGpu(context.device, context.physical);
    gpu.clearTransparent(clearTransparent);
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
              .usage(VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT)
              .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
              .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
      ci.extent().set(w, h, 1);
      check(vkCreateImage(context.device, ci, null, out), "UI offscreen image");
      image = out.get(0);
      var req = VkMemoryRequirements.calloc(s);
      vkGetImageMemoryRequirements(context.device, image, req);
      memory = allocate(req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, s);
      check(vkBindImageMemory(context.device, image, memory, 0), "UI image memory");
      int bytes = w * h * 4;
      check(
          vkCreateBuffer(
              context.device,
              VkBufferCreateInfo.calloc(s)
                  .sType$Default()
                  .size(bytes)
                  .usage(VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "UI readback");
      buffer = out.get(0);
      vkGetBufferMemoryRequirements(context.device, buffer, req);
      bufferMemory =
          allocate(
              req, VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT, s);
      check(vkBindBufferMemory(context.device, buffer, bufferMemory, 0), "UI buffer memory");
      var ptr = s.mallocPointer(1);
      check(vkMapMemory(context.device, bufferMemory, 0, bytes, 0, ptr), "UI map");
      mapped = MemoryUtil.memByteBuffer(ptr.get(0), bytes);
      pixels = MemoryUtil.memAlloc(bytes);
      gpu.resize(
          new long[] {image}, w, h, VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
      width = w;
      height = h;
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  public ByteBuffer render(UiFrame frame, int w, int h) {
    resize(w, h);
    gpu.prepare(frame);
    context.execute(
        cmd -> {
          gpu.record(cmd, 0, frame);
          try (MemoryStack s = MemoryStack.stackPush()) {
            var barrier =
                VkMemoryBarrier.calloc(1, s)
                    .sType$Default()
                    .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
            vkCmdPipelineBarrier(
                cmd,
                VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
                VK_PIPELINE_STAGE_TRANSFER_BIT,
                0,
                barrier,
                null,
                null);
            var copy = VkBufferImageCopy.calloc(1, s);
            copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.imageExtent().set(width, height, 1);
            vkCmdCopyImageToBuffer(cmd, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer, copy);
            var host =
                VkBufferMemoryBarrier.calloc(1, s)
                    .sType$Default()
                    .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                    .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                    .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                    .buffer(buffer)
                    .size(VK_WHOLE_SIZE);
            vkCmdPipelineBarrier(
                cmd,
                VK_PIPELINE_STAGE_TRANSFER_BIT,
                VK_PIPELINE_STAGE_HOST_BIT,
                0,
                null,
                host,
                null);
          }
        });
    MemoryUtil.memCopy(
        MemoryUtil.memAddress(mapped), MemoryUtil.memAddress(pixels), pixels.capacity());
    frames++;
    return pixels;
  }

  private void release() {
    if (context == null) return;
    var d = context.device;
    if (mapped != null) {
      vkUnmapMemory(d, bufferMemory);
      mapped = null;
    }
    if (buffer != 0) {
      vkDestroyBuffer(d, buffer, null);
      buffer = 0;
    }
    if (bufferMemory != 0) {
      vkFreeMemory(d, bufferMemory, null);
      bufferMemory = 0;
    }
    if (image != 0) {
      vkDestroyImage(d, image, null);
      image = 0;
    }
    if (memory != 0) {
      vkFreeMemory(d, memory, null);
      memory = 0;
    }
    if (pixels != null) {
      MemoryUtil.memFree(pixels);
      pixels = null;
    }
    width = height = 0;
  }

  public void close() {
    if (context == null) return;
    try {
      vkDeviceWaitIdle(context.device);
      if (gpu != null) {
        gpu.close();
        gpu = null;
      }
      release();
    } finally {
      context.close();
      context = null;
    }
  }
}
