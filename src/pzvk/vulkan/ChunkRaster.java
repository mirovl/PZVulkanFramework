// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.util.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Private Vulkan attachments. Only the compatibility buffer crosses API boundaries. Admission never
 * waits for a GPU: a busy pool selects native rendering before submission.
 */
final class ChunkRaster implements AutoCloseable {
  static final int LIMIT = 2;
  static final long TARGET_BUDGET = 96L * 1024 * 1024;
  final ModelInterop context;
  final ChunkAssets assets;
  final ChunkStore store;
  final List<Slot> slots = new ArrayList<>();
  long reserved, submissions, misses, allocations, clock;
  private final boolean releaseContext;

  ChunkRaster(ModelInterop context, boolean releaseContext) {
    this.context = context;
    this.releaseContext = releaseContext;
    assets = new ChunkAssets(context);
    store = new ChunkStore(context);
  }

  Slot acquire(int w, int h) {
    if (Thread.currentThread() != context.owner)
      throw new IllegalStateException("chunk owner thread");
    long bytes = (long) w * h * 12;
    if (w < 1 || h < 1 || bytes > TARGET_BUDGET) return null;
    Slot reusable = null;
    for (Slot slot : slots)
      if (slot.ready()) {
        if (slot.w == w && slot.h == h) {
          slot.lastUse = ++clock;
          return slot;
        }
        if (reusable == null || slot.lastUse < reusable.lastUse) reusable = slot;
      }
    if (slots.size() < LIMIT && reserved + bytes <= TARGET_BUDGET) {
      Slot slot = new Slot(w, h);
      slots.add(slot);
      reserved += bytes;
      allocations++;
      slot.lastUse = ++clock;
      return slot;
    }
    if (reusable != null
        && reserved - (long) reusable.w * reusable.h * 12 + bytes <= TARGET_BUDGET) {
      reserved -= (long) reusable.w * reusable.h * 12;
      reusable.reshape(w, h);
      reserved += bytes;
      allocations++;
      reusable.lastUse = ++clock;
      return reusable;
    }
    misses++;
    return null;
  }

  final class Slot implements AutoCloseable {
    final ChunkGpu gpu;
    VkCommandBuffer cmd;
    SharedTileOutput output;
    long fence, toVk, toGl, handleVk, handleGl, consumed, lastUse;
    int glToVk, glToGl, w, h;
    boolean returnSignal;

    Slot(int w, int h) {
      gpu = new ChunkGpu(context, assets);
      try (MemoryStack s = MemoryStack.stackPush()) {
        var p = s.mallocPointer(1);
        var l = s.mallocLong(1);
        check(
            vkAllocateCommandBuffers(
                context.device,
                VkCommandBufferAllocateInfo.calloc(s)
                    .sType$Default()
                    .commandPool(context.pool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1),
                p),
            "chunk commands");
        cmd = new VkCommandBuffer(p.get(0), context.device);
        check(
            vkCreateFence(
                context.device,
                VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
                null,
                l),
            "chunk fence");
        fence = l.get(0);
        toVk = context.semaphore();
        toGl = context.semaphore();
        glToVk = context.importSemaphore(toVk);
        handleVk = context.exportedHandles.remove(context.exportedHandles.size() - 1);
        glToGl = context.importSemaphore(toGl);
        handleGl = context.exportedHandles.remove(context.exportedHandles.size() - 1);
        reshape(w, h);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    boolean ready() {
      int result = vkGetFenceStatus(context.device, fence);
      if (result == VK_NOT_READY) return false;
      check(result, "chunk fence poll");
      if (consumed != 0) {
        int state = GL32.glClientWaitSync(consumed, 0, 0);
        if (state == GL32.GL_TIMEOUT_EXPIRED) return false;
        if (state == GL32.GL_WAIT_FAILED) throw new IllegalStateException("chunk consumer fence");
        GL32.glDeleteSync(consumed);
        consumed = 0;
      }
      releasePins();
      return true;
    }

    void reshape(int width, int height) {
      // Caller has proved both APIs finished. A pending binary return signal is
      // still consumed by the next submission, even if its old buffer was retired.
      if (output != null) {
        output.close();
        output.closeVulkan();
        output = null;
      }
      gpu.resize(width, height);
      output = new SharedTileOutput(context.device, context.physical, width, height);
      output.ensureGl();
      w = width;
      h = height;
    }

    void releasePins() {
      if (gpu.lease != null) {
        gpu.lease.close();
        gpu.lease = null;
      }
      if (gpu.target != null) {
        gpu.target.refs--;
        gpu.target = null;
      }
    }

    void prepare(TileFrame frame, ChunkStore.Entry target, ChunkAssets.Lease lease) {
      if (gpu.target != null || gpu.lease != null)
        throw new IllegalStateException("chunk slot still pinned");
      gpu.target = target;
      target.refs++;
      gpu.lease = lease;
      try {
        gpu.prepare(frame);
      } catch (Throwable e) {
        releasePins();
        throw e;
      }
    }

    void prepare(TileFrame frame) {
      ChunkAssets.Lease lease = assets.request(frame);
      if (lease == null) throw new IllegalStateException("test atlas cold");
      var identity =
          new ChunkStore.Identity(this, null, null, null, 0, 0, frame.width, frame.height, false);
      var target = store.acquire(this, identity, gpu.renderPass);
      if (target == null) {
        lease.close();
        throw new IllegalStateException("test store busy");
      }
      prepare(frame, target, lease);
    }

    void submit(TileFrame frame) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        check(vkResetCommandBuffer(cmd, 0), "chunk reset");
        check(
            vkBeginCommandBuffer(
                cmd,
                VkCommandBufferBeginInfo.calloc(s)
                    .sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
            "chunk begin");
        gpu.record(cmd, 0, frame, output);
        check(vkEndCommandBuffer(cmd), "chunk end");
        var submit =
            VkSubmitInfo.calloc(s)
                .sType$Default()
                .pCommandBuffers(s.pointers(cmd.address()))
                .pSignalSemaphores(s.longs(toGl));
        if (returnSignal)
          submit
              .waitSemaphoreCount(1)
              .pWaitSemaphores(s.longs(toVk))
              .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_TRANSFER_BIT));
        check(vkResetFences(context.device, fence), "chunk reset fence");
        check(vkQueueSubmit(context.queue, submit, fence), "chunk submit");
        returnSignal = false;
        output.externalOwned = true;
        submissions++;
        EXTSemaphore.glWaitSemaphoreEXT(
            glToGl, s.ints(output.glBuffer), s.mallocInt(0), s.mallocInt(0));
      }
    }

    void consumed() {
      try (MemoryStack s = MemoryStack.stackPush()) {
        EXTSemaphore.glSignalSemaphoreEXT(
            glToVk, s.ints(output.glBuffer), s.mallocInt(0), s.mallocInt(0));
        returnSignal = true;
        consumed = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        GL11.glFlush();
        SharedModelTarget.checkGl("chunk buffer handoff");
      }
    }

    public void close() {
      if (consumed != 0) {
        GL32.glDeleteSync(consumed);
        consumed = 0;
      }
      if (output != null) {
        output.close();
        output.closeVulkan();
        output = null;
      }
      releasePins();
      gpu.close();
      if (glToVk != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToVk);
      if (glToGl != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToGl);
      if (toVk != 0) vkDestroySemaphore(context.device, toVk, null);
      if (toGl != 0) vkDestroySemaphore(context.device, toGl, null);
      if (fence != 0) vkDestroyFence(context.device, fence, null);
      if (cmd != null) vkFreeCommandBuffers(context.device, context.pool, cmd);
      ModelInterop.closeHandle(handleVk);
      ModelInterop.closeHandle(handleGl);
    }
  }

  public void close() {
    // Teardown only. No finish/device-idle/wait-for-fence in the submission path.
    GL11.glFinish();
    check(vkDeviceWaitIdle(context.device), "chunk teardown");
    for (Slot slot : slots) slot.releasePins();
    store.close();
    for (Slot slot : slots) slot.close();
    slots.clear();
    reserved = 0;
    assets.close();
    if (releaseContext) context.close();
  }
}
