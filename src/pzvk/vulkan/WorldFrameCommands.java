// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Serial private submissions over an already imported world destination. No external ownership or
 * source lifetime ends before the actual fence.
 */
final class WorldFrameCommands implements AutoCloseable {
  private static final long WAIT_NANOS = 2_000_000_000L;
  final ModelInterop host;
  final FoundationDevice device;
  private VkCommandBuffer command;
  private long fence;
  private boolean inFlight, failed, closed;
  private WorldFramePacket pendingFrame, failedFrame;
  long submissions, completions;

  WorldFrameCommands(ModelInterop host, FoundationDevice device) {
    this.host = host;
    this.device = device;
    owner();
    if (host.device.address() != device.device.address()
        || host.queue.address() != device.queue.address()
        || host.family != device.family)
      throw new IllegalArgumentException("World private command owner mismatch");
    try (var stack = MemoryStack.stackPush()) {
      var out = stack.mallocLong(1);
      check(
          vkCreateFence(
              device.device,
              VkFenceCreateInfo.calloc(stack).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
              null,
              out),
          "world private fence");
      fence = out.get(0);
      var pointer = stack.mallocPointer(1);
      check(
          vkAllocateCommandBuffers(
              device.device,
              VkCommandBufferAllocateInfo.calloc(stack)
                  .sType$Default()
                  .commandPool(host.pool)
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              pointer),
          "world private command");
      command = new VkCommandBuffer(pointer.get(0), device.device);
    } catch (Throwable error) {
      destroyIdle();
      throw error;
    }
  }

  private void owner() {
    device.owner();
    if (Thread.currentThread() != host.owner)
      throw new IllegalStateException("World private command render owner changed");
  }

  /** The caller prepares the raster only after the previous submission ends. */
  void run(WorldFrameRaster raster, WorldFramePacket frame) {
    owner();
    if (closed || failed) throw new IllegalStateException("World private commands closed/failed");
    if (raster == null
        || raster.device != device
        || raster.host != host
        || frame == null
        || !frame.sealed
        || frame.closed
        || frame.ops.isEmpty())
      throw new IllegalArgumentException("World private prepared packet contract");
    await();
    try (var stack = MemoryStack.stackPush()) {
      check(vkResetCommandBuffer(command, 0), "world private command reset");
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(stack)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "world private command begin");
      var memory =
          VkMemoryBarrier.calloc(1, stack)
              .sType$Default()
              .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
              .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
      vkCmdPipelineBarrier(
          command,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          0,
          memory,
          null,
          null);
      raster.record(command, frame);
      check(vkEndCommandBuffer(command), "world private command end");
      check(vkResetFences(device.device, fence), "world private fence reset");
      var submit =
          VkSubmitInfo.calloc(stack)
              .sType$Default()
              .pCommandBuffers(stack.pointers(command.address()));
      // An error returned by queue submission does not prove that the
      // driver never consumed the packet. Keep its pins on that path too.
      pendingFrame = frame;
      inFlight = true;
      check(vkQueueSubmit(device.queue, submit, fence), "world private submit");
      submissions++;
      await();
    } catch (Throwable error) {
      failed = true;
      if (inFlight && pendingFrame == frame) failedFrame = frame;
      throw error;
    }
  }

  /** Timeout/error leaves both the command and its source packet owned here. */
  void await() {
    owner();
    if (closed || !inFlight) return;
    check(
        vkWaitForFences(device.device, fence, true, WAIT_NANOS), "world private completion fence");
    inFlight = false;
    pendingFrame = null;
    completions++;
  }

  boolean pinsSafe(WorldFramePacket frame) {
    owner();
    return frame != pendingFrame;
  }

  boolean hasPending() {
    owner();
    return inFlight;
  }

  private void destroyIdle() {
    if (command != null) {
      vkFreeCommandBuffers(device.device, host.pool, command);
      command = null;
    }
    if (fence != 0) {
      vkDestroyFence(device.device, fence, null);
      fence = 0;
    }
  }

  public void close() {
    owner();
    if (closed) return;
    await();
    // Successful calls leave packet closure to the caller. Only a failed
    // submitted packet transfers cleanup responsibility to this owner.
    if (failedFrame != null) {
      failedFrame.close();
      failedFrame = null;
    }
    destroyIdle();
    closed = true;
  }
}
