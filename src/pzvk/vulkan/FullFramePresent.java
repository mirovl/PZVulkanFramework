// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.lang.reflect.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import org.lwjglx.opengl.Display;
import zombie.core.Core;

/**
 * Presents the private Vulkan canvas, never a captured OpenGL framebuffer. The existing world
 * preflight still owns window/device creation and teardown. This alpha deliberately completes every
 * submission before returning.
 */
final class FullFramePresent {
  private static final long TIMEOUT = 2_000_000_000L;

  /** Recoverable HUD-only omission. No swapchain image has been acquired. */
  static final class HudUnsupported extends RuntimeException {
    HudUnsupported(UnsupportedOperationException cause) {
      super("Full-frame HUD unsupported: " + cause.getMessage(), cause);
    }
  }

  private static final Method PREFLIGHT =
      method(WorldPresenter.class, "advancePresenterPreflight", int.class, int.class);
  private static final Field WORLD_PRESENTER = field(WorldPresenter.class, "presenter");
  private static final Field WORLD_WINDOW = field(WorldPresenter.class, "window");
  private static final Field COMMAND = field(VulkanPresenter.class, "command");
  private static final Field FENCE = field(VulkanPresenter.class, "fence");
  private static final Field AVAILABLE = field(VulkanPresenter.class, "available");
  private static final Field FINISHED = field(VulkanPresenter.class, "finished");
  private static final Field IMAGES = field(VulkanPresenter.class, "images");
  private static final Field SWAPCHAIN = field(VulkanPresenter.class, "swapchain");
  private static final Field WIDTH = field(VulkanPresenter.class, "width");
  private static final Field FORMAT = field(VulkanPresenter.class, "format");
  private static final Field FRAMES = field(VulkanPresenter.class, "frames");
  private static final Field CANVAS_DEVICE = field(ActorSceneRaster.class, "device");

  private static VulkanPresenter lastPresenter;
  private static UiGpu hudGpu;
  private static Thread owner;
  private static boolean submitted, faulted;
  static volatile long hiddenOwnerPauses;
  private static long submittedFence;
  private static int hudWidth, hudHeight;
  private static long hudView;

  private FullFramePresent() {}

  static boolean present(ActorSceneRaster canvas, int logicalW, int logicalH, UiFrame hud) {
    thread();
    if (faulted)
      throw new IllegalStateException(
          "Full-frame presentation failed after swapchain acquisition; restart required");
    if (canvas == null
        || logicalW < 1
        || logicalH < 1
        || canvas.width() < logicalW
        || canvas.height() < logicalH
        || canvas.colorImage() == 0
        || canvas.colorView() == 0)
      throw new IllegalArgumentException(
          "Full-frame presentation requires a live complete private canvas");
    int displayW = Display.getFramebufferWidth(), displayH = Display.getFramebufferHeight();
    if (displayW < 1
        || displayH < 1
        || FullFrameMode.outputTooLarge(displayW, displayH)
        || !Display.isVisible()
        || !WorldPresenter.enabled()) {
      unavailable();
      return false;
    }
    // This helper establishes the existing owner/menu/shared-device/window
    // proof only. The original present() and its GL-frame capture never run.
    if (!preflight(displayW, displayH)) return false;
    VulkanPresenter presenter = (VulkanPresenter) get(WORLD_PRESENTER, null);
    WindowsSurface window = (WindowsSurface) get(WORLD_WINDOW, null);
    ModelInterop host = LiveActorMaterials.host;
    if (presenter == null
        || window == null
        || host == null
        || host.device == null
        || host.queue == null
        || !presenter.ownsCurrentThread()
        || !presenter.usesSharedContext(host)
        || presenter.device() == null
        || presenter.queue() == null
        || presenter.device().address() != host.device.address()
        || presenter.queue().address() != host.queue.address()
        || presenter.family() != host.family
        || ((VkDevice) get(CANVAS_DEVICE, canvas)).address() != host.device.address())
      throw new IllegalStateException(
          "Full-frame canvas and presenter do not share the current Vulkan owner");
    if (lastPresenter != presenter) {
      close();
      owner = Thread.currentThread();
      lastPresenter = presenter;
    }
    waitSubmitted();
    // Reuse the original fence/command and queue, not another interop device.
    long fence = number(FENCE, presenter);
    check(
        vkWaitForFences(presenter.device(), fence, true, TIMEOUT),
        "full-frame presenter previous fence");
    window.resize(displayW, displayH);
    if (!presenter.resize(displayW, displayH, Core.getInstance().getOptionVSync())) {
      unavailable();
      return false;
    }
    validateBlit(presenter);
    if (hud != null) {
      if (hud.width < 1 || hud.height < 1)
        throw new IllegalArgumentException("Full-frame HUD extent");
      if (hudGpu == null) hudGpu = new UiGpu(presenter.device(), presenter.physical());
      try {
        if (hudView != canvas.colorView() || hudWidth != logicalW || hudHeight != logicalH) {
          hudGpu.resizeExternal(canvas.colorView(), logicalW, logicalH, VK_FORMAT_R8G8B8A8_UNORM);
          hudView = canvas.colorView();
          hudWidth = logicalW;
          hudHeight = logicalH;
        }
        hudGpu.prepare(hud);
      } catch (UnsupportedOperationException unsupported) {
        // Only geometry/texture capability rejection is a HUD omission.
        // Allocation/device/VkResult failures retain their original type.
        throw new HudUnsupported(unsupported);
      }
    }
    VkCommandBuffer command = (VkCommandBuffer) get(COMMAND, presenter);
    long available = number(AVAILABLE, presenter), swapchain = number(SWAPCHAIN, presenter);
    long[] images = (long[]) get(IMAGES, presenter), finished = (long[]) get(FINISHED, presenter);
    if (command == null
        || fence == 0
        || available == 0
        || swapchain == 0
        || images.length == 0
        || finished.length != images.length)
      throw new IllegalStateException("Full-frame presenter swapchain resources are absent");
    boolean acquiredImage = false;
    try (var stack = MemoryStack.stackPush()) {
      var index = stack.ints(0);
      int acquired =
          vkAcquireNextImageKHR(presenter.device(), swapchain, TIMEOUT, available, 0, index);
      if (acquired == VK_ERROR_OUT_OF_DATE_KHR) {
        setInt(WIDTH, presenter, 0);
        unavailable();
        return false;
      }
      if (acquired != VK_SUBOPTIMAL_KHR) check(acquired, "full-frame acquire image");
      acquiredImage = true;
      int at = index.get(0);
      if (at < 0 || at >= images.length || images[at] == 0 || finished[at] == 0)
        throw new IllegalStateException("Full-frame acquired swapchain image is invalid");
      check(vkResetCommandBuffer(command, 0), "full-frame reset present command");
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(stack)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "full-frame begin present command");
      long source = canvas.colorImage();
      if (hud != null) {
        barrier(
            command,
            stack,
            source,
            VK_IMAGE_LAYOUT_GENERAL,
            VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
            VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
        // resizeExternal created a LOAD pass. The boolean is flipY.
        hudGpu.record(command, 0, hud, true);
        barrier(
            command,
            stack,
            source,
            VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
            VK_ACCESS_TRANSFER_READ_BIT,
            VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT);
      } else
        barrier(
            command,
            stack,
            source,
            VK_IMAGE_LAYOUT_GENERAL,
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
            VK_ACCESS_TRANSFER_READ_BIT,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT);
      barrier(
          command,
          stack,
          images[at],
          VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          0,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      var blit = VkImageBlit.calloc(1, stack);
      blit.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      blit.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      blit.srcOffsets(0).set(0, logicalH, 0);
      blit.srcOffsets(1).set(logicalW, 0, 1);
      blit.dstOffsets(0).set(0, 0, 0);
      blit.dstOffsets(1).set(displayW, displayH, 1);
      vkCmdBlitImage(
          command,
          source,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          images[at],
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          blit,
          VK_FILTER_NEAREST);
      barrier(
          command,
          stack,
          source,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          VK_IMAGE_LAYOUT_GENERAL,
          VK_ACCESS_TRANSFER_READ_BIT,
          VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
      barrier(
          command,
          stack,
          images[at],
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          0,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
      check(vkEndCommandBuffer(command), "full-frame end present command");
      check(vkResetFences(presenter.device(), fence), "full-frame reset present fence");
      var submit =
          VkSubmitInfo.calloc(stack)
              .sType$Default()
              .waitSemaphoreCount(1)
              // Acquire covers the image-layout transition too, not just
              // the later transfer write; presentation may still read it.
              .pWaitSemaphores(stack.longs(available))
              .pWaitDstStageMask(stack.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
              .pCommandBuffers(stack.pointers(command.address()))
              .pSignalSemaphores(stack.longs(finished[at]));
      check(vkQueueSubmit(presenter.queue(), submit, fence), "full-frame submit owned canvas");
      submitted = true;
      submittedFence = fence;
      int result =
          vkQueuePresentKHR(
              presenter.queue(),
              VkPresentInfoKHR.calloc(stack)
                  .sType$Default()
                  .pWaitSemaphores(stack.longs(finished[at]))
                  .swapchainCount(1)
                  .pSwapchains(stack.longs(swapchain))
                  .pImageIndices(index));
      if (result != VK_ERROR_OUT_OF_DATE_KHR && result != VK_SUBOPTIMAL_KHR)
        check(result, "full-frame present owned canvas");
      // The alpha never returns while the canvas/HUD may still be read.
      waitSubmitted();
      if (result == VK_ERROR_OUT_OF_DATE_KHR) {
        setInt(WIDTH, presenter, 0);
        unavailable();
        return false;
      }
      if (result == VK_SUBOPTIMAL_KHR || acquired == VK_SUBOPTIMAL_KHR) setInt(WIDTH, presenter, 0);
      setLong(FRAMES, presenter, number(FRAMES, presenter) + 1);
      try {
        window.show();
      } catch (UnsupportedOperationException hidden) {
        // Win32 can observe an owner minimize after the early Display
        // check. Presentation was accepted and its graphics fence has
        // completed here; there is no uncertain submission to abandon.
        // Only this explicit window-lifecycle condition is recoverable.
        // Allocation, blit, queue and other window errors stay fatal.
        if (!"Vulkan output owner is not visible".equals(hidden.getMessage())) throw hidden;
        hiddenOwnerPauses++;
        unavailable();
        return false;
      }
      PresentBridge.worldVulkanTarget();
      return true;
    } catch (Throwable failure) {
      // An acquired semaphore/image or reset fence cannot be blindly reused
      // after an uncertain submit. The controller must stop this alpha run.
      if (acquiredImage) faulted = true;
      throw failure;
    }
  }

  /** Call before changing/freeing canvas views; removes UI framebuffer references. */
  static void await() {
    thread();
    waitSubmitted();
    detachHud();
  }

  /** Hide the child without touching uncertain Vulkan resources after failure. */
  static void hideSuspended() {
    thread();
    unavailable();
  }

  static void close() {
    thread();
    waitSubmitted();
    if (hudGpu != null) {
      if (lastPresenter != null && lastPresenter.device() != null) hudGpu.close();
      hudGpu = null;
    }
    hudView = 0;
    hudWidth = hudHeight = 0;
    lastPresenter = null;
    owner = null;
  }

  private static void detachHud() {
    if (hudGpu != null && hudView != 0) {
      if (lastPresenter == null || lastPresenter.device() == null)
        throw new IllegalStateException(
            "Full-frame presenter was destroyed before HUD targets were detached");
      hudGpu.releaseTargets();
      hudView = 0;
      hudWidth = hudHeight = 0;
    }
  }

  private static void waitSubmitted() {
    if (!submitted) return;
    if (lastPresenter == null || lastPresenter.device() == null || submittedFence == 0)
      throw new IllegalStateException("Full-frame present fence lost its live device owner");
    check(
        vkWaitForFences(lastPresenter.device(), submittedFence, true, TIMEOUT),
        "full-frame completed present fence");
    submitted = false;
    submittedFence = 0;
  }

  private static void validateBlit(VulkanPresenter presenter) {
    try (var stack = MemoryStack.stackPush()) {
      var source = VkFormatProperties.calloc(stack);
      var destination = VkFormatProperties.calloc(stack);
      vkGetPhysicalDeviceFormatProperties(presenter.physical(), VK_FORMAT_R8G8B8A8_UNORM, source);
      vkGetPhysicalDeviceFormatProperties(
          presenter.physical(), (int) number(FORMAT, presenter), destination);
      if ((source.optimalTilingFeatures() & VK_FORMAT_FEATURE_BLIT_SRC_BIT) == 0
          || (destination.optimalTilingFeatures() & VK_FORMAT_FEATURE_BLIT_DST_BIT) == 0)
        throw new UnsupportedOperationException(
            "Full-frame image-to-swapchain blit format unavailable");
    }
  }

  private static boolean preflight(int width, int height) {
    try {
      return (Boolean) PREFLIGHT.invoke(null, width, height);
    } catch (InvocationTargetException error) {
      Throwable cause = error.getCause();
      if (cause instanceof RuntimeException e) throw e;
      if (cause instanceof Error e) throw e;
      throw new IllegalStateException("Full-frame existing presenter preflight failed", cause);
    } catch (ReflectiveOperationException error) {
      throw new IllegalStateException("Full-frame presenter preflight API changed", error);
    }
  }

  private static void unavailable() {
    PresentBridge.worldGl();
    WindowsSurface window = (WindowsSurface) get(WORLD_WINDOW, null);
    if (window != null) window.forceHide();
  }

  private static void barrier(
      VkCommandBuffer command,
      MemoryStack stack,
      long image,
      int oldLayout,
      int newLayout,
      int srcAccess,
      int dstAccess,
      int srcStage,
      int dstStage) {
    var barriers =
        VkImageMemoryBarrier.calloc(1, stack)
            .sType$Default()
            .image(image)
            .oldLayout(oldLayout)
            .newLayout(newLayout)
            .srcAccessMask(srcAccess)
            .dstAccessMask(dstAccess)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
    barriers.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
    vkCmdPipelineBarrier(command, srcStage, dstStage, 0, null, null, barriers);
  }

  private static void thread() {
    if (owner == null) owner = Thread.currentThread();
    if (owner != Thread.currentThread())
      throw new IllegalStateException("Full-frame present owner changed");
  }

  private static Field field(Class<?> type, String name) {
    try {
      var field = type.getDeclaredField(name);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static Method method(Class<?> type, String name, Class<?>... args) {
    try {
      var method = type.getDeclaredMethod(name, args);
      method.setAccessible(true);
      return method;
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private static Object get(Field field, Object object) {
    try {
      return field.get(object);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  private static long number(Field field, Object object) {
    return ((Number) get(field, object)).longValue();
  }

  private static void setInt(Field field, Object object, int value) {
    try {
      field.setInt(object, value);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void setLong(Field field, Object object, long value) {
    try {
      field.setLong(object, value);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }
}
