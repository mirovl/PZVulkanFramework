// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.KHRSurface.*;
import static org.lwjgl.vulkan.KHRSwapchain.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;

import java.nio.*;
import java.util.*;
import org.lwjgl.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Vulkan UI/present renderer. World-target modes match the active GL device. All calls use one
 * owner thread.
 */
public final class VulkanPresenter implements AutoCloseable {
  public interface SurfaceFactory {
    String[] extensions();

    long create(VkInstance instance);
  }

  private VkInstance instance;
  private VkPhysicalDevice physical;
  private VkDevice device;
  private VkQueue queue;
  private long surface, swapchain, pool, fence, available, staging, memory;
  private VkCommandBuffer command;
  private long[] images = new long[0], finished = new long[0];
  private ByteBuffer mapped;
  private int family, width, height, format;
  private boolean sync = true;
  private boolean worldTargetCapable;
  private int presentMode = VK_PRESENT_MODE_FIFO_KHR;
  private String deviceName = "uninitialized";
  private long frames;
  private UiGpu ui;
  private UiGpu worldUi;
  private long worldUiGeneration = -1;
  private ModelInterop sharedContext;
  private SharedPresentFrame[] sharedFrames;
  private int sharedCursor;
  private long lastSharedFence,
      gpuFrames,
      hostFrames,
      hostBytes,
      reuseNanos,
      copyNanos,
      acquireNanos,
      submitNanos;
  private String transferReason = "not started";
  private boolean frameTransferUnsupported;
  private final boolean frameMetrics = Boolean.getBoolean("pz.vulkan.frameMetrics");
  private final boolean gpuFrameTransfer =
      Boolean.parseBoolean(System.getProperty("pz.vulkan.gpuFrameTransfer", "true"));
  private final boolean testReadback = Boolean.getBoolean("pz.vulkan.testReadback");
  private final Thread owner = Thread.currentThread();

  public VulkanPresenter(SurfaceFactory factory) {
    this(
        factory,
        null,
        WorldSafetyPolicy.worldPresent()
            && WorldSafetyPolicy.worldTarget()
            && Platform.get() == Platform.WINDOWS);
  }

  /**
   * World presentation borrows the process-wide GL-matched interop device. Creating another logical
   * device while AMD has imported GL semaphores is deliberately not supported.
   */
  VulkanPresenter(SurfaceFactory factory, ModelInterop shared, boolean targetRequested) {
    VulkanRuntime.configure();
    if (shared != null) {
      shared.retainForPresenter();
      sharedContext = shared;
      try (MemoryStack s = MemoryStack.stackPush()) {
        instance = shared.instance;
        physical = shared.physical;
        device = shared.device;
        queue = shared.queue;
        family = shared.family;
        deviceName = shared.name;
        surface = factory.create(instance);
        IntBuffer supported = s.ints(0);
        check(
            vkGetPhysicalDeviceSurfaceSupportKHR(physical, family, surface, supported),
            "shared device surface support");
        if (supported.get(0) == 0)
          throw new UnsupportedOperationException(
              "shared Vulkan queue cannot present to the game child window");
        worldTargetCapable = targetRequested && shared.targetInteropProven();
        createCommandResources(s);
        return;
      } catch (Throwable failure) {
        close();
        throw failure;
      }
    }
    try (MemoryStack s = MemoryStack.stackPush()) {
      VkApplicationInfo app =
          VkApplicationInfo.calloc(s)
              .sType$Default()
              .pApplicationName(s.UTF8("PZ Vulkan Framework"))
              .applicationVersion(VK_MAKE_VERSION(0, 15, 0))
              .pEngineName(s.UTF8("PZVulkanFramework"))
              .apiVersion(targetRequested ? VK_API_VERSION_1_1 : VK_API_VERSION_1_0);
      String[] requested = factory.extensions();
      PointerBuffer extensions = s.mallocPointer(requested.length);
      for (String e : requested) extensions.put(s.UTF8(e));
      extensions.flip();
      PointerBuffer out = s.mallocPointer(1);
      VkInstanceCreateInfo instanceInfo =
          VkInstanceCreateInfo.calloc(s)
              .sType$Default()
              .pApplicationInfo(app)
              .ppEnabledExtensionNames(extensions);
      VulkanRuntime.instanceInfo(instanceInfo, s, requested);
      check(vkCreateInstance(instanceInfo, null, out), "create instance");
      instance = new VkInstance(out.get(0), instanceInfo);
      surface = factory.create(instance);
      chooseDevice(s, targetRequested);
      VkDeviceQueueCreateInfo.Buffer queues =
          VkDeviceQueueCreateInfo.calloc(1, s)
              .sType$Default()
              .queueFamilyIndex(family)
              .pQueuePriorities(s.floats(1));
      VkDeviceCreateInfo ci =
          VkDeviceCreateInfo.calloc(s).sType$Default().pQueueCreateInfos(queues);
      if (worldTargetCapable)
        VulkanRuntime.deviceInfo(
            ci,
            physical,
            s,
            VK_KHR_SWAPCHAIN_EXTENSION_NAME,
            "VK_KHR_external_memory_win32",
            "VK_KHR_external_semaphore_win32");
      else VulkanRuntime.deviceInfo(ci, physical, s, VK_KHR_SWAPCHAIN_EXTENSION_NAME);
      check(vkCreateDevice(physical, ci, null, out), "create device");
      device = new VkDevice(out.get(0), physical, ci);
      vkGetDeviceQueue(device, family, 0, out);
      queue = new VkQueue(out.get(0), device);
      createCommandResources(s);
    } catch (Throwable failure) {
      close();
      throw failure;
    }
  }

  private void createCommandResources(MemoryStack s) {
    PointerBuffer out = s.mallocPointer(1);
    LongBuffer handle = s.mallocLong(1);
    check(
        vkCreateCommandPool(
            device,
            VkCommandPoolCreateInfo.calloc(s)
                .sType$Default()
                .queueFamilyIndex(family)
                .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT),
            null,
            handle),
        "create pool");
    pool = handle.get(0);
    check(
        vkAllocateCommandBuffers(
            device,
            VkCommandBufferAllocateInfo.calloc(s)
                .sType$Default()
                .commandPool(pool)
                .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                .commandBufferCount(1),
            out),
        "allocate command buffer");
    command = new VkCommandBuffer(out.get(0), device);
    check(
        vkCreateFence(
            device,
            VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
            null,
            handle),
        "create fence");
    fence = handle.get(0);
    available = semaphore(s);
  }

  private void chooseDevice(MemoryStack s, boolean targetRequested) {
    IntBuffer count = s.ints(0);
    check(vkEnumeratePhysicalDevices(instance, count, null), "count devices");
    PointerBuffer list = s.mallocPointer(count.get(0));
    check(vkEnumeratePhysicalDevices(instance, count, list), "enumerate devices");
    ByteBuffer glUuid = null;
    if (targetRequested)
      try {
        var caps = GL.getCapabilities();
        if (caps.GL_EXT_memory_object_win32 && caps.GL_EXT_semaphore_win32) {
          glUuid = s.malloc(16);
          EXTSemaphore.glGetUnsignedBytei_vEXT(EXTSemaphore.GL_DEVICE_UUID_EXT, 0, glUuid);
        }
      } catch (Throwable ignored) {
      }
    int best = -1;
    for (int n = 0; n < list.remaining(); n++) {
      VkPhysicalDevice candidate = new VkPhysicalDevice(list.get(n), instance);
      try (MemoryStack d = MemoryStack.stackPush()) {
        VkPhysicalDeviceProperties props;
        boolean uuidMatch = true;
        if (targetRequested) {
          VkPhysicalDeviceIDProperties id = VkPhysicalDeviceIDProperties.calloc(d).sType$Default();
          VkPhysicalDeviceProperties2 props2 =
              VkPhysicalDeviceProperties2.calloc(d).sType$Default().pNext(id);
          vkGetPhysicalDeviceProperties2(candidate, props2);
          props = props2.properties();
          uuidMatch = glUuid == null || id.deviceUUID().equals(glUuid);
        } else {
          props = VkPhysicalDeviceProperties.calloc(d);
          vkGetPhysicalDeviceProperties(candidate, props);
        }
        Set<String> extensions = VulkanRuntime.deviceExtensions(candidate, d);
        if (!extensions.contains(VK_KHR_SWAPCHAIN_EXTENSION_NAME)) continue;
        boolean external =
            extensions.contains("VK_KHR_external_memory_win32")
                && extensions.contains("VK_KHR_external_semaphore_win32");
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, count, null);
        VkQueueFamilyProperties.Buffer qs = VkQueueFamilyProperties.calloc(count.get(0), d);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, count, qs);
        IntBuffer present = d.ints(0);
        for (int q = 0; q < qs.capacity(); q++) {
          check(
              vkGetPhysicalDeviceSurfaceSupportKHR(candidate, q, surface, present),
              "surface support");
          if ((qs.get(q).queueFlags() & VK_QUEUE_GRAPHICS_BIT) == 0 || present.get(0) == 0)
            continue;
          int score =
              props.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU
                  ? 100
                  : props.deviceType() == VK_PHYSICAL_DEVICE_TYPE_INTEGRATED_GPU ? 50 : 10;
          if (targetRequested && external && uuidMatch) score += 1000;
          if (score > best) {
            best = score;
            physical = candidate;
            family = q;
            deviceName = props.deviceNameString();
            worldTargetCapable = targetRequested && external && uuidMatch;
          }
        }
      }
    }
    if (physical == null)
      throw new IllegalStateException("No Vulkan graphics device can present to this window");
  }

  private long semaphore(MemoryStack s) {
    LongBuffer h = s.mallocLong(1);
    check(
        vkCreateSemaphore(device, VkSemaphoreCreateInfo.calloc(s).sType$Default(), null, h),
        "create semaphore");
    return h.get(0);
  }

  public boolean resize(int w, int h) {
    return resize(w, h, true);
  }

  public boolean resize(int w, int h, boolean vsync) {
    owner();
    if (w < 1 || h < 1) return false;
    if (swapchain != 0 && width == w && height == h && sync == vsync) return true;
    check(vkDeviceWaitIdle(device), "idle before resize");
    releaseImages();
    try (MemoryStack s = MemoryStack.stackPush()) {
      VkSurfaceCapabilitiesKHR caps = VkSurfaceCapabilitiesKHR.calloc(s);
      check(
          vkGetPhysicalDeviceSurfaceCapabilitiesKHR(physical, surface, caps),
          "surface capabilities");
      if ((caps.supportedUsageFlags() & VK_IMAGE_USAGE_TRANSFER_DST_BIT) == 0)
        throw new IllegalStateException("Surface does not support transfer presentation");
      int actualW = caps.currentExtent().width(), actualH = caps.currentExtent().height();
      if (actualW != -1 && (actualW != w || actualH != h)) return false;
      if (w < caps.minImageExtent().width()
          || w > caps.maxImageExtent().width()
          || h < caps.minImageExtent().height()
          || h > caps.maxImageExtent().height()) return false;
      IntBuffer count = s.ints(0);
      check(
          vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface, count, null), "surface formats");
      VkSurfaceFormatKHR.Buffer formats = VkSurfaceFormatKHR.calloc(count.get(0), s);
      check(
          vkGetPhysicalDeviceSurfaceFormatsKHR(physical, surface, count, formats),
          "surface formats");
      format = 0;
      int colorSpace = VK_COLOR_SPACE_SRGB_NONLINEAR_KHR;
      for (var f : formats)
        if (f.colorSpace() == colorSpace
            && (f.format() == VK_FORMAT_B8G8R8A8_UNORM
                || f.format() == VK_FORMAT_R8G8B8A8_UNORM
                || f.format() == VK_FORMAT_UNDEFINED)) {
          format = f.format() == VK_FORMAT_UNDEFINED ? VK_FORMAT_B8G8R8A8_UNORM : f.format();
          break;
        }
      if (format == 0)
        throw new IllegalStateException("No supported UNORM surface format (avoids double gamma)");
      if (worldTargetCapable) {
        var src = VkFormatProperties.calloc(s);
        var dst = VkFormatProperties.calloc(s);
        vkGetPhysicalDeviceFormatProperties(physical, VK_FORMAT_R8G8B8A8_UNORM, src);
        vkGetPhysicalDeviceFormatProperties(physical, format, dst);
        if ((src.optimalTilingFeatures() & VK_FORMAT_FEATURE_BLIT_SRC_BIT) == 0
            || (dst.optimalTilingFeatures() & VK_FORMAT_FEATURE_BLIT_DST_BIT) == 0)
          worldTargetCapable = false;
      }
      check(
          vkGetPhysicalDeviceSurfacePresentModesKHR(physical, surface, count, null),
          "present mode count");
      IntBuffer modes = s.mallocInt(count.get(0));
      check(
          vkGetPhysicalDeviceSurfacePresentModesKHR(physical, surface, count, modes),
          "present modes");
      presentMode = choosePresentMode(vsync, modes);
      int imageCount =
          Math.max(caps.minImageCount() + 1, presentMode == VK_PRESENT_MODE_MAILBOX_KHR ? 3 : 2);
      if (caps.maxImageCount() > 0) imageCount = Math.min(imageCount, caps.maxImageCount());
      int alpha =
          (caps.supportedCompositeAlpha() & VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR) != 0
              ? VK_COMPOSITE_ALPHA_OPAQUE_BIT_KHR
              : Integer.lowestOneBit(caps.supportedCompositeAlpha());
      VkSwapchainCreateInfoKHR ci =
          VkSwapchainCreateInfoKHR.calloc(s)
              .sType$Default()
              .surface(surface)
              .minImageCount(imageCount)
              .imageFormat(format)
              .imageColorSpace(colorSpace)
              .imageExtent(e -> e.set(w, h))
              .imageArrayLayers(1)
              .imageUsage(
                  VK_IMAGE_USAGE_TRANSFER_DST_BIT
                      | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                      | (testReadback ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : 0))
              .imageSharingMode(VK_SHARING_MODE_EXCLUSIVE)
              .preTransform(caps.currentTransform())
              .compositeAlpha(alpha)
              .presentMode(presentMode)
              .clipped(true);
      LongBuffer handle = s.mallocLong(1);
      check(vkCreateSwapchainKHR(device, ci, null, handle), "create swapchain");
      swapchain = handle.get(0);
      check(vkGetSwapchainImagesKHR(device, swapchain, count, null), "count swapchain images");
      LongBuffer nativeImages = s.mallocLong(count.get(0));
      check(vkGetSwapchainImagesKHR(device, swapchain, count, nativeImages), "swapchain images");
      images = new long[count.get(0)];
      nativeImages.get(images);
      finished = new long[images.length];
      for (int i = 0; i < finished.length; i++) finished[i] = semaphore(s);
      if (ui != null) ui.resize(images, w, h, format);
      width = w;
      height = h;
      sync = vsync;
      return true;
    }
  }

  private void ensureStaging() {
    if (mapped != null) return;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var handle = s.mallocLong(1);
      long bytes = Math.multiplyExact(Math.multiplyExact((long) width, height), 4);
      if (bytes > 256L * 1024 * 1024)
        throw new IllegalArgumentException("Frame exceeds 256 MiB budget");
      check(
          vkCreateBuffer(
              device,
              VkBufferCreateInfo.calloc(s)
                  .sType$Default()
                  .size(bytes)
                  .usage(
                      VK_BUFFER_USAGE_TRANSFER_SRC_BIT
                          | (testReadback ? VK_BUFFER_USAGE_TRANSFER_DST_BIT : 0))
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              handle),
          "create staging buffer");
      staging = handle.get(0);
      VkMemoryRequirements req = VkMemoryRequirements.calloc(s);
      vkGetBufferMemoryRequirements(device, staging, req);
      VkPhysicalDeviceMemoryProperties mp = VkPhysicalDeviceMemoryProperties.calloc(s);
      vkGetPhysicalDeviceMemoryProperties(physical, mp);
      int type = -1;
      for (int i = 0; i < mp.memoryTypeCount(); i++)
        if ((req.memoryTypeBits() & (1 << i)) != 0
            && (mp.memoryTypes(i).propertyFlags()
                    & (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT))
                == (VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT)) {
          type = i;
          break;
        }
      if (type < 0) throw new IllegalStateException("No coherent upload memory");
      check(
          vkAllocateMemory(
              device,
              VkMemoryAllocateInfo.calloc(s)
                  .sType$Default()
                  .allocationSize(req.size())
                  .memoryTypeIndex(type),
              null,
              handle),
          "allocate staging memory");
      memory = handle.get(0);
      check(vkBindBufferMemory(device, staging, memory, 0), "bind staging memory");
      PointerBuffer address = s.mallocPointer(1);
      check(vkMapMemory(device, memory, 0, bytes, 0, address), "map upload");
      mapped = MemoryUtil.memByteBuffer(address.get(0), (int) bytes);
    }
  }

  static int choosePresentMode(boolean vsync, IntBuffer modes) {
    if (!vsync) {
      for (int preferred : new int[] {VK_PRESENT_MODE_MAILBOX_KHR, VK_PRESENT_MODE_IMMEDIATE_KHR})
        for (int i = modes.position(); i < modes.limit(); i++)
          if (modes.get(i) == preferred) return preferred;
    }
    return VK_PRESENT_MODE_FIFO_KHR;
  }

  public String presentationMode() {
    return switch (presentMode) {
      case VK_PRESENT_MODE_MAILBOX_KHR -> "MAILBOX";
      case VK_PRESENT_MODE_IMMEDIATE_KHR -> "IMMEDIATE";
      default -> sync ? "FIFO (VSync)" : "FIFO (driver fallback)";
    };
  }

  /**
   * 1 = presented, 0 = unsupported/disabled (host fallback), -1 = swapchain needs retry. This
   * color-only bridge does not enable experimental WorldTarget routing.
   */
  int presentBackBuffer(int w, int h) {
    owner();
    if (!gpuFrameTransfer) {
      transferReason = "GPU transfer explicitly disabled";
      return 0;
    }
    if (sharedContext == null || !sharedContext.targetInteropProven()) {
      transferReason = "shared-device interop unavailable";
      return 0;
    }
    if (swapchain == 0 || width != w || height != h) return -1;
    if (frameTransferUnsupported) return 0;
    if (sharedFrames == null) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        var src = VkFormatProperties.calloc(s);
        var dst = VkFormatProperties.calloc(s);
        vkGetPhysicalDeviceFormatProperties(physical, VK_FORMAT_R8G8B8A8_UNORM, src);
        vkGetPhysicalDeviceFormatProperties(physical, format, dst);
        if ((src.optimalTilingFeatures() & VK_FORMAT_FEATURE_BLIT_SRC_BIT) == 0
            || (dst.optimalTilingFeatures() & VK_FORMAT_FEATURE_BLIT_DST_BIT) == 0) {
          transferReason = "format conversion unavailable";
          frameTransferUnsupported = true;
          return 0;
        }
        try {
          SharedPresentFrame.supported(this, w, h);
        } catch (UnsupportedOperationException e) {
          transferReason = e.getMessage();
          frameTransferUnsupported = true;
          return 0;
        }
      }
      // A failed native allocation/import is not silently retried on a possibly lost device.
      sharedFrames = new SharedPresentFrame[2];
      for (int n = 0; n < sharedFrames.length; n++)
        sharedFrames[n] = new SharedPresentFrame(this, w, h);
      sharedCursor = 0;
    }
    SharedPresentFrame slot = sharedFrames[sharedCursor];
    long start = frameMetrics ? System.nanoTime() : 0;
    slot.waitReusable();
    if (testReadback) {
      for (var f : sharedFrames) f.waitReusable();
      ensureStaging();
    }
    if (frameMetrics) {
      long now = System.nanoTime();
      reuseNanos += now - start;
      start = now;
    }
    try (MemoryStack s = MemoryStack.stackPush()) {
      var index = s.ints(0);
      int acquired =
          vkAcquireNextImageKHR(device, swapchain, 2_000_000_000L, slot.available, 0, index);
      if (acquired == VK_ERROR_OUT_OF_DATE_KHR) {
        width = 0;
        return -1;
      }
      if (acquired != VK_SUBOPTIMAL_KHR) check(acquired, "acquire shared frame image");
      if (frameMetrics) {
        long now = System.nanoTime();
        acquireNanos += now - start;
        start = now;
      }
      slot.copyBackBuffer();
      slot.releaseGl();
      if (frameMetrics) {
        long now = System.nanoTime();
        copyNanos += now - start;
        start = now;
      }
      int i = index.get(0);
      slot.recordCopy(images[i]);
      if (testReadback) {
        SharedPresentFrame.transition(
            slot.command,
            images[i],
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_QUEUE_FAMILY_IGNORED,
            VK_QUEUE_FAMILY_IGNORED,
            VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_ACCESS_TRANSFER_READ_BIT);
        var copy = VkBufferImageCopy.calloc(1, s);
        copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        copy.imageExtent().set(width, height, 1);
        vkCmdCopyImageToBuffer(
            slot.command, images[i], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, staging, copy);
        var hostBarrier =
            VkBufferMemoryBarrier.calloc(1, s)
                .sType$Default()
                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .buffer(staging)
                .offset(0)
                .size(VK_WHOLE_SIZE);
        vkCmdPipelineBarrier(
            slot.command,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_HOST_BIT,
            0,
            null,
            hostBarrier,
            null);
        SharedPresentFrame.transition(
            slot.command,
            images[i],
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_QUEUE_FAMILY_IGNORED,
            VK_QUEUE_FAMILY_IGNORED,
            VK_ACCESS_TRANSFER_READ_BIT,
            0);
      }
      slot.finishCopy(images[i]);
      check(vkResetFences(device, slot.fence), "shared frame submit fence");
      var submit =
          VkSubmitInfo.calloc(s)
              .sType$Default()
              .waitSemaphoreCount(2)
              .pWaitSemaphores(s.longs(slot.available, slot.toVk))
              .pWaitDstStageMask(
                  s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
              .pCommandBuffers(s.pointers(slot.command.address()))
              .pSignalSemaphores(s.longs(finished[i], slot.toGl));
      check(vkQueueSubmit(queue, submit, slot.fence), "shared frame submit");
      slot.submitted = true;
      lastSharedFence = slot.fence;
      int result =
          vkQueuePresentKHR(
              queue,
              VkPresentInfoKHR.calloc(s)
                  .sType$Default()
                  .pWaitSemaphores(s.longs(finished[i]))
                  .swapchainCount(1)
                  .pSwapchains(s.longs(swapchain))
                  .pImageIndices(index));
      if (result == VK_ERROR_OUT_OF_DATE_KHR
          || result == VK_SUBOPTIMAL_KHR
          || acquired == VK_SUBOPTIMAL_KHR) width = 0;
      else check(result, "present shared frame");
      frames++;
      gpuFrames++;
      sharedCursor = (sharedCursor + 1) % sharedFrames.length;
      transferReason = "GPU-only color bridge";
      if (frameMetrics) submitNanos += System.nanoTime() - start;
      return 1;
    }
  }

  public String frameTransferStatus() {
    String result =
        transferReason
            + "; GPU frames="
            + gpuFrames
            + " host frames="
            + hostFrames
            + " host bytes="
            + hostBytes;
    if (frameMetrics && gpuFrames > 0)
      result +=
          String.format(
              Locale.ROOT,
              "; CPU ms/frame reuse=%.3f acquire=%.3f copy=%.3f submit/present=%.3f",
              reuseNanos / 1e6 / gpuFrames,
              acquireNanos / 1e6 / gpuFrames,
              copyNanos / 1e6 / gpuFrames,
              submitNanos / 1e6 / gpuFrames);
    return result;
  }

  void releaseFrameTransfer() {
    frameTransferUnsupported = false;
    if (sharedFrames == null) return;
    for (var slot : sharedFrames) if (slot != null) slot.close();
    sharedFrames = null;
    sharedCursor = 0;
    lastSharedFence = 0;
  }

  /** BGRA/RGBA matching bgra(), tightly packed. Input rows follow OpenGL bottom-up order. */
  public boolean present(ByteBuffer pixels, boolean bottomUp) {
    owner();
    if (swapchain == 0) return false;
    if (pixels.remaining() != (long) width * height * 4)
      throw new IllegalArgumentException("Frame dimensions differ");
    check(vkWaitForFences(device, fence, true, 2_000_000_000L), "wait upload fence");
    ensureStaging();
    lastSharedFence = 0;
    try (MemoryStack s = MemoryStack.stackPush()) {
      IntBuffer index = s.ints(0);
      int acquired = vkAcquireNextImageKHR(device, swapchain, 2_000_000_000L, available, 0, index);
      if (acquired == VK_ERROR_OUT_OF_DATE_KHR) {
        width = 0;
        return false;
      }
      if (acquired != VK_SUBOPTIMAL_KHR) check(acquired, "acquire image");
      int i = index.get(0), row = width * 4;
      long from = MemoryUtil.memAddress(pixels), to = MemoryUtil.memAddress(mapped);
      if (bottomUp)
        for (int y = 0; y < height; y++)
          MemoryUtil.memCopy(from + (long) (height - 1 - y) * row, to + (long) y * row, row);
      else MemoryUtil.memCopy(from, to, (long) row * height);
      check(vkResetCommandBuffer(command, 0), "reset commands");
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "begin commands");
      barrier(
          s,
          images[i],
          VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          0,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      VkBufferImageCopy.Buffer copy =
          VkBufferImageCopy.calloc(1, s).bufferOffset(0).bufferRowLength(0).bufferImageHeight(0);
      copy.imageSubresource()
          .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
          .mipLevel(0)
          .baseArrayLayer(0)
          .layerCount(1);
      copy.imageExtent().set(width, height, 1);
      vkCmdCopyBufferToImage(
          command, staging, images[i], VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
      barrier(
          s,
          images[i],
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          0,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
      check(vkEndCommandBuffer(command), "end commands");
      check(vkResetFences(device, fence), "reset fence");
      VkSubmitInfo submit =
          VkSubmitInfo.calloc(s)
              .sType$Default()
              .pWaitSemaphores(s.longs(available))
              .waitSemaphoreCount(1)
              .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_TRANSFER_BIT))
              .pCommandBuffers(s.pointers(command.address()))
              .pSignalSemaphores(s.longs(finished[i]));
      check(vkQueueSubmit(queue, submit, fence), "submit transfer");
      int result =
          vkQueuePresentKHR(
              queue,
              VkPresentInfoKHR.calloc(s)
                  .sType$Default()
                  .pWaitSemaphores(s.longs(finished[i]))
                  .swapchainCount(1)
                  .pSwapchains(s.longs(swapchain))
                  .pImageIndices(index));
      hostFrames++;
      hostBytes += (long) width * height * 4;
      if (result == VK_ERROR_OUT_OF_DATE_KHR
          || result == VK_SUBOPTIMAL_KHR
          || acquired == VK_SUBOPTIMAL_KHR) width = 0;
      else check(result, "present");
      frames++;
      return true;
    }
  }

  /** Phase 2: flip/copy the Vulkan-owned external color image directly into the swapchain. */
  public boolean present(WorldTarget target) {
    return present(target, null);
  }

  /** Phase 4: append a load-preserving Vulkan HUD pass, then present the same target. */
  public boolean present(WorldTarget target, UiFrame frame) {
    owner();
    if (swapchain == 0) return false;
    if (target == null
        || target.presenter != this
        || target.width != width
        || target.height != height)
      throw new IllegalArgumentException("World target dimensions/device differ");
    if (frame != null) prepareWorldUi(target, frame);
    check(vkWaitForFences(device, fence, true, 2_000_000_000L), "wait world target fence");
    try (MemoryStack s = MemoryStack.stackPush()) {
      IntBuffer index = s.ints(0);
      int acquired = vkAcquireNextImageKHR(device, swapchain, 2_000_000_000L, available, 0, index);
      if (acquired == VK_ERROR_OUT_OF_DATE_KHR) {
        width = 0;
        return false;
      }
      if (acquired != VK_SUBOPTIMAL_KHR) check(acquired, "acquire world target image");
      int i = index.get(0);
      target.releaseToVulkan();
      check(vkResetCommandBuffer(command, 0), "reset world target commands");
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "begin world target commands");
      if (frame == null) target.acquireForPresent(command);
      else {
        target.acquireForUi(command);
        worldUi.record(command, 0, frame, true);
        target.uiToPresent(command);
      }
      barrier(
          s,
          images[i],
          VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          0,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      VkImageBlit.Buffer blit = VkImageBlit.calloc(1, s);
      blit.srcSubresource()
          .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
          .mipLevel(0)
          .baseArrayLayer(0)
          .layerCount(1);
      blit.dstSubresource()
          .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
          .mipLevel(0)
          .baseArrayLayer(0)
          .layerCount(1);
      // Imported GL image row zero is the lower row; reverse source Y for presentation.
      blit.srcOffsets(0).set(0, height, 0);
      blit.srcOffsets(1).set(width, 0, 1);
      blit.dstOffsets(0).set(0, 0, 0);
      blit.dstOffsets(1).set(width, height, 1);
      vkCmdBlitImage(
          command,
          target.color.image,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          images[i],
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          blit,
          VK_FILTER_NEAREST);
      target.releaseAfterPresent(command);
      barrier(
          s,
          images[i],
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          0,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
      check(vkEndCommandBuffer(command), "end world target commands");
      check(vkResetFences(device, fence), "reset world target fence");
      VkSubmitInfo submit =
          VkSubmitInfo.calloc(s)
              .sType$Default()
              .waitSemaphoreCount(2)
              .pWaitSemaphores(s.longs(available, target.waitSemaphore()))
              .pWaitDstStageMask(
                  s.ints(
                      VK_PIPELINE_STAGE_TRANSFER_BIT,
                      frame == null
                          ? VK_PIPELINE_STAGE_TRANSFER_BIT
                          : VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT))
              .pCommandBuffers(s.pointers(command.address()))
              .pSignalSemaphores(s.longs(finished[i], target.signalSemaphore()));
      check(vkQueueSubmit(queue, submit, fence), "submit world target");
      target.presentSubmitted();
      int result =
          vkQueuePresentKHR(
              queue,
              VkPresentInfoKHR.calloc(s)
                  .sType$Default()
                  .pWaitSemaphores(s.longs(finished[i]))
                  .swapchainCount(1)
                  .pSwapchains(s.longs(swapchain))
                  .pImageIndices(index));
      if (result == VK_ERROR_OUT_OF_DATE_KHR
          || result == VK_SUBOPTIMAL_KHR
          || acquired == VK_SUBOPTIMAL_KHR) width = 0;
      else check(result, "present world target");
      frames++;
      return true;
    }
  }

  void prepareWorldUi(WorldTarget target, UiFrame frame) {
    owner();
    if (target == null
        || frame == null
        || target.presenter != this
        || frame.width < 1
        || frame.height < 1) throw new IllegalArgumentException("World UI target/frame mismatch");
    // Preflight is called while deciding whether the stock GL UI composite may be skipped.
    // The UI buffers/textures are persistent, so never rewrite or rebuild them while the
    // previous target presentation can still be reading them.
    check(vkWaitForFences(device, fence, true, 2_000_000_000L), "wait world UI prepare fence");
    if (worldUi == null) worldUi = new UiGpu(device, physical);
    if (worldUiGeneration != target.generation) {
      worldUi.resizeExternal(
          target.color.view, target.width, target.height, VK_FORMAT_R8G8B8A8_UNORM);
      worldUiGeneration = target.generation;
    }
    worldUi.prepare(frame);
  }

  void releaseWorldUi() {
    owner();
    UiGpu old = worldUi;
    worldUi = null;
    worldUiGeneration = -1;
    if (old != null) {
      check(vkDeviceWaitIdle(device), "idle before world UI release");
      old.close();
    }
  }

  private void barrier(
      MemoryStack s,
      long image,
      int oldLayout,
      int newLayout,
      int srcAccess,
      int dstAccess,
      int srcStage,
      int dstStage) {
    VkImageMemoryBarrier.Buffer b =
        VkImageMemoryBarrier.calloc(1, s)
            .sType$Default()
            .srcAccessMask(srcAccess)
            .dstAccessMask(dstAccess)
            .oldLayout(oldLayout)
            .newLayout(newLayout)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .image(image);
    b.subresourceRange()
        .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
        .baseMipLevel(0)
        .levelCount(1)
        .baseArrayLayer(0)
        .layerCount(1);
    vkCmdPipelineBarrier(command, srcStage, dstStage, 0, null, null, b);
  }

  public boolean bgra() {
    return format == VK_FORMAT_B8G8R8A8_UNORM;
  }

  /** Rasterizes UI geometry on Vulkan; no completed OpenGL framebuffer is read or copied. */
  public boolean renderUi(UiFrame frame) {
    owner();
    if (swapchain == 0) return false;
    releaseFrameTransfer();
    lastSharedFence = 0;
    if (testReadback) ensureStaging();
    check(vkWaitForFences(device, fence, true, 2_000_000_000L), "wait UI fence");
    if (ui == null) {
      ui = new UiGpu(device, physical);
      ui.resize(images, width, height, format);
    }
    ui.prepare(frame);
    try (MemoryStack s = MemoryStack.stackPush()) {
      IntBuffer index = s.ints(0);
      int acquired = vkAcquireNextImageKHR(device, swapchain, 2_000_000_000L, available, 0, index);
      if (acquired == VK_ERROR_OUT_OF_DATE_KHR) {
        width = 0;
        return false;
      }
      if (acquired != VK_SUBOPTIMAL_KHR) check(acquired, "acquire UI image");
      int i = index.get(0);
      check(vkResetCommandBuffer(command, 0), "reset UI commands");
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "begin UI commands");
      ui.record(command, i, frame);
      if (testReadback) {
        barrier(
            s,
            images[i],
            VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
            VK_ACCESS_TRANSFER_READ_BIT,
            VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT);
        var copy = VkBufferImageCopy.calloc(1, s);
        copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        copy.imageExtent().set(width, height, 1);
        vkCmdCopyImageToBuffer(
            command, images[i], VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, staging, copy);
        var host =
            VkBufferMemoryBarrier.calloc(1, s)
                .sType$Default()
                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .buffer(staging)
                .offset(0)
                .size(VK_WHOLE_SIZE);
        vkCmdPipelineBarrier(
            command,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_HOST_BIT,
            0,
            null,
            host,
            null);
        barrier(
            s,
            images[i],
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_IMAGE_LAYOUT_PRESENT_SRC_KHR,
            VK_ACCESS_TRANSFER_READ_BIT,
            0,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT);
      }
      check(vkEndCommandBuffer(command), "end UI commands");
      check(vkResetFences(device, fence), "reset UI fence");
      var submit =
          VkSubmitInfo.calloc(s)
              .sType$Default()
              .pWaitSemaphores(s.longs(available))
              .waitSemaphoreCount(1)
              .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT))
              .pCommandBuffers(s.pointers(command.address()))
              .pSignalSemaphores(s.longs(finished[i]));
      check(vkQueueSubmit(queue, submit, fence), "submit UI draws");
      int result =
          vkQueuePresentKHR(
              queue,
              VkPresentInfoKHR.calloc(s)
                  .sType$Default()
                  .pWaitSemaphores(s.longs(finished[i]))
                  .swapchainCount(1)
                  .pSwapchains(s.longs(swapchain))
                  .pImageIndices(index));
      if (result == VK_ERROR_OUT_OF_DATE_KHR
          || result == VK_SUBOPTIMAL_KHR
          || acquired == VK_SUBOPTIMAL_KHR) width = 0;
      else check(result, "present UI");
      frames++;
      return true;
    }
  }

  public String deviceName() {
    return deviceName;
  }

  boolean worldTargetCapable() {
    return worldTargetCapable;
  }

  VkPhysicalDevice physical() {
    return physical;
  }

  VkDevice device() {
    return device;
  }

  VkQueue queue() {
    return queue;
  }

  int family() {
    return family;
  }

  long pool() {
    return pool;
  }

  boolean usesSharedContext(ModelInterop context) {
    return sharedContext != null && sharedContext == context;
  }

  /** GPU pixel oracle for tests only, disabled in normal launches. Bytes match bgra(). */
  public ByteBuffer testPixels() {
    owner();
    if (!testReadback) throw new IllegalStateException("Test readback disabled");
    check(
        vkWaitForFences(
            device, lastSharedFence != 0 ? lastSharedFence : fence, true, 2_000_000_000L),
        "test pixel fence");
    return mapped.asReadOnlyBuffer();
  }

  public long frames() {
    return frames;
  }

  public int width() {
    return width;
  }

  public int height() {
    return height;
  }

  Thread ownerThread() {
    return owner;
  }

  boolean ownsCurrentThread() {
    return Thread.currentThread() == owner;
  }

  private void owner() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("Vulkan presenter used on a different thread");
  }

  public static void check(int result, String operation) {
    if (result != VK_SUCCESS) throw new IllegalStateException(operation + ": VkResult=" + result);
  }

  static boolean isDeviceLost(Throwable failure) {
    for (Throwable e = failure; e != null; e = e.getCause())
      if (String.valueOf(e.getMessage()).contains("VkResult=" + VK_ERROR_DEVICE_LOST)) return true;
    return false;
  }

  private void releaseImages() {
    releaseFrameTransfer();
    if (ui != null) ui.releaseTargets();
    if (mapped != null) {
      vkUnmapMemory(device, memory);
      mapped = null;
    }
    if (staging != 0) {
      vkDestroyBuffer(device, staging, null);
      staging = 0;
    }
    if (memory != 0) {
      vkFreeMemory(device, memory, null);
      memory = 0;
    }
    for (long sem : finished) if (sem != 0) vkDestroySemaphore(device, sem, null);
    finished = new long[0];
    images = new long[0];
    if (swapchain != 0) {
      vkDestroySwapchainKHR(device, swapchain, null);
      swapchain = 0;
    }
    width = height = 0;
  }

  @Override
  public void close() {
    owner();
    ModelInterop borrowed = sharedContext;
    sharedContext = null;
    try {
      if (device != null) {
        vkDeviceWaitIdle(device);
        releaseImages();
        if (worldUi != null) {
          worldUi.close();
          worldUi = null;
          worldUiGeneration = -1;
        }
        if (ui != null) {
          ui.close();
          ui = null;
        }
        if (available != 0) {
          vkDestroySemaphore(device, available, null);
          available = 0;
        }
        if (fence != 0) {
          vkDestroyFence(device, fence, null);
          fence = 0;
        }
        if (pool != 0) {
          vkDestroyCommandPool(device, pool, null);
          pool = 0;
        }
        if (borrowed == null) vkDestroyDevice(device, null);
        device = null;
      }
      if (instance != null) {
        if (surface != 0) {
          vkDestroySurfaceKHR(instance, surface, null);
          surface = 0;
        }
        if (borrowed == null) vkDestroyInstance(instance, null);
        instance = null;
      }
    } finally {
      if (borrowed != null) borrowed.close();
    }
  }
}
