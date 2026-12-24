// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.vulkan.KHRSwapchain.VK_IMAGE_LAYOUT_PRESENT_SRC_KHR;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * A bounded GPU-only color transfer slot. The GL PBO aliases device-local Vulkan memory; neither
 * API maps it. A private Vulkan image handles orientation/format. Buffer interop avoids
 * external-image layout imports that fault on AMD at 4K. Acquire semaphores/commands/fences belong
 * to slots; present semaphores to WSI images.
 */
final class SharedPresentFrame implements AutoCloseable {
  final VulkanPresenter presenter;
  final Thread owner = Thread.currentThread();
  final int width, height;
  final long bytes;
  long buffer,
      memory,
      memoryHandle,
      image,
      imageMemory,
      allocatedBytes,
      toVk,
      toGl,
      handleVk,
      handleGl,
      fence,
      available;
  int glMemory, glBuffer, glToVk, glToGl;
  VkCommandBuffer command;
  boolean glOwns = true, submitted, closed;

  static void supported(VulkanPresenter p, int w, int h) {
    // Two slots, each with buffer + image. Bound the logical total to 256 MiB.
    if (w < 1 || h < 1 || w > 8192 || h > 8192 || (long) w * h * 16 > 256L * 1024 * 1024)
      throw new UnsupportedOperationException("shared frame size " + w + "x" + h);
    var caps = GL.getCapabilities();
    if (!caps.GL_EXT_memory_object_win32 || !caps.GL_EXT_semaphore_win32)
      throw new UnsupportedOperationException("GL external memory/semaphore unavailable");
    try (MemoryStack s = MemoryStack.stackPush()) {
      var props = VkExternalBufferProperties.calloc(s).sType$Default();
      vkGetPhysicalDeviceExternalBufferProperties(
          p.physical(),
          VkPhysicalDeviceExternalBufferInfo.calloc(s)
              .sType$Default()
              .usage(usage())
              .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT),
          props);
      if ((props.externalMemoryProperties().externalMemoryFeatures()
              & VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT)
          == 0) throw new UnsupportedOperationException("external frame buffer not exportable");
      var imageProps = VkImageFormatProperties.calloc(s);
      int result =
          vkGetPhysicalDeviceImageFormatProperties(
              p.physical(),
              VK_FORMAT_R8G8B8A8_UNORM,
              VK_IMAGE_TYPE_2D,
              VK_IMAGE_TILING_OPTIMAL,
              VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
              0,
              imageProps);
      if (result != VK_SUCCESS
          || w > imageProps.maxExtent().width()
          || h > imageProps.maxExtent().height())
        throw new UnsupportedOperationException("frame image extent unsupported");
    }
  }

  private static int usage() {
    return VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
  }

  SharedPresentFrame(VulkanPresenter p, int w, int h) {
    presenter = p;
    width = w;
    height = h;
    bytes = (long) w * h * 4;
    supported(p, w, h);
    int bound = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var ptr = s.mallocPointer(1);
      var ext =
          VkExternalMemoryBufferCreateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
      check(
          vkCreateBuffer(
              p.device(),
              VkBufferCreateInfo.calloc(s)
                  .sType$Default()
                  .pNext(ext)
                  .size(bytes)
                  .usage(usage())
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "shared frame buffer");
      buffer = out.get(0);
      var req = VkMemoryRequirements.calloc(s);
      vkGetBufferMemoryRequirements(p.device(), buffer, req);
      var dedicated = VkMemoryDedicatedAllocateInfo.calloc(s).sType$Default().buffer(buffer);
      var export =
          VkExportMemoryAllocateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT)
              .pNext(dedicated.address());
      check(
          vkAllocateMemory(
              p.device(),
              VkMemoryAllocateInfo.calloc(s)
                  .sType$Default()
                  .pNext(export)
                  .allocationSize(req.size())
                  .memoryTypeIndex(deviceMemoryType(req, s)),
              null,
              out),
          "shared frame buffer allocation");
      memory = out.get(0);
      allocatedBytes = req.size();
      check(vkBindBufferMemory(p.device(), buffer, memory, 0), "shared frame buffer bind");
      check(
          KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(
              p.device(),
              VkMemoryGetWin32HandleInfoKHR.calloc(s)
                  .sType$Default()
                  .memory(memory)
                  .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT),
              ptr),
          "shared frame memory handle");
      memoryHandle = ptr.get(0);
      glMemory = EXTMemoryObject.glCreateMemoryObjectsEXT();
      EXTMemoryObject.glMemoryObjectParameteriEXT(
          glMemory, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, 1);
      EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
          glMemory,
          allocatedBytes,
          EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT,
          memoryHandle);
      glBuffer = glGenBuffers();
      glBindBuffer(GL_PIXEL_PACK_BUFFER, glBuffer);
      EXTMemoryObject.glBufferStorageMemEXT(GL_PIXEL_PACK_BUFFER, bytes, glMemory, 0);
      SharedModelTarget.checkGl("shared frame buffer import");
      // This image belongs exclusively to Vulkan. No external image import or POT padding.
      var ci =
          VkImageCreateInfo.calloc(s)
              .sType$Default()
              .imageType(VK_IMAGE_TYPE_2D)
              .format(VK_FORMAT_R8G8B8A8_UNORM)
              .mipLevels(1)
              .arrayLayers(1)
              .samples(VK_SAMPLE_COUNT_1_BIT)
              .tiling(VK_IMAGE_TILING_OPTIMAL)
              .usage(VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT)
              .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
              .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
      ci.extent().set(w, h, 1);
      check(vkCreateImage(p.device(), ci, null, out), "frame copy image");
      image = out.get(0);
      vkGetImageMemoryRequirements(p.device(), image, req);
      check(
          vkAllocateMemory(
              p.device(),
              VkMemoryAllocateInfo.calloc(s)
                  .sType$Default()
                  .allocationSize(req.size())
                  .memoryTypeIndex(deviceMemoryType(req, s)),
              null,
              out),
          "frame image allocation");
      imageMemory = out.get(0);
      allocatedBytes += req.size();
      if (allocatedBytes > 128L * 1024 * 1024)
        throw new UnsupportedOperationException("shared frame allocation budget");
      check(vkBindImageMemory(p.device(), image, imageMemory, 0), "frame image bind");
      var semExport =
          VkExportSemaphoreCreateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
      check(
          vkCreateSemaphore(
              p.device(),
              VkSemaphoreCreateInfo.calloc(s).sType$Default().pNext(semExport),
              null,
              out),
          "shared frame GL signal");
      toVk = out.get(0);
      check(
          vkCreateSemaphore(
              p.device(),
              VkSemaphoreCreateInfo.calloc(s).sType$Default().pNext(semExport),
              null,
              out),
          "shared frame Vulkan signal");
      toGl = out.get(0);
      handleVk = exportSemaphore(toVk, s);
      glToVk = EXTSemaphore.glGenSemaphoresEXT();
      EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(
          glToVk, EXTSemaphoreWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handleVk);
      handleGl = exportSemaphore(toGl, s);
      glToGl = EXTSemaphore.glGenSemaphoresEXT();
      EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(
          glToGl, EXTSemaphoreWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handleGl);
      SharedModelTarget.checkGl("shared frame semaphores");
      check(
          vkCreateSemaphore(p.device(), VkSemaphoreCreateInfo.calloc(s).sType$Default(), null, out),
          "shared frame acquire semaphore");
      available = out.get(0);
      check(
          vkCreateFence(p.device(), VkFenceCreateInfo.calloc(s).sType$Default(), null, out),
          "shared frame fence");
      fence = out.get(0);
      check(
          vkAllocateCommandBuffers(
              p.device(),
              VkCommandBufferAllocateInfo.calloc(s)
                  .sType$Default()
                  .commandPool(p.pool())
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              ptr),
          "shared frame command");
      command = new VkCommandBuffer(ptr.get(0), p.device());
      check(
          vkBeginCommandBuffer(command, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
          "shared frame init begin");
      bufferBarrier(false, 0, 0);
      check(vkEndCommandBuffer(command), "shared frame init end");
      check(
          vkQueueSubmit(
              p.queue(),
              VkSubmitInfo.calloc(s)
                  .sType$Default()
                  .pCommandBuffers(s.pointers(command.address()))
                  .pSignalSemaphores(s.longs(toGl)),
              fence),
          "shared frame init submit");
      submitted = true;
      glOwns = false;
    } catch (Throwable failure) {
      try {
        close();
      } catch (Throwable cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    } finally {
      glBindBuffer(GL_PIXEL_PACK_BUFFER, bound);
    }
  }

  private int deviceMemoryType(VkMemoryRequirements req, MemoryStack s) {
    var props = VkPhysicalDeviceMemoryProperties.calloc(s);
    vkGetPhysicalDeviceMemoryProperties(presenter.physical(), props);
    for (int i = 0; i < props.memoryTypeCount(); i++)
      if ((req.memoryTypeBits() & (1 << i)) != 0
          && (props.memoryTypes(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) != 0)
        return i;
    throw new UnsupportedOperationException("no device-local shared frame memory");
  }

  private long exportSemaphore(long sem, MemoryStack s) {
    var out = s.mallocPointer(1);
    check(
        KHRExternalSemaphoreWin32.vkGetSemaphoreWin32HandleKHR(
            presenter.device(),
            VkSemaphoreGetWin32HandleInfoKHR.calloc(s)
                .sType$Default()
                .semaphore(sem)
                .handleType(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT),
            out),
        "shared frame semaphore handle");
    return out.get(0);
  }

  void waitReusable() {
    owner();
    if (submitted)
      check(
          vkWaitForFences(presenter.device(), fence, true, 2_000_000_000L),
          "shared frame reuse fence");
  }

  private void acquireGl() {
    if (glOwns) return;
    if (!submitted)
      throw new IllegalStateException("shared frame released without a Vulkan return submission");
    try (MemoryStack s = MemoryStack.stackPush()) {
      EXTSemaphore.glWaitSemaphoreEXT(glToGl, s.ints(glBuffer), s.mallocInt(0), s.mallocInt(0));
      glOwns = true;
    }
  }

  /**
   * Always read this frame's GL_BACK, independently of screenshot-selected GL_FRONT. glReadPixels
   * writes the GPU PBO at offset zero, never a CPU pointer.
   */
  void copyBackBuffer() {
    owner();
    acquireGl();
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
    int alignment = glGetInteger(GL_PACK_ALIGNMENT),
        row = glGetInteger(GL_PACK_ROW_LENGTH),
        skipRows = glGetInteger(GL_PACK_SKIP_ROWS),
        skipPixels = glGetInteger(GL_PACK_SKIP_PIXELS),
        swap = glGetInteger(GL_PACK_SWAP_BYTES);
    glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
    int selector = glGetInteger(GL_READ_BUFFER);
    try {
      glReadBuffer(glGetBoolean(GL_DOUBLEBUFFER) ? GL_BACK : GL_FRONT);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, glBuffer);
      glPixelStorei(GL_PACK_ALIGNMENT, 1);
      glPixelStorei(GL_PACK_ROW_LENGTH, 0);
      glPixelStorei(GL_PACK_SKIP_ROWS, 0);
      glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
      glPixelStorei(GL_PACK_SWAP_BYTES, 0);
      glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
      SharedModelTarget.checkGl("shared frame GPU pack");
    } finally {
      glReadBuffer(selector);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
      glPixelStorei(GL_PACK_ALIGNMENT, alignment);
      glPixelStorei(GL_PACK_ROW_LENGTH, row);
      glPixelStorei(GL_PACK_SKIP_ROWS, skipRows);
      glPixelStorei(GL_PACK_SKIP_PIXELS, skipPixels);
      glPixelStorei(GL_PACK_SWAP_BYTES, swap);
    }
  }

  void releaseGl() {
    owner();
    if (!glOwns) throw new IllegalStateException("shared frame already released");
    try (MemoryStack s = MemoryStack.stackPush()) {
      // SignalSemaphoreEXT flushes the GL command stream itself.
      EXTSemaphore.glSignalSemaphoreEXT(glToVk, s.ints(glBuffer), s.mallocInt(0), s.mallocInt(0));
      glOwns = false;
      submitted = false;
    }
  }

  private void bufferBarrier(boolean acquire, int src, int dst) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var b =
          VkBufferMemoryBarrier.calloc(1, s)
              .sType$Default()
              .srcQueueFamilyIndex(acquire ? VK_QUEUE_FAMILY_EXTERNAL : presenter.family())
              .dstQueueFamilyIndex(acquire ? presenter.family() : VK_QUEUE_FAMILY_EXTERNAL)
              .srcAccessMask(src)
              .dstAccessMask(dst)
              .buffer(buffer)
              .offset(0)
              .size(VK_WHOLE_SIZE);
      vkCmdPipelineBarrier(
          command,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          0,
          null,
          b,
          null);
    }
  }

  void recordCopy(long destination) {
    owner();
    check(vkResetCommandBuffer(command, 0), "shared frame command reset");
    try (MemoryStack s = MemoryStack.stackPush()) {
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "shared frame command begin");
      bufferBarrier(true, 0, VK_ACCESS_TRANSFER_READ_BIT);
      transition(
          command,
          image,
          VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_QUEUE_FAMILY_IGNORED,
          VK_QUEUE_FAMILY_IGNORED,
          0,
          VK_ACCESS_TRANSFER_WRITE_BIT);
      var region = VkBufferImageCopy.calloc(1, s);
      region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      region.imageExtent().set(width, height, 1);
      vkCmdCopyBufferToImage(command, buffer, image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
      bufferBarrier(false, VK_ACCESS_TRANSFER_READ_BIT, 0);
      transition(
          command,
          image,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          VK_QUEUE_FAMILY_IGNORED,
          VK_QUEUE_FAMILY_IGNORED,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_TRANSFER_READ_BIT);
      transition(
          command,
          destination,
          VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_QUEUE_FAMILY_IGNORED,
          VK_QUEUE_FAMILY_IGNORED,
          0,
          VK_ACCESS_TRANSFER_WRITE_BIT);
      var blit = VkImageBlit.calloc(1, s);
      blit.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      blit.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      blit.srcOffsets(0).set(0, height, 0);
      blit.srcOffsets(1).set(width, 0, 1);
      blit.dstOffsets(0).set(0, 0, 0);
      blit.dstOffsets(1).set(width, height, 1);
      vkCmdBlitImage(
          command,
          image,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          destination,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          blit,
          VK_FILTER_NEAREST);
    }
  }

  void finishCopy(long destination) {
    transition(
        command,
        destination,
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
        VK_QUEUE_FAMILY_IGNORED,
        VK_QUEUE_FAMILY_IGNORED,
        VK_ACCESS_TRANSFER_WRITE_BIT,
        0);
    check(vkEndCommandBuffer(command), "shared frame command end");
  }

  static void transition(
      VkCommandBuffer cmd,
      long image,
      int before,
      int after,
      int srcFamily,
      int dstFamily,
      int src,
      int dst) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var b =
          VkImageMemoryBarrier.calloc(1, s)
              .sType$Default()
              .oldLayout(before)
              .newLayout(after)
              .srcQueueFamilyIndex(srcFamily)
              .dstQueueFamilyIndex(dstFamily)
              .srcAccessMask(src)
              .dstAccessMask(dst)
              .image(image);
      b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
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

  private void owner() {
    if (owner != Thread.currentThread())
      throw new IllegalStateException("shared frame used off owner thread");
  }

  public void close() {
    if (closed) return;
    owner();
    if (!glOwns && !submitted)
      throw new IllegalStateException("shared frame cannot be retired while released");
    waitReusable();
    acquireGl();
    glFinish();
    closed = true;
    if (glBuffer != 0) glDeleteBuffers(glBuffer);
    if (glMemory != 0) EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemory);
    if (glToVk != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToVk);
    if (glToGl != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToGl);
    if (command != null) vkFreeCommandBuffers(presenter.device(), presenter.pool(), command);
    if (fence != 0) vkDestroyFence(presenter.device(), fence, null);
    if (available != 0) vkDestroySemaphore(presenter.device(), available, null);
    if (toVk != 0) vkDestroySemaphore(presenter.device(), toVk, null);
    if (toGl != 0) vkDestroySemaphore(presenter.device(), toGl, null);
    if (image != 0) vkDestroyImage(presenter.device(), image, null);
    if (imageMemory != 0) vkFreeMemory(presenter.device(), imageMemory, null);
    if (buffer != 0) vkDestroyBuffer(presenter.device(), buffer, null);
    if (memory != 0) vkFreeMemory(presenter.device(), memory, null);
    ModelInterop.closeHandle(memoryHandle);
    ModelInterop.closeHandle(handleVk);
    ModelInterop.closeHandle(handleGl);
  }
}
