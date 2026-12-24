// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Stage-3 destination boundary ONLY. Actor resources are already private Vulkan images. Uses the
 * established bounded model ROI transport, never the quarantined full-frame WorldTarget.
 */
final class ActorSceneBridge implements AutoCloseable {
  final ModelInterop host;
  final Thread owner;
  ActorSceneRaster raster;
  SharedModelTarget target;
  ModelPixels pixels;
  ModelPixels.Region pixelRegion;
  VkCommandBuffer cmd;
  long fence, toVk, toGl, handleVk, handleGl;
  int glToVk, glToGl;
  boolean pending;

  ActorSceneBridge(ModelInterop host) {
    this.host = host;
    owner = Thread.currentThread();
    try (MemoryStack s = MemoryStack.stackPush()) {
      var p = s.mallocPointer(1);
      var l = s.mallocLong(1);
      check(
          vkAllocateCommandBuffers(
              host.device,
              VkCommandBufferAllocateInfo.calloc(s)
                  .sType$Default()
                  .commandPool(host.pool)
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              p),
          "actor commands");
      cmd = new VkCommandBuffer(p.get(0), host.device);
      check(
          vkCreateFence(
              host.device,
              VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
              null,
              l),
          "actor fence");
      fence = l.get(0);
      toVk = host.semaphore();
      toGl = host.semaphore();
      glToVk = host.importSemaphore(toVk);
      handleVk = host.exportedHandles.remove(host.exportedHandles.size() - 1);
      glToGl = host.importSemaphore(toGl);
      handleGl = host.exportedHandles.remove(host.exportedHandles.size() - 1);
      raster = new ActorSceneRaster(host.device, host.physical, host.pipelineCacheHandle());
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  void await() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("Actor scene owner thread");
    if (pending) {
      check(vkWaitForFences(host.device, fence, true, 2_000_000_000L), "actor scene completion");
      pending = false;
    }
  }

  void begin() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      check(vkResetCommandBuffer(cmd, 0), "actor scene reset");
      check(
          vkBeginCommandBuffer(
              cmd,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "actor scene begin");
    }
  }

  void submit(boolean wait) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      check(vkEndCommandBuffer(cmd), "actor scene end");
      check(vkResetFences(host.device, fence), "actor fence reset");
      var info =
          VkSubmitInfo.calloc(s)
              .sType$Default()
              .pCommandBuffers(s.pointers(cmd.address()))
              .pSignalSemaphores(s.longs(toGl));
      if (wait)
        info.waitSemaphoreCount(1)
            .pWaitSemaphores(s.longs(toVk))
            .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT));
      check(vkQueueSubmit(host.queue, info, fence), "actor scene submit");
      pending = true;
    }
  }

  void consume() {
    await();
    try (MemoryStack s = MemoryStack.stackPush()) {
      EXTSemaphore.glWaitSemaphoreEXT(
          glToGl, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
      target.markConsumed();
    }
  }

  void ensure(SceneFrame frame, int depth) {
    await();
    if ((long) frame.width * frame.height > 4_194_304L
        || frame.vertices.remaining() > 16 * 1024 * 1024)
      throw new IllegalArgumentException("Actor ROI budget");
    if (target == null
        || !target.fits(frame.width, frame.height)
        || target.depthGlFormat != depth) {
      retireTarget();
      target = new SharedModelTarget(host, frame.width, frame.height, depth, 1, 1);
      begin();
      target.initialize(cmd, host.family);
      submit(false);
      consume();
      raster.useShared(target);
    } else {
      if (!target.consumptionFinished()) target.awaitConsumption(2_000_000_000L);
      target.reshape(frame.width, frame.height);
      raster.useShared(target);
    }
  }

  void retireTarget() {
    await();
    if (target == null) return;
    if (!target.consumptionFinished()) target.awaitConsumption(2_000_000_000L);
    if (pixelRegion != null) {
      pixelRegion.close();
      pixelRegion = null;
    }
    raster.releaseTargets();
    target.close();
    target = null;
  }

  void draw(
      SceneFrame frame,
      int destination,
      int depth,
      int x,
      int y,
      int vx,
      int vy,
      int vw,
      int vh,
      boolean styled) {
    ensure(frame, depth);
    raster.viewport(vx - x, vy - y, vw, vh);
    raster.prepare(frame);
    boolean style = styled && (long) frame.width * frame.height <= 128L * 128L;
    if (style && pixelRegion == null) {
      if (pixels == null) pixels = new ModelPixels(host);
      pixelRegion = pixels.new Region(target);
    }
    begin();
    target.acquire(cmd, host.family);
    if (style) pixelRegion.capture(cmd);
    raster.record(cmd, 0, frame);
    if (style) pixelRegion.apply(cmd, x, y);
    target.release(cmd, host.family);
    copyDestination(destination, x, y);
    try (MemoryStack s = MemoryStack.stackPush()) {
      EXTSemaphore.glSignalSemaphoreEXT(
          glToVk, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
      glFlush();
    }
    submit(true);
    consume();
    target.copyOut(destination, x, y);
  }

  void copyDestination(int destination, int x, int y) {
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
    int mask = target.transferMask(destination);
    try {
      glDisable(GL_SCISSOR_TEST);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, destination);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target.fbo);
      glBlitFramebuffer(
          x,
          y,
          x + target.width,
          y + target.height,
          0,
          0,
          target.width,
          target.height,
          mask,
          GL_NEAREST);
      if ((mask & GL_DEPTH_BUFFER_BIT) == 0) target.clearSharedDepth();
      SharedModelTarget.checkGl("actor destination import");
    } finally {
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
      if (scissor) glEnable(GL_SCISSOR_TEST);
    }
  }

  public void close() {
    await();
    retireTarget();
    if (raster != null) {
      raster.close();
      raster = null;
    }
    if (pixels != null) {
      pixels.close();
      pixels = null;
    }
    if (glToVk != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToVk);
    if (glToGl != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToGl);
    if (toVk != 0) vkDestroySemaphore(host.device, toVk, null);
    if (toGl != 0) vkDestroySemaphore(host.device, toGl, null);
    if (fence != 0) vkDestroyFence(host.device, fence, null);
    if (cmd != null) vkFreeCommandBuffers(host.device, host.pool, cmd);
    ModelInterop.closeHandle(handleVk);
    ModelInterop.closeHandle(handleGl);
    glToVk = glToGl = 0;
    fence = toVk = toGl = handleVk = handleGl = 0;
    cmd = null;
  }
}
