// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.util.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Deferred resident producer only. Two command/fence slots, no external memory, SharedTileOutput,
 * GL semaphores or GL consumer synchronization.
 */
final class ResidentChunkRaster implements AutoCloseable {
  static final int LIMIT = 2;
  static final long VERTEX_BUDGET = 96L * 1024 * 1024;
  final ChunkRaster source;
  final ModelInterop context;
  final List<Slot> slots = new ArrayList<>();
  long vertexBytes,
      peakVertexBytes,
      submissions,
      completions,
      publishes,
      misses,
      allocations,
      avoidedExportBytes,
      clock;
  private boolean closed;

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.residentDeferredChunks")
        && WorldSpriteDepth.typedEnabled();
  }

  /** Actual host-coherent vertex buffer capacity requested by the old preparer. */
  static int vertexBytes(TileFrame frame) {
    if (frame == null
        || frame.width < 1
        || frame.height < 1
        || (long) frame.width * frame.height > 0x200000L
        || frame.vertices.position() != 0
        || frame.vertices.remaining() < 1
        || frame.vertices.remaining() % 36 != 0
        || frame.vertices.remaining() > OwnedChunks.DEFERRED_JOB_LIMIT
        || frame.draws.size() > 12000)
      throw new IllegalArgumentException("Resident chunk geometry bounds");
    return Math.max(65536, frame.vertices.remaining());
  }

  ResidentChunkRaster(ChunkRaster source) {
    if (source == null || Thread.currentThread() != source.context.owner)
      throw new IllegalStateException("Resident chunk owner thread");
    this.source = source;
    ModelInterop retained = ModelInterop.acquireShared();
    if (retained != source.context
        || retained.device.address() != source.context.device.address()
        || retained.queue.address() != source.context.queue.address()
        || retained.family != source.context.family) {
      retained.close();
      throw new IllegalArgumentException("Resident chunk shared owner");
    }
    context = retained;
  }

  private void owner() {
    if (closed || Thread.currentThread() != context.owner)
      throw new IllegalStateException("Resident chunk owner closed/thread");
  }

  Slot acquire(int w, int h) {
    owner();
    if (w < 1 || h < 1 || (long) w * h > 0x200000L) return null;
    Slot candidate = null;
    for (var slot : slots)
      if (slot.ready()) {
        if (slot.w == w && slot.h == h) {
          slot.lastUse = ++clock;
          return slot;
        }
        if (candidate == null || slot.lastUse < candidate.lastUse) candidate = slot;
      }
    if (slots.size() < LIMIT) {
      var slot = new Slot(w, h);
      slots.add(slot);
      allocations++;
      slot.lastUse = ++clock;
      return slot;
    }
    if (candidate != null) {
      candidate.gpu.resize(w, h);
      candidate.w = w;
      candidate.h = h;
      candidate.lastUse = ++clock;
      return candidate;
    }
    misses++;
    return null;
  }

  /** Reap completed canceled jobs too, even when the deferred queue is empty. */
  void poll() {
    owner();
    for (var slot : slots) slot.ready();
  }

  private long bufferRequirements(long buffer) {
    try (var stack = MemoryStack.stackPush()) {
      var requirements = VkMemoryRequirements.calloc(stack);
      vkGetBufferMemoryRequirements(context.device, buffer, requirements);
      return requirements.size();
    }
  }

  private long probeVertices(int capacity) {
    long buffer = 0;
    try (var stack = MemoryStack.stackPush()) {
      var out = stack.mallocLong(1);
      check(
          vkCreateBuffer(
              context.device,
              VkBufferCreateInfo.calloc(stack)
                  .sType$Default()
                  .size(capacity)
                  .usage(VK_BUFFER_USAGE_VERTEX_BUFFER_BIT)
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "Resident chunk vertex probe");
      buffer = out.get(0);
      return bufferRequirements(buffer);
    } finally {
      if (buffer != 0) vkDestroyBuffer(context.device, buffer, null);
    }
  }

  final class Slot implements AutoCloseable {
    final ResidentChunkGpu gpu;
    VkCommandBuffer cmd;
    long fence, lastUse, vertexAllocation;
    int w, h;
    boolean inFlight, closedSlot;
    private ActorSceneRaster models;

    Slot(int w, int h) {
      gpu = new ResidentChunkGpu(context, source.assets);
      try (var stack = MemoryStack.stackPush()) {
        var commands = stack.mallocPointer(1);
        check(
            vkAllocateCommandBuffers(
                context.device,
                VkCommandBufferAllocateInfo.calloc(stack)
                    .sType$Default()
                    .commandPool(context.pool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1),
                commands),
            "Resident chunk commands");
        cmd = new VkCommandBuffer(commands.get(0), context.device);
        var out = stack.mallocLong(1);
        check(
            vkCreateFence(
                context.device,
                VkFenceCreateInfo.calloc(stack).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
                null,
                out),
            "Resident chunk fence");
        fence = out.get(0);
        gpu.resize(w, h);
        this.w = w;
        this.h = h;
      } catch (Throwable error) {
        closeIdle();
        throw error;
      }
    }

    boolean ready() {
      if (closedSlot) return true;
      owner();
      int result = vkGetFenceStatus(context.device, fence);
      if (result == VK_NOT_READY) return false;
      check(result, "Resident chunk fence poll");
      if (inFlight) {
        inFlight = false;
        completions++;
      }
      releasePins();
      return true;
    }

    private void releasePins() {
      if (gpu.original.lease != null) {
        gpu.original.lease.close();
        gpu.original.lease = null;
      }
      if (gpu.original.target != null) {
        gpu.original.target.refs--;
        gpu.original.target = null;
      }
    }

    private void validateOwnership(
        TileFrame frame, ChunkStore.Entry entry, ChunkAssets.Lease lease) {
      if (frame == null
          || entry == null
          || lease == null
          || lease.closed
          || lease.pinned.get(null) != source.assets.white
          || source.store.entries.get(entry.owner) != entry
          || entry.identity.w() != frame.width
          || entry.identity.h() != frame.height
          || entry.color == null
          || entry.depth == null
          || entry.color.context != context
          || entry.depth.context != context
          || entry.color.image == 0
          || entry.color.view == 0
          || entry.depth.image == 0
          || entry.depth.view == 0
          || entry.framebuffer == 0)
        throw new IllegalArgumentException("Resident chunk foreign/retired resources");
      for (var asset : lease.pinned.values())
        if (asset == null
            || !source.assets.all.contains(asset)
            || !asset.counted
            || asset.image == null
            || asset.image.context != context
            || asset.image.image == 0
            || asset.image.view == 0
            || asset.set == 0
            || asset.sampler == 0)
          throw new IllegalArgumentException("Resident chunk foreign/retired source lease");
      for (Object key : frame.textures.keySet())
        if (!lease.pinned.containsKey(key))
          throw new IllegalArgumentException("Resident chunk source missing from lease");
      for (var draw : frame.draws)
        if (!lease.pinned.containsKey(draw.texture())
            || !lease.pinned.containsKey(draw.depth())
            || !lease.pinned.containsKey(draw.mask()))
          throw new IllegalArgumentException("Resident chunk descriptor missing from lease");
    }

    void prepare(TileFrame frame, ChunkStore.Entry entry, ChunkAssets.Lease lease) {
      owner();
      if (closedSlot || inFlight || gpu.original.lease != null || gpu.original.target != null)
        throw new IllegalStateException("Resident chunk slot closed/still pinned");
      validateOwnership(frame, entry, lease);
      gpu.original.target = entry;
      entry.refs++;
      gpu.original.lease = lease;
      try {
        int capacity = vertexBytes(frame);
        if (frame.width != w || frame.height != h)
          throw new IllegalArgumentException("Resident chunk prepare dimensions");
        long need = gpu.vertexCapacity() < capacity ? probeVertices(capacity) : vertexAllocation;
        if (need < capacity || need > VERTEX_BUDGET - (vertexBytes - vertexAllocation))
          throw new UnsupportedOperationException("Resident chunk vertex allocation budget");
        try {
          gpu.prepare(frame);
        } finally {
          // Original preparation may grow its buffer before rejecting
          // a pipeline. Charge the live allocation on that path too.
          long buffer = gpu.vertexBuffer(), actual = buffer == 0 ? 0 : bufferRequirements(buffer);
          vertexBytes += actual - vertexAllocation;
          vertexAllocation = actual;
          peakVertexBytes = Math.max(peakVertexBytes, vertexBytes);
          if (actual > need || vertexBytes > VERTEX_BUDGET)
            throw new IllegalStateException("Resident chunk vertex requirements changed");
        }
      } catch (Throwable error) {
        releasePins();
        throw error;
      }
    }

    void submit(TileFrame frame) {
      submit(frame, null, List.of());
    }

    void submitMixed(TileFrame frame, SceneFrame scene, List<ResidentChunkGpu.ModelSpan> spans) {
      submit(frame, Objects.requireNonNull(scene), List.copyOf(spans));
    }

    private void submit(TileFrame frame, SceneFrame scene, List<ResidentChunkGpu.ModelSpan> spans) {
      owner();
      if (closedSlot || inFlight || gpu.original.target == null || gpu.original.lease == null)
        throw new IllegalStateException("Resident chunk submit without live pins");
      try (var stack = MemoryStack.stackPush()) {
        if (scene != null) {
          for (var texture : scene.textures.values()) {
            if (!(texture instanceof ActorSceneImage image)
                || image.atlas == null
                || !gpu.original.lease.owns(image.atlas))
              throw new IllegalArgumentException(
                  "Mixed chunk texture missing from pinned source lease");
          }
          if (models == null)
            models =
                new ActorSceneRaster(
                    context.device, context.physical, context.pipelineCacheHandle());
          models.useExternalD16(gpu.renderPass(), w, h);
          models.prepare(scene);
        }
        check(vkResetCommandBuffer(cmd, 0), "Resident chunk command reset");
        check(
            vkBeginCommandBuffer(
                cmd,
                VkCommandBufferBeginInfo.calloc(stack)
                    .sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
            "Resident chunk command begin");
        if (scene == null) gpu.record(cmd, frame);
        else gpu.recordMixed(cmd, frame, models, scene, spans);
        check(vkEndCommandBuffer(cmd), "Resident chunk command end");
        check(vkResetFences(context.device, fence), "Resident chunk fence reset");
        inFlight = true;
        check(
            vkQueueSubmit(
                context.queue,
                VkSubmitInfo.calloc(stack)
                    .sType$Default()
                    .pCommandBuffers(stack.pointers(cmd.address())),
                fence),
            "Resident chunk submit");
        submissions++;
        avoidedExportBytes += 6L * w * h;
      } catch (Throwable error) {
        // A submit failure after fence reset has uncertain GPU ownership.
        // Keep the target, atlas and model raster until idle is proven.
        if (scene != null && !inFlight) {
          if (models != null) models.discardExternalRecording();
          releasePins();
        }
        throw error;
      }
    }

    private void closeIdle() {
      if (closedSlot) return;
      releasePins();
      if (models != null) models.close();
      gpu.close();
      vertexBytes -= vertexAllocation;
      vertexAllocation = 0;
      if (fence != 0) {
        vkDestroyFence(context.device, fence, null);
        fence = 0;
      }
      if (cmd != null) {
        vkFreeCommandBuffers(context.device, context.pool, cmd);
        cmd = null;
      }
      closedSlot = true;
    }

    public void close() {
      if (closedSlot) return;
      owner();
      if (!ready()) throw new IllegalStateException("Resident chunk close while pending");
      closeIdle();
      slots.remove(this);
    }
  }

  /**
   * Caller must already have proven device idle using the existing owner teardown. Never called
   * from an uncertain/failed earlier teardown.
   */
  void closeAfterIdle() {
    if (closed) return;
    owner();
    for (var slot : slots) slot.closeIdle();
    slots.clear();
    closed = true;
    context.close();
  }

  public void close() {
    if (closed) return;
    owner();
    for (var slot : slots)
      if (!slot.ready())
        throw new IllegalStateException("Resident chunk owner close while pending");
    closeAfterIdle();
  }
}
