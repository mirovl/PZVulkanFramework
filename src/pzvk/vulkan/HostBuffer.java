// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Coherent CPU parameters owned by Vulkan; update only after the consumer fence. */
final class HostBuffer implements AutoCloseable {
  final ModelInterop context;
  final int size;
  long buffer, memory;
  ByteBuffer mapped;

  HostBuffer(ModelInterop context, int size) {
    this.context = context;
    this.size = size;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      check(
          vkCreateBuffer(
              context.device,
              VkBufferCreateInfo.calloc(s)
                  .sType$Default()
                  .size(size)
                  .usage(VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "parameter buffer");
      buffer = out.get(0);
      var req = VkMemoryRequirements.calloc(s);
      vkGetBufferMemoryRequirements(context.device, buffer, req);
      var props = VkPhysicalDeviceMemoryProperties.calloc(s);
      vkGetPhysicalDeviceMemoryProperties(context.physical, props);
      int flags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
          type = -1;
      for (int i = 0; i < props.memoryTypeCount(); i++)
        if ((req.memoryTypeBits() & (1 << i)) != 0
            && (props.memoryTypes(i).propertyFlags() & flags) == flags) {
          type = i;
          break;
        }
      if (type < 0)
        throw new UnsupportedOperationException("Coherent parameter memory unavailable");
      check(
          vkAllocateMemory(
              context.device,
              VkMemoryAllocateInfo.calloc(s)
                  .sType$Default()
                  .allocationSize(req.size())
                  .memoryTypeIndex(type),
              null,
              out),
          "parameter memory");
      memory = out.get(0);
      check(vkBindBufferMemory(context.device, buffer, memory, 0), "parameter bind");
      var ptr = s.mallocPointer(1);
      check(vkMapMemory(context.device, memory, 0, size, 0, ptr), "parameter map");
      mapped = MemoryUtil.memByteBuffer(ptr.get(0), size).order(ByteOrder.nativeOrder());
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  void write(ByteBuffer values) {
    if (values.remaining() != size) throw new IllegalArgumentException("Parameter size");
    MemoryUtil.memCopy(MemoryUtil.memAddress(values), MemoryUtil.memAddress(mapped), size);
  }

  public void close() {
    if (mapped != null) {
      vkUnmapMemory(context.device, memory);
      mapped = null;
    }
    if (buffer != 0) {
      vkDestroyBuffer(context.device, buffer, null);
      buffer = 0;
    }
    if (memory != 0) {
      vkFreeMemory(context.device, memory, null);
      memory = 0;
    }
  }
}
