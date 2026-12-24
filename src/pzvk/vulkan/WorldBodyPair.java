// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.util.concurrent.atomic.AtomicLong;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Genuine private RGBA8+D16 raster surface. Render owner only; no OpenGL source pixels. */
final class WorldBodyPair implements AutoCloseable {
  record Rect(int x, int y, int w, int h) {
    Rect {
      if (x < 0 || y < 0 || w < 1 || h < 1)
        throw new IllegalArgumentException("Body clear rectangle");
    }
  }

  private static final AtomicLong next = new AtomicLong();
  final ModelInterop host;
  final FoundationDevice device;
  final ActorSceneRaster raster;
  final int w, h;
  final long generation = next.incrementAndGet();
  long version;
  int refs;
  boolean initialized, closed;
  private VkCommandBuffer command;
  private long fence;

  WorldBodyPair(ModelInterop host, FoundationDevice device, int w, int h) {
    this.host = host;
    this.device = device;
    this.w = w;
    this.h = h;
    device.owner();
    if (w < 1
        || h < 1
        || w > 1024
        || h > 1024
        || (long) w * h > 1048576
        || host.device.address() != device.device.address()
        || host.queue.address() != device.queue.address())
      throw new IllegalArgumentException("Body target contract");
    raster = new ActorSceneRaster(device.device, device.physical, host.pipelineCacheHandle());
    try (var s = MemoryStack.stackPush()) {
      raster.usePrivateSampled(w, h, VK_FORMAT_D16_UNORM);
      var out = s.mallocLong(1);
      check(
          vkCreateFence(
              device.device,
              VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
              null,
              out),
          "body fence");
      fence = out.get(0);
      var ptr = s.mallocPointer(1);
      check(
          vkAllocateCommandBuffers(
              device.device,
              VkCommandBufferAllocateInfo.calloc(s)
                  .sType$Default()
                  .commandPool(host.pool)
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              ptr),
          "body command");
      command = new VkCommandBuffer(ptr.get(0), device.device);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  void valid(long generation, long version) {
    if (closed
        || !initialized
        || this.generation != generation
        || this.version != version
        || raster.colorView() == 0
        || raster.depthView() == 0)
      throw new IllegalArgumentException("Retired/revised body image");
  }

  long view(boolean depth) {
    if (closed) throw new IllegalArgumentException("Closed body pair");
    return depth ? raster.depthView() : raster.colorView();
  }

  ActorSceneImage image(boolean depth, boolean linear, boolean repeat) {
    if (depth && linear)
      throw new IllegalArgumentException("Body depth linear filtering unsupported");
    return new ActorSceneImage(
        this, depth, new NativeModelTexture(1, w, h, 1, linear, linear, false, repeat));
  }

  void await() {
    device.owner();
    if (fence != 0)
      check(vkWaitForFences(device.device, fence, true, 2_000_000_000L), "body previous fence");
  }

  private VkCommandBuffer begin() {
    device.owner();
    if (closed || refs != 0) throw new IllegalArgumentException("Body target pinned/closed");
    await();
    check(vkResetCommandBuffer(command, 0), "body reset");
    try (var s = MemoryStack.stackPush()) {
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "body begin");
    }
    return command;
  }

  private void finish() {
    try (var s = MemoryStack.stackPush()) {
      check(vkEndCommandBuffer(command), "body end");
      check(vkResetFences(device.device, fence), "body reset fence");
      check(
          vkQueueSubmit(
              device.queue,
              VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(command.address())),
              fence),
          "body submit");
    }
    await();
    initialized = true;
    version++;
  }

  void clear() {
    var cmd = begin();
    raster.clearOwned(cmd, new float[4]);
    finish();
  }

  void prepare(SceneFrame frame) {
    device.owner();
    if (closed || refs != 0) throw new IllegalArgumentException("Body prepare pinned/closed");
    await();
    if (frame.width != w || frame.height != h)
      throw new IllegalArgumentException("Body frame canvas");
    frame.validate();
    for (var image : frame.textures.values()) {
      if (!(image instanceof ActorSceneImage a))
        throw new IllegalArgumentException("Body requires owned sources");
      a.valid();
      if (a.body == this) throw new IllegalArgumentException("Body feedback");
    }
    raster.retainTextures(frame.textures.keySet());
    raster.prepare(frame);
  }

  void render(SceneFrame frame, int vx, int vy, int vw, int vh, boolean clear, Rect rect) {
    if (vw < 1
        || vh < 1
        || (!initialized && !clear)
        || rect != null && ((long) rect.x + rect.w > w || (long) rect.y + rect.h > h))
      throw new IllegalArgumentException("Body render region");
    prepare(frame);
    raster.viewport(vx, vy, vw, vh);
    raster.renderX = raster.renderY = 0;
    raster.renderW = w;
    raster.renderH = h;
    var cmd = begin();
    if (clear) raster.clearOwned(cmd, new float[4]);
    else if (rect != null) raster.clearOwnedRegion(cmd, rect.x, rect.y, rect.w, rect.h);
    raster.record(cmd, 0, frame);
    finish();
  }

  void sampleBarrier(VkCommandBuffer cmd) {
    valid(generation, version);
    if (cmd.getDevice().address() != device.device.address())
      throw new IllegalArgumentException("Foreign body command device");
    try (var s = MemoryStack.stackPush()) {
      var b = VkImageMemoryBarrier.calloc(2, s);
      for (int i = 0; i < 2; i++) {
        b.get(i)
            .sType$Default()
            .image(i == 0 ? raster.colorImage() : raster.depthImage())
            .oldLayout(VK_IMAGE_LAYOUT_GENERAL)
            .newLayout(VK_IMAGE_LAYOUT_GENERAL)
            .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
            .dstAccessMask(VK_ACCESS_SHADER_READ_BIT)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        b.get(i)
            .subresourceRange()
            .aspectMask(i == 0 ? VK_IMAGE_ASPECT_COLOR_BIT : VK_IMAGE_ASPECT_DEPTH_BIT)
            .levelCount(1)
            .layerCount(1);
      }
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
          0,
          null,
          null,
          b);
    }
  }

  public void close() {
    device.owner();
    if (closed) return;
    if (refs != 0) throw new IllegalStateException("Body pair still pinned");
    await();
    if (command != null) {
      vkFreeCommandBuffers(device.device, host.pool, command);
      command = null;
    }
    if (fence != 0) {
      vkDestroyFence(device.device, fence, null);
      fence = 0;
    }
    raster.close();
    closed = true;
  }
}
