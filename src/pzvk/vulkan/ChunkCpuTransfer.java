// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.ByteBuffer;
import java.util.Objects;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/** Render-owner CPU staging on the chunk queue. No GL object or external ownership. */
final class ChunkCpuTransfer implements AutoCloseable {
  static final long PAYLOAD_LIMIT = 64L * 1024 * 1024, ALLOCATION_LIMIT = 96L * 1024 * 1024;
  final ModelInterop context;
  final long capacity;
  long allocated, buffer, memory, fence;
  ByteBuffer mapped;
  private VkCommandBuffer command;
  private long commandAddress;
  private boolean mappedMemory, recording, inFlight, uncertain, failed, closed;

  ChunkCpuTransfer(ModelInterop context, long capacity) {
    this.context = Objects.requireNonNull(context);
    this.capacity = capacity;
    owner();
    if (capacity < 1 || capacity > PAYLOAD_LIMIT || capacity > Integer.MAX_VALUE)
      throw new IllegalArgumentException("chunk CPU transfer payload budget");
    try (MemoryStack stack = MemoryStack.stackPush()) {
      var out = stack.mallocLong(1);
      check(
          vkCreateBuffer(
              context.device,
              VkBufferCreateInfo.calloc(stack)
                  .sType$Default()
                  .size(capacity)
                  .usage(VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "chunk CPU staging buffer");
      buffer = out.get(0);
      var requirements = VkMemoryRequirements.calloc(stack);
      vkGetBufferMemoryRequirements(context.device, buffer, requirements);
      allocated = requirements.size();
      if (allocated < capacity || allocated > ALLOCATION_LIMIT)
        throw new UnsupportedOperationException("chunk CPU transfer allocation budget");
      int type =
          ChunkImages.memoryType(
              context,
              requirements.memoryTypeBits(),
              VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
              stack);
      check(
          vkAllocateMemory(
              context.device,
              VkMemoryAllocateInfo.calloc(stack)
                  .sType$Default()
                  .allocationSize(allocated)
                  .memoryTypeIndex(type),
              null,
              out),
          "chunk CPU staging memory");
      memory = out.get(0);
      check(vkBindBufferMemory(context.device, buffer, memory, 0), "chunk CPU staging bind");
      var pointer = stack.mallocPointer(1);
      check(vkMapMemory(context.device, memory, 0, capacity, 0, pointer), "chunk CPU staging map");
      mappedMemory = true;
      mapped = MemoryUtil.memByteBuffer(pointer.get(0), (int) capacity);
      check(
          vkCreateFence(
              context.device,
              VkFenceCreateInfo.calloc(stack).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
              null,
              out),
          "chunk CPU staging fence");
      fence = out.get(0);
      check(
          vkAllocateCommandBuffers(
              context.device,
              VkCommandBufferAllocateInfo.calloc(stack)
                  .sType$Default()
                  .commandPool(context.pool)
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              pointer),
          "chunk CPU staging commands");
      commandAddress = pointer.get(0);
      command = new VkCommandBuffer(commandAddress, context.device);
    } catch (Throwable error) {
      try {
        close();
      } catch (Throwable cleanup) {
        error.addSuppressed(cleanup);
      }
      throw error;
    }
  }

  private void owner() {
    if (Thread.currentThread() != context.owner)
      throw new IllegalStateException("chunk CPU staging owner thread");
    if (closed) throw new IllegalStateException("chunk CPU staging closed");
    if (context.device == null || context.queue == null || context.pool == 0)
      throw new IllegalStateException("chunk CPU staging owner unavailable");
  }

  boolean ready() {
    owner();
    if (failed) throw new IllegalStateException("chunk CPU staging faulted");
    if (recording) return false;
    if (!inFlight) return true;
    try {
      int result = vkGetFenceStatus(context.device, fence);
      if (result == VK_NOT_READY) return false;
      check(result, "chunk CPU staging completion");
    } catch (Throwable error) {
      failed = true;
      throw error;
    }
    inFlight = false;
    return true;
  }

  /** Fill mapped bytes only after ready(), and before this command is submitted. */
  VkCommandBuffer begin() {
    owner();
    if (recording) throw new IllegalStateException("chunk CPU staging already recording");
    if (!ready()) throw new IllegalStateException("chunk CPU staging still in flight");
    try (MemoryStack stack = MemoryStack.stackPush()) {
      check(vkResetCommandBuffer(command, 0), "chunk CPU staging reset");
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(stack)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "chunk CPU staging begin");
      recording = true;
      var barrier =
          VkBufferMemoryBarrier.calloc(1, stack)
              .sType$Default()
              .buffer(buffer)
              .offset(0)
              .size(capacity)
              .srcAccessMask(VK_ACCESS_HOST_WRITE_BIT)
              .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT)
              .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
      vkCmdPipelineBarrier(
          command,
          VK_PIPELINE_STAGE_HOST_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          0,
          null,
          barrier,
          null);
      return command;
    } catch (Throwable error) {
      failed = true;
      throw error;
    }
  }

  void submit() {
    owner();
    if (failed) throw new IllegalStateException("chunk CPU staging faulted");
    if (!recording) throw new IllegalStateException("chunk CPU staging is not recording");
    try (MemoryStack stack = MemoryStack.stackPush()) {
      check(vkEndCommandBuffer(command), "chunk CPU staging end");
      recording = false;
      check(vkResetFences(context.device, fence), "chunk CPU staging fence reset");
      var submit =
          VkSubmitInfo.calloc(stack)
              .sType$Default()
              .pCommandBuffers(stack.pointers(command.address()));
      // A failed submit may leave its fence unsignalled. Only exceptional
      // queue-idle cleanup can prove that its command and bytes are unused.
      uncertain = true;
      check(vkQueueSubmit(context.queue, submit, fence), "chunk CPU staging submit");
      inFlight = true;
      uncertain = false;
    } catch (Throwable error) {
      failed = true;
      throw error;
    }
  }

  public void close() {
    if (Thread.currentThread() != context.owner)
      throw new IllegalStateException("chunk CPU staging close owner thread");
    if (closed) return;
    if (context.device == null)
      throw new IllegalStateException("chunk CPU staging close owner unavailable");
    // Never free possibly submitted resources after a timeout/device error.
    // Keep this object intact so the owning fault/shutdown path can retry.
    if (uncertain) {
      check(vkQueueWaitIdle(context.queue), "chunk CPU staging uncertain cleanup");
      uncertain = false;
      inFlight = false;
    } else if (inFlight) {
      check(
          vkWaitForFences(context.device, fence, true, 2_000_000_000L),
          "chunk CPU staging cleanup fence");
      inFlight = false;
    }
    if (commandAddress != 0) {
      try (MemoryStack stack = MemoryStack.stackPush()) {
        vkFreeCommandBuffers(context.device, context.pool, stack.pointers(commandAddress));
      }
      commandAddress = 0;
      command = null;
    }
    if (fence != 0) {
      vkDestroyFence(context.device, fence, null);
      fence = 0;
    }
    if (mappedMemory) {
      vkUnmapMemory(context.device, memory);
      mappedMemory = false;
    }
    mapped = null;
    if (buffer != 0) {
      vkDestroyBuffer(context.device, buffer, null);
      buffer = 0;
    }
    if (memory != 0) {
      vkFreeMemory(context.device, memory, null);
      memory = 0;
    }
    allocated = 0;
    recording = false;
    closed = true;
  }
}
