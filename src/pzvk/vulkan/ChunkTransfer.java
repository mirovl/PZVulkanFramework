// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Reusable atlas-import buffer, never mapped by either API. GPU semaphore cycle: Vulkan release ->
 * GL pack -> Vulkan image upload -> release back to GL.
 */
final class ChunkTransfer implements AutoCloseable {
  final ModelInterop context;
  final long capacity;
  long buffer, memory, memoryHandle, allocated, toVk, toGl, handleVk, handleGl, fence;
  int glMemory, glBuffer, glToVk, glToGl;
  VkCommandBuffer init, command;
  boolean submitted, orphanGl;

  ChunkTransfer(ModelInterop context, long capacity) {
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
                  .pNext(export)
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
    return begin(VK_ACCESS_TRANSFER_READ_BIT);
  }

  VkCommandBuffer begin(int access) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      check(vkResetCommandBuffer(command, 0), "atlas reset");
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "atlas begin");
      barrier(command, true, 0, access);
      return command;
    }
  }

  void submit() {
    submit(VK_ACCESS_TRANSFER_READ_BIT);
  }

  void submit(int access) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      barrier(command, false, access, 0);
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
    if (orphanGl) GL11.glFinish();
    if (submitted && fence != 0 && !ready())
      check(
          vkWaitForFences(context.device, fence, true, 2_000_000_000L),
          "atlas exceptional cleanup");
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
