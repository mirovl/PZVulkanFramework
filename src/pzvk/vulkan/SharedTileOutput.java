// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.*;
import static org.lwjgl.opengl.GL31.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Device-local RGBA8+D16 tile result shared with GL via opaque Win32 memory. Never mapped by Java.
 */
final class SharedTileOutput implements AutoCloseable {
  final VkDevice device;
  final int w, h;
  final long size;
  long allocationSize;
  long buffer, memory, handle;
  int glMemory, glBuffer;
  boolean glReady, vulkanAlive = true, externalOwned;
  AutoCloseable directConsumer;

  SharedTileOutput(VkDevice device, VkPhysicalDevice physical, int width, int height) {
    this.device = device;
    w = width;
    h = height;
    size = (long) w * h * 6;
    if (size < 1 || size > 128L * 1024 * 1024)
      throw new UnsupportedOperationException("shared tile size");
    try (MemoryStack s = MemoryStack.stackPush()) {
      int usage = VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_TRANSFER_SRC_BIT;
      var props = VkExternalBufferProperties.calloc(s).sType$Default();
      vkGetPhysicalDeviceExternalBufferProperties(
          physical,
          VkPhysicalDeviceExternalBufferInfo.calloc(s)
              .sType$Default()
              .usage(usage)
              .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT),
          props);
      if ((props.externalMemoryProperties().externalMemoryFeatures()
              & VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT)
          == 0) throw new UnsupportedOperationException("shared tile buffers unavailable");
      var ext =
          VkExternalMemoryBufferCreateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
      var out = s.mallocLong(1);
      check(
          vkCreateBuffer(
              device,
              VkBufferCreateInfo.calloc(s)
                  .sType$Default()
                  .pNext(ext)
                  .size(size)
                  .usage(usage)
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "shared tile buffer");
      buffer = out.get(0);
      var req = VkMemoryRequirements.calloc(s);
      vkGetBufferMemoryRequirements(device, buffer, req);
      allocationSize = req.size();
      var memoryProps = VkPhysicalDeviceMemoryProperties.calloc(s);
      vkGetPhysicalDeviceMemoryProperties(physical, memoryProps);
      int type = -1;
      for (int i = 0; i < memoryProps.memoryTypeCount(); i++)
        if ((req.memoryTypeBits() & (1 << i)) != 0
            && (memoryProps.memoryTypes(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
                != 0) {
          type = i;
          break;
        }
      if (type < 0) throw new UnsupportedOperationException("No device-local shared tile memory");
      var dedicated = VkMemoryDedicatedAllocateInfo.calloc(s).sType$Default().buffer(buffer);
      var export =
          VkExportMemoryAllocateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT)
              .pNext(dedicated.address());
      check(
          vkAllocateMemory(
              device,
              VkMemoryAllocateInfo.calloc(s)
                  .sType$Default()
                  .pNext(export)
                  .allocationSize(req.size())
                  .memoryTypeIndex(type),
              null,
              out),
          "shared tile alloc");
      memory = out.get(0);
      check(vkBindBufferMemory(device, buffer, memory, 0), "shared tile bind");
      var ptr = s.mallocPointer(1);
      check(
          KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(
              device,
              VkMemoryGetWin32HandleInfoKHR.calloc(s)
                  .sType$Default()
                  .memory(memory)
                  .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT),
              ptr),
          "shared tile handle");
      handle = ptr.get(0);
    } catch (Throwable e) {
      closeVulkan();
      throw e;
    }
  }

  void ensureGl() {
    if (glReady) return;
    if (!ModelInterop.supported())
      throw new UnsupportedOperationException("GPU tile share unavailable");
    glMemory = EXTMemoryObject.glCreateMemoryObjectsEXT();
    EXTMemoryObject.glMemoryObjectParameteriEXT(
        glMemory, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, 1);
    EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
        glMemory, allocationSize, EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);
    int old = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    try {
      glBuffer = glGenBuffers();
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, glBuffer);
      EXTMemoryObject.glBufferStorageMemEXT(GL_PIXEL_UNPACK_BUFFER, size, glMemory, 0);
      SharedModelTarget.checkGl("shared tile import");
      glReady = true;
    } finally {
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, old);
    }
  }

  void apply(zombie.core.textures.Texture color, zombie.core.textures.Texture depth) {
    apply(color, depth, false);
  }

  void apply(
      zombie.core.textures.Texture color, zombie.core.textures.Texture depth, boolean mipmaps) {
    ensureGl();
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int bound = glGetInteger(GL_TEXTURE_BINDING_2D),
        cached = zombie.core.textures.Texture.lastTextureID,
        pbo = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    int[]
        names =
            {
              GL_UNPACK_ALIGNMENT,
              GL_UNPACK_ROW_LENGTH,
              GL_UNPACK_SKIP_PIXELS,
              GL_UNPACK_SKIP_ROWS,
              GL_UNPACK_SWAP_BYTES
            },
        saved = new int[names.length];
    for (int i = 0; i < names.length; i++) saved[i] = glGetInteger(names[i]);
    try {
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 1 : 0);
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, glBuffer);
      glBindTexture(GL_TEXTURE_2D, color.getID());
      glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
      if (mipmaps) org.lwjgl.opengl.GL30.glGenerateMipmap(GL_TEXTURE_2D);
      glBindTexture(GL_TEXTURE_2D, depth.getID());
      glTexSubImage2D(
          GL_TEXTURE_2D, 0, 0, 0, w, h, GL_DEPTH_COMPONENT, GL_UNSIGNED_SHORT, (long) w * h * 4);
      int error = glGetError();
      if (error != GL_NO_ERROR)
        throw new IllegalStateException("shared tile upload GL error " + error);
    } finally {
      glBindTexture(GL_TEXTURE_2D, bound);
      zombie.core.textures.Texture.lastTextureID = cached;
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, pbo);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], saved[i]);
      glActiveTexture(active);
    }
  }

  void attachDirectConsumer(AutoCloseable consumer) {
    if (directConsumer == consumer) return;
    closeDirectConsumer();
    directConsumer = consumer;
  }

  void closeDirectConsumer() {
    AutoCloseable consumer = directConsumer;
    directConsumer = null;
    if (consumer != null)
      try {
        consumer.close();
      } catch (Exception e) {
        throw new IllegalStateException("direct tile consumer cleanup", e);
      }
  }

  void closeGl() {
    if (glBuffer != 0) {
      glDeleteBuffers(glBuffer);
      glBuffer = 0;
    }
    if (glMemory != 0) {
      EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemory);
      glMemory = 0;
    }
    glReady = false;
  }

  void closeVulkan() {
    if (!vulkanAlive) return;
    vulkanAlive = false;
    if (buffer != 0) {
      vkDestroyBuffer(device, buffer, null);
      buffer = 0;
    }
    if (memory != 0) {
      vkFreeMemory(device, memory, null);
      memory = 0;
    }
    ModelInterop.closeHandle(handle);
    handle = 0;
    allocationSize = 0;
  }

  /** Render-thread entry: drop GL first. Vulkan destroy is deferred to the tile worker thread. */
  public void close() {
    closeDirectConsumer();
    closeGl();
  }
}
