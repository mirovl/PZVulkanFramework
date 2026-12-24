// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Temporary outbound-only corpse-atlas buffer, never mapped by either API. Private Vulkan targets
 * -> GPU buffer -> the legacy atlas consumer. Remove with stage 4.
 */
final class WorldBodyExport implements AutoCloseable {
  final ModelInterop context;
  final long capacity;
  long buffer, memory, memoryHandle, allocated, toVk, toGl, handleVk, handleGl, fence;
  int glMemory, glBuffer, glToVk, glToGl;
  VkCommandBuffer init, command;
  boolean submitted, orphanGl;

  WorldBodyExport(ModelInterop context, long capacity) {
    this.context = context;
    this.capacity = capacity;
    int bound = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var ptr = s.mallocPointer(1);
      int usage = VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT;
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
          == 0) throw new UnsupportedOperationException("atlas buffer export unavailable");
      var ext =
          VkExternalMemoryBufferCreateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
      check(
          vkCreateBuffer(
              context.device,
              VkBufferCreateInfo.calloc(s)
                  .sType$Default()
                  .pNext(ext)
                  .size(capacity)
                  .usage(usage)
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "atlas buffer");
      buffer = out.get(0);
      var req = VkMemoryRequirements.calloc(s);
      vkGetBufferMemoryRequirements(context.device, buffer, req);
      allocated = req.size();
      if (allocated > 96L * 1024 * 1024)
        throw new UnsupportedOperationException("atlas transfer allocation budget");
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
                  .pNext(export.address())
                  .allocationSize(allocated)
                  .memoryTypeIndex(
                      ChunkImages.memoryType(
                          context, req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT, s)),
              null,
              out),
          "atlas buffer memory");
      memory = out.get(0);
      check(vkBindBufferMemory(context.device, buffer, memory, 0), "atlas buffer bind");
      check(
          KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(
              context.device,
              VkMemoryGetWin32HandleInfoKHR.calloc(s)
                  .sType$Default()
                  .memory(memory)
                  .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT),
              ptr),
          "atlas memory export");
      memoryHandle = ptr.get(0);
      glMemory = EXTMemoryObject.glCreateMemoryObjectsEXT();
      EXTMemoryObject.glMemoryObjectParameteriEXT(
          glMemory, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, 1);
      EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
          glMemory, allocated, EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, memoryHandle);
      glBuffer = GL15.glGenBuffers();
      GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, glBuffer);
      EXTMemoryObject.glBufferStorageMemEXT(GL21.GL_PIXEL_PACK_BUFFER, capacity, glMemory, 0);
      toVk = context.semaphore();
      toGl = context.semaphore();
      glToVk = context.importSemaphore(toVk);
      handleVk = context.exportedHandles.remove(context.exportedHandles.size() - 1);
      glToGl = context.importSemaphore(toGl);
      handleGl = context.exportedHandles.remove(context.exportedHandles.size() - 1);
      check(
          vkCreateFence(
              context.device,
              VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
              null,
              out),
          "atlas fence");
      fence = out.get(0);
      var commands = s.mallocPointer(2);
      check(
          vkAllocateCommandBuffers(
              context.device,
              VkCommandBufferAllocateInfo.calloc(s)
                  .sType$Default()
                  .commandPool(context.pool)
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(2),
              commands),
          "atlas commands");
      init = new VkCommandBuffer(commands.get(0), context.device);
      command = new VkCommandBuffer(commands.get(1), context.device);
      check(
          vkBeginCommandBuffer(init, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
          "atlas init begin");
      barrier(init, false, 0, 0);
      check(vkEndCommandBuffer(init), "atlas init end");
      check(vkResetFences(context.device, fence), "atlas init fence");
      check(
          vkQueueSubmit(
              context.queue,
              VkSubmitInfo.calloc(s)
                  .sType$Default()
                  .pCommandBuffers(s.pointers(init.address()))
                  .pSignalSemaphores(s.longs(toGl)),
              fence),
          "atlas init submit");
      submitted = true;
      SharedModelTarget.checkGl("atlas buffer import");
    } catch (Throwable e) {
      close();
      throw e;
    } finally {
      GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, bound);
    }
  }

  boolean ready() {
    int r = vkGetFenceStatus(context.device, fence);
    if (r == VK_NOT_READY) return false;
    check(r, "atlas fence poll");
    return true;
  }

  void await() {
    if (!ready())
      check(
          vkWaitForFences(context.device, fence, true, 2_000_000_000L), "atlas export completion");
  }

  static void clearLegacyAtlas(
      zombie.core.textures.TextureFBO fbo,
      zombie.core.textures.Texture color,
      zombie.core.textures.Texture depth) {
    GL11.glPushAttrib(GL11.GL_ALL_ATTRIB_BITS);
    try {
      GL11.glDisable(GL11.GL_SCISSOR_TEST);
      GL11.glDepthMask(true);
      GL11.glColorMask(true, true, true, true);
      fbo.setTextureAndDepth(color, depth);
      fbo.startDrawing(true, true);
      fbo.endDrawing();
    } finally {
      GL11.glPopAttrib();
    }
  }

  void initializeCycle() {
    beginGl();
    endGl();
    await();
  }

  void export(
      WorldBodyPair pair, int colorTexture, int depthTexture, int x, int y, int width, int height) {
    pair.valid(pair.generation, pair.version);
    int w = pair.w, h = pair.h;
    if (pair.host.device.address() != context.device.address()
        || pair.host.queue.address() != context.queue.address()
        || colorTexture <= 0
        || depthTexture <= 0
        || x < 0
        || y < 0
        || width < 1
        || height < 1
        || (long) x + width > w
        || (long) y + height > h
        || (long) w * h * 6 > capacity)
      throw new IllegalArgumentException("Body outbound contract");
    await();
    var cmd = begin();
    pair.raster.exportDestination(cmd, buffer, w, h);
    submit();
    beginGl();
    int active = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE),
        pbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
    GL13.glActiveTexture(GL13.GL_TEXTURE0);
    int bound = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
    int[] names = {
      GL11.GL_UNPACK_ALIGNMENT,
      GL11.GL_UNPACK_ROW_LENGTH,
      GL11.GL_UNPACK_SKIP_PIXELS,
      GL11.GL_UNPACK_SKIP_ROWS,
      GL11.GL_UNPACK_SWAP_BYTES,
      GL12.GL_UNPACK_IMAGE_HEIGHT,
      GL12.GL_UNPACK_SKIP_IMAGES
    };
    int[] old = new int[names.length];
    for (int i = 0; i < names.length; i++) {
      old[i] = GL11.glGetInteger(names[i]);
      GL11.glPixelStorei(names[i], i == 0 ? 1 : i == 1 ? w : 0);
    }
    try {
      GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, glBuffer);
      GL11.glBindTexture(GL11.GL_TEXTURE_2D, colorTexture);
      GL11.glTexSubImage2D(
          GL11.GL_TEXTURE_2D,
          0,
          x,
          y,
          width,
          height,
          GL11.GL_RGBA,
          GL11.GL_UNSIGNED_BYTE,
          ((long) y * w + x) * 4);
      GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthTexture);
      GL11.glTexSubImage2D(
          GL11.GL_TEXTURE_2D,
          0,
          x,
          y,
          width,
          height,
          GL11.GL_DEPTH_COMPONENT,
          GL11.GL_UNSIGNED_SHORT,
          (long) w * h * 4 + ((long) y * w + x) * 2);
      SharedModelTarget.checkGl("body pair outbound export");
    } finally {
      GL11.glBindTexture(GL11.GL_TEXTURE_2D, bound);
      GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, pbo);
      for (int i = 0; i < names.length; i++) GL11.glPixelStorei(names[i], old[i]);
      GL13.glActiveTexture(active);
      endGl();
      await();
    }
  }

  void copy(
      VkCommandBuffer cmd,
      MemoryStack s,
      FoundationResources.Image im,
      int aspect,
      int layout,
      long offset) {
    var b =
        VkImageMemoryBarrier.calloc(1, s)
            .sType$Default()
            .image(im.image)
            .oldLayout(layout)
            .newLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
            .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT)
            .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
    b.subresourceRange().aspectMask(aspect).levelCount(1).layerCount(1);
    vkCmdPipelineBarrier(
        cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, null, null, b);
    var region = VkBufferImageCopy.calloc(1, s).bufferOffset(offset);
    region
        .imageSubresource()
        .aspectMask(aspect == VK_IMAGE_ASPECT_COLOR_BIT ? aspect : VK_IMAGE_ASPECT_DEPTH_BIT)
        .layerCount(1);
    region.imageExtent().set(im.w, im.h, 1);
    vkCmdCopyImageToBuffer(cmd, im.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer, region);
    b.oldLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
        .newLayout(layout)
        .srcAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
        .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
    vkCmdPipelineBarrier(
        cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, null, null, b);
  }

  void beginGl() {
    orphanGl = true;
    try (MemoryStack s = MemoryStack.stackPush()) {
      EXTSemaphore.glWaitSemaphoreEXT(glToGl, s.ints(glBuffer), s.mallocInt(0), s.mallocInt(0));
    }
  }

  void endGl() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      EXTSemaphore.glSignalSemaphoreEXT(glToVk, s.ints(glBuffer), s.mallocInt(0), s.mallocInt(0));
    }
    GL11.glFlush();
  }

  VkCommandBuffer begin() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      check(vkResetCommandBuffer(command, 0), "atlas reset");
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "atlas begin");
      barrier(command, true, 0, VK_ACCESS_TRANSFER_WRITE_BIT);
      return command;
    }
  }

  void submit() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      barrier(command, false, VK_ACCESS_TRANSFER_WRITE_BIT, 0);
      check(vkEndCommandBuffer(command), "atlas end");
      check(vkResetFences(context.device, fence), "atlas fence reset");
      check(
          vkQueueSubmit(
              context.queue,
              VkSubmitInfo.calloc(s)
                  .sType$Default()
                  .pCommandBuffers(s.pointers(command.address()))
                  .waitSemaphoreCount(1)
                  .pWaitSemaphores(s.longs(toVk))
                  .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
                  .pSignalSemaphores(s.longs(toGl)),
              fence),
          "atlas submit");
      submitted = true;
      orphanGl = false;
    }
  }

  private void barrier(VkCommandBuffer cmd, boolean acquire, int src, int dst) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var b =
          VkBufferMemoryBarrier.calloc(1, s)
              .sType$Default()
              .buffer(buffer)
              .size(VK_WHOLE_SIZE)
              .srcAccessMask(src)
              .dstAccessMask(dst)
              .srcQueueFamilyIndex(acquire ? VK_QUEUE_FAMILY_EXTERNAL : context.family)
              .dstQueueFamilyIndex(acquire ? context.family : VK_QUEUE_FAMILY_EXTERNAL);
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          0,
          null,
          b,
          null);
    }
  }

  /** Caller must prove the fence complete; only exceptional construction cleanup waits. */
  public void close() {
    if (submitted && fence != 0 && !ready())
      check(
          vkWaitForFences(context.device, fence, true, 2_000_000_000L),
          "atlas exceptional cleanup");
    // Never block GL on a Vulkan semaphore before proving its submission completed.
    // A failed/timeout wait above leaves every queued resource intact.
    if (orphanGl) GL11.glFinish();
    if (glBuffer != 0) GL15.glDeleteBuffers(glBuffer);
    if (glMemory != 0) EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemory);
    if (glToVk != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToVk);
    if (glToGl != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToGl);
    if (buffer != 0) vkDestroyBuffer(context.device, buffer, null);
    if (memory != 0) vkFreeMemory(context.device, memory, null);
    if (toVk != 0) vkDestroySemaphore(context.device, toVk, null);
    if (toGl != 0) vkDestroySemaphore(context.device, toGl, null);
    if (fence != 0) vkDestroyFence(context.device, fence, null);
    if (command != null) vkFreeCommandBuffers(context.device, context.pool, command);
    if (init != null) vkFreeCommandBuffers(context.device, context.pool, init);
    ModelInterop.closeHandle(memoryHandle);
    ModelInterop.closeHandle(handleVk);
    ModelInterop.closeHandle(handleGl);
    buffer = memory = fence = toVk = toGl = memoryHandle = handleVk = handleGl = 0;
    glBuffer = glMemory = glToVk = glToGl = 0;
    command = init = null;
  }
}
