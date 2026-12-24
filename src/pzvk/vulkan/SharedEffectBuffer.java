// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Device-local shared RGBA words, never mapped/read by Java. Avoids external image-layout import.
 */
final class SharedEffectBuffer implements AutoCloseable {
  final ModelInterop context;
  final long size;
  long buffer, memory, handle;
  int glMemory, glBuffer;

  SharedEffectBuffer(ModelInterop context, long size) {
    this.context = context;
    this.size = size;
    try (MemoryStack s = MemoryStack.stackPush()) {
      int usage =
          VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
              | VK_BUFFER_USAGE_TRANSFER_SRC_BIT
              | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
      var props = VkExternalBufferProperties.calloc(s).sType$Default();
      vkGetPhysicalDeviceExternalBufferProperties(
          context.physical,
          VkPhysicalDeviceExternalBufferInfo.calloc(s)
              .sType$Default()
              .usage(usage)
              .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT),
          props);
      if ((props.externalMemoryProperties().externalMemoryFeatures()
              & VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT)
          == 0) throw new UnsupportedOperationException("Shared effect buffers unavailable");
      var ext =
          VkExternalMemoryBufferCreateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
      var out = s.mallocLong(1);
      check(
          vkCreateBuffer(
              context.device,
              VkBufferCreateInfo.calloc(s)
                  .sType$Default()
                  .pNext(ext)
                  .size(size)
                  .usage(usage)
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "effect shared buffer");
      buffer = out.get(0);
      var req = VkMemoryRequirements.calloc(s);
      vkGetBufferMemoryRequirements(context.device, buffer, req);
      var memoryProps = VkPhysicalDeviceMemoryProperties.calloc(s);
      vkGetPhysicalDeviceMemoryProperties(context.physical, memoryProps);
      int type = -1;
      for (int i = 0; i < memoryProps.memoryTypeCount(); i++)
        if ((req.memoryTypeBits() & (1 << i)) != 0
            && (memoryProps.memoryTypes(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
                != 0) {
          type = i;
          break;
        }
      if (type < 0) throw new UnsupportedOperationException("No device-local effect buffer memory");
      var dedicated = VkMemoryDedicatedAllocateInfo.calloc(s).sType$Default().buffer(buffer);
      var export =
          VkExportMemoryAllocateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT)
              .pNext(dedicated.address());
      check(
          vkAllocateMemory(
              context.device,
              VkMemoryAllocateInfo.calloc(s)
                  .sType$Default()
                  .pNext(export)
                  .allocationSize(req.size())
                  .memoryTypeIndex(type),
              null,
              out),
          "effect buffer allocation");
      memory = out.get(0);
      check(vkBindBufferMemory(context.device, buffer, memory, 0), "effect buffer bind");
      var ptr = s.mallocPointer(1);
      check(
          KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(
              context.device,
              VkMemoryGetWin32HandleInfoKHR.calloc(s)
                  .sType$Default()
                  .memory(memory)
                  .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT),
              ptr),
          "effect buffer handle");
      handle = ptr.get(0);
      glMemory = EXTMemoryObject.glCreateMemoryObjectsEXT();
      EXTMemoryObject.glMemoryObjectParameteriEXT(
          glMemory, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, 1);
      EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
          glMemory, req.size(), EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);
      int old = GL11.glGetInteger(GL31.GL_COPY_READ_BUFFER);
      try {
        glBuffer = GL15.glGenBuffers();
        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, glBuffer);
        EXTMemoryObject.glBufferStorageMemEXT(GL31.GL_COPY_READ_BUFFER, size, glMemory, 0);
      } finally {
        GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, old);
      }
      SharedModelTarget.checkGl("effect buffer import");
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  public void close() {
    if (glBuffer != 0) GL15.glDeleteBuffers(glBuffer);
    if (glMemory != 0) EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemory);
    if (buffer != 0) vkDestroyBuffer(context.device, buffer, null);
    if (memory != 0) vkFreeMemory(context.device, memory, null);
    ModelInterop.closeHandle(handle);
  }
}
