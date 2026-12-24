// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Experimental complete private canvas. Its contents are born in Vulkan; no native destination
 * image or GL/Vulkan destination transport is used. Each call completes its fence before the caller
 * may release packet sources.
 */
final class FullFrameCanvas implements AutoCloseable {
  static final long MAX_PIXELS = 16_777_216L;
  private static final long WAIT_NS = 2_000_000_000L;
  private static final float[] BLACK = {0f, 0f, 0f, 1f};
  final int width, height;
  final WorldFrameRaster raster;
  final ModelInterop host;
  final FoundationDevice gpu;
  final int depthFormat;
  private long pool, fence, epoch = -1;
  private VkCommandBuffer command;
  private boolean submitted, uncertain, failed, closed;
  long clears, submissions, packets, actorLayers, chunkDraws;

  FullFrameCanvas(ModelInterop host, FoundationDevice gpu, int logicalW, int logicalH) {
    if (host == null
        || gpu == null
        || host.device == null
        || host.queue == null
        || gpu.device == null
        || gpu.queue == null
        || host.device.address() != gpu.device.address()
        || host.queue.address() != gpu.queue.address()
        || host.family != gpu.family
        || Thread.currentThread() != host.owner
        || Thread.currentThread() != gpu.owner)
      throw new IllegalArgumentException("Full-frame canvas device/queue/thread ownership");
    if (logicalW < 1 || logicalH < 1 || (long) logicalW * logicalH > MAX_PIXELS)
      throw new IllegalArgumentException("Full-frame canvas pixel budget");
    this.host = host;
    this.gpu = gpu;
    width = logicalW;
    height = logicalH;
    try (var stack = MemoryStack.stackPush()) {
      var properties = VkPhysicalDeviceProperties.calloc(stack);
      vkGetPhysicalDeviceProperties(gpu.physical, properties);
      if (width > properties.limits().maxImageDimension2D()
          || height > properties.limits().maxImageDimension2D()
          || width > properties.limits().maxFramebufferWidth()
          || height > properties.limits().maxFramebufferHeight())
        throw new IllegalArgumentException("Full-frame canvas physical extent limit");
    }
    depthFormat =
        depthSupported(gpu, VK_FORMAT_D32_SFLOAT_S8_UINT)
            ? VK_FORMAT_D32_SFLOAT_S8_UINT
            : VK_FORMAT_D32_SFLOAT;
    if (!depthSupported(gpu, depthFormat))
      throw new UnsupportedOperationException("Full-frame private depth unavailable");
    raster = new WorldFrameRaster(host, gpu);
    try (var stack = MemoryStack.stackPush()) {
      // Exact extents deliberately avoid the legacy transfer power-of-two
      // canvas. D24 transport and driver-profile selection are not involved.
      raster.actors.usePrivate(width, height, depthFormat);
      raster.w = width;
      raster.h = height;
      raster.format = depthFormat;
      raster.floatDepthPolicy = false;
      raster.actors.destinationX = 0;
      raster.actors.destinationY = 0;
      var out = stack.mallocLong(1);
      check(
          vkCreateCommandPool(
              gpu.device,
              VkCommandPoolCreateInfo.calloc(stack)
                  .sType$Default()
                  .queueFamilyIndex(gpu.family)
                  .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT),
              null,
              out),
          "full-frame command pool");
      pool = out.get(0);
      var pointer = stack.mallocPointer(1);
      check(
          vkAllocateCommandBuffers(
              gpu.device,
              VkCommandBufferAllocateInfo.calloc(stack)
                  .sType$Default()
                  .commandPool(pool)
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              pointer),
          "full-frame command buffer");
      command = new VkCommandBuffer(pointer.get(0), gpu.device);
      check(
          vkCreateFence(
              gpu.device,
              VkFenceCreateInfo.calloc(stack).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
              null,
              out),
          "full-frame fence");
      fence = out.get(0);
    } catch (Throwable error) {
      try {
        close();
      } catch (Throwable cleanup) {
        error.addSuppressed(cleanup);
      }
      throw error;
    }
  }

  private static boolean depthSupported(FoundationDevice gpu, int format) {
    try (var stack = MemoryStack.stackPush()) {
      var properties = VkFormatProperties.calloc(stack);
      vkGetPhysicalDeviceFormatProperties(gpu.physical, format, properties);
      if ((properties.optimalTilingFeatures() & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT)
          == 0) return false;
      var image = VkImageFormatProperties.calloc(stack);
      int result =
          vkGetPhysicalDeviceImageFormatProperties(
              gpu.physical,
              format,
              VK_IMAGE_TYPE_2D,
              VK_IMAGE_TILING_OPTIMAL,
              VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                  | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                  | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
              0,
              image);
      return result == VK_SUCCESS && (image.sampleCounts() & VK_SAMPLE_COUNT_1_BIT) != 0;
    }
  }

  private void owner() {
    gpu.owner();
    if (Thread.currentThread() != host.owner
        || host.device == null
        || host.queue == null
        || host.device.address() != gpu.device.address()
        || host.queue.address() != gpu.queue.address()
        || host.family != gpu.family)
      throw new IllegalStateException("Full-frame canvas owner changed");
  }

  private void open() {
    owner();
    if (closed) throw new IllegalStateException("Full-frame canvas closed");
    if (failed) throw new IllegalStateException("Full-frame canvas faulted");
  }

  /**
   * Blank frames are submitted too, so a frame with no accepted packets can never retain the
   * previous image merely because no draw arrived.
   */
  void clear(long nextEpoch) {
    open();
    if (nextEpoch < 0 || nextEpoch < epoch)
      throw new IllegalArgumentException("Stale full-frame epoch");
    if (nextEpoch == epoch) {
      await();
      return;
    }
    try {
      begin();
      raster.actors.clearOwned(command, BLACK);
      submitCommand();
      epoch = nextEpoch;
      clears++;
    } catch (Throwable error) {
      failed = true;
      throw error;
    }
  }

  void submit(WorldFramePacket frame, long nextEpoch) {
    open();
    if (frame == null
        || frame.closed
        || frame.ops.isEmpty()
        || frame.contract.width() != width
        || frame.contract.height() != height)
      throw new IllegalArgumentException("Full-frame packet canvas contract");
    clear(nextEpoch);
    try {
      await();
      // Packet regions originally describe GL transport rectangles. The
      // owned canvas always uses destination origin zero and full bounds.
      // Native per-operation viewport/scissor coordinates stay untouched.
      frame.x = 0;
      frame.y = 0;
      frame.right = width;
      frame.top = height;
      frame.seal();
      if (!frame.chunks.isEmpty()) {
        if (raster.chunks == null) raster.chunks = new WorldChunkRaster(gpu, raster.actors);
        raster.chunks.prepare(frame.chunks);
      }
      if (!frame.actors.layers.isEmpty()) {
        var actors = frame.actors.pack();
        raster.actors.retainTextures(actors.textures.keySet());
        raster.actors.prepare(actors);
        if (frame.actors.layers.stream().anyMatch(layer -> layer.style)) {
          if (raster.pixels == null) raster.pixels = new ActorScenePixels(host);
          if (raster.pixelRegion == null)
            raster.pixelRegion = raster.pixels.new Region(raster.actors);
        }
      }
      raster.actors.destinationX = 0;
      raster.actors.destinationY = 0;
      begin();
      raster.record(command, frame);
      submitCommand();
      packets++;
      actorLayers += frame.actors.layers.size();
      chunkDraws += frame.chunks.size();
    } catch (Throwable error) {
      failed = true;
      throw error;
    }
  }

  private void begin() {
    await();
    check(vkResetCommandBuffer(command, 0), "full-frame reset command");
    try (var stack = MemoryStack.stackPush()) {
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(stack)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "full-frame begin command");
    }
  }

  private void submitCommand() {
    check(vkEndCommandBuffer(command), "full-frame end command");
    check(vkResetFences(gpu.device, fence), "full-frame reset fence");
    try (var stack = MemoryStack.stackPush()) {
      // A failed queue submission cannot be treated as a proof that the
      // driver never consumed its sources; cleanup needs successful idle.
      uncertain = true;
      check(
          vkQueueSubmit(
              gpu.queue,
              VkSubmitInfo.calloc(1, stack)
                  .sType$Default()
                  .pCommandBuffers(stack.pointers(command.address())),
              fence),
          "full-frame submit");
      submitted = true;
      uncertain = false;
      submissions++;
    }
    await();
  }

  void await() {
    owner();
    if (closed) return;
    if (uncertain) {
      check(vkDeviceWaitIdle(gpu.device), "full-frame uncertain submission idle");
      uncertain = false;
      submitted = false;
    }
    if (submitted) {
      check(vkWaitForFences(gpu.device, fence, true, WAIT_NS), "full-frame completion fence");
      submitted = false;
    }
  }

  /** Fatal waits keep packet sources pinned until genuine completion/idle. */
  boolean pinsSafe() {
    return !submitted && !uncertain;
  }

  public void close() {
    if (closed) return;
    owner();
    await();
    // No resource is destroyed when await cannot establish completion.
    raster.close();
    if (fence != 0) {
      vkDestroyFence(gpu.device, fence, null);
      fence = 0;
    }
    if (pool != 0) {
      vkDestroyCommandPool(gpu.device, pool, null);
      pool = 0;
      command = null;
    }
    closed = true;
  }
}
