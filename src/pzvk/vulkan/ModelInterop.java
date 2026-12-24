// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.KHRSurface.VK_KHR_SURFACE_EXTENSION_NAME;
import static org.lwjgl.vulkan.KHRSwapchain.VK_KHR_SWAPCHAIN_EXTENSION_NAME;
import static org.lwjgl.vulkan.KHRWin32Surface.VK_KHR_WIN32_SURFACE_EXTENSION_NAME;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Windows transition transport. GPU semaphores order GL copies and Vulkan geometry. No image
 * readbacks or per-draw CPU fence wait; a busy slot leaves the native draw intact.
 */
final class ModelInterop implements AutoCloseable {
  private static ModelInterop shared;
  private static int sharedReferences;
  private static final java.util.concurrent.atomic.AtomicInteger LIVE_DEVICES =
      new java.util.concurrent.atomic.AtomicInteger();
  VkInstance instance;
  VkPhysicalDevice physical;
  VkDevice device;
  VkQueue queue;
  int family;
  long pool;
  final java.util.List<Slot> slots = new java.util.ArrayList<>();
  int next;
  long reservedBytes, geometryBytes, clock, retired, busy;
  final Thread owner = Thread.currentThread();
  String name;
  ModelPixels pixels;
  final long targetBudget;
  final int slotLimit;
  DevicePipelineCache pipelineCache;
  final java.util.List<Long> exportedHandles = new java.util.ArrayList<>();
  private final boolean sharedManaged;
  private boolean externalPresentReady, destroyed;

  static boolean supported() {
    var c = GL.getCapabilities();
    return Platform.get() == Platform.WINDOWS
        && c.OpenGL43
        && c.GL_EXT_memory_object_win32
        && c.GL_EXT_semaphore_win32;
  }

  static ModelInterop acquireShared() {
    synchronized (ModelInterop.class) {
      if (!WorldPresenter.sharedDeviceCreationAllowed())
        throw new UnsupportedOperationException(
            "shared Vulkan owner waiting for deferred menu teardown");
      if (shared == null || shared.device == null) {
        shared = new ModelInterop(true, 128L * 1024 * 1024, 64, true);
        sharedReferences = 0;
      }
      sharedReferences++;
      return shared;
    }
  }

  static ModelInterop sharedContext() {
    synchronized (ModelInterop.class) {
      return shared != null && shared.device != null ? shared : null;
    }
  }

  void retainForPresenter() {
    synchronized (ModelInterop.class) {
      if (!sharedManaged || shared != this || device == null)
        throw new IllegalStateException("world presenter requires the live shared interop device");
      sharedReferences++;
    }
  }

  static int liveDeviceCount() {
    return LIVE_DEVICES.get();
  }

  String presentPreflightReason() {
    if (Thread.currentThread() != owner) return "shared Vulkan owner is not RenderThread";
    if (!sharedManaged || sharedContext() != this)
      return "shared Vulkan device is not process-owned";
    if (instance == null
        || physical == null
        || device == null
        || queue == null
        || !externalPresentReady) return "shared Vulkan device lacks present/external extensions";
    if (LIVE_DEVICES.get() != 1)
      return "multiple render-thread Vulkan devices active=" + LIVE_DEVICES.get();
    for (var slot : slots) {
      int state = vkGetFenceStatus(device, slot.fence);
      if (state == VK_NOT_READY) return "model Vulkan queue still busy";
      check(state, "model preflight fence");
      if (slot.target != null && !slot.target.consumptionFinished())
        return "GL imported model target still in flight";
    }
    return null;
  }

  boolean targetInteropProven() {
    return Thread.currentThread() == owner
        && sharedManaged
        && sharedContext() == this
        && externalPresentReady
        && LIVE_DEVICES.get() == 1;
  }

  ModelInterop() {
    this(true);
  }

  ModelInterop(boolean modelSlots) {
    this(modelSlots, 128L * 1024 * 1024, 64);
  }

  ModelInterop(boolean modelSlots, long targetBudget, int slotLimit) {
    this(modelSlots, targetBudget, slotLimit, false);
  }

  private ModelInterop(
      boolean modelSlots, long targetBudget, int slotLimit, boolean sharedManaged) {
    if (targetBudget < 1 || slotLimit < 3) throw new IllegalArgumentException("Model cache budget");
    this.slotLimit = slotLimit;
    this.sharedManaged = sharedManaged;
    if (!supported()) throw new UnsupportedOperationException("GPU sharing unavailable");
    VulkanRuntime.configure();
    try (MemoryStack s = MemoryStack.stackPush()) {
      var uuid = s.malloc(16);
      EXTSemaphore.glGetUnsignedBytei_vEXT(EXTSemaphore.GL_DEVICE_UUID_EXT, 0, uuid);
      var app =
          VkApplicationInfo.calloc(s)
              .sType$Default()
              .pApplicationName(s.UTF8("PZ Vulkan models"))
              .apiVersion(VK_API_VERSION_1_1);
      var ci = VkInstanceCreateInfo.calloc(s).sType$Default().pApplicationInfo(app);
      VulkanRuntime.instanceInfo(
          ci, s, VK_KHR_SURFACE_EXTENSION_NAME, VK_KHR_WIN32_SURFACE_EXTENSION_NAME);
      var out = s.mallocPointer(1);
      check(vkCreateInstance(ci, null, out), "model instance");
      instance = new VkInstance(out.get(0), ci);
      var count = s.ints(0);
      check(vkEnumeratePhysicalDevices(instance, count, null), "model devices");
      var list = s.mallocPointer(count.get(0));
      check(vkEnumeratePhysicalDevices(instance, count, list), "model devices");
      for (int i = 0; i < list.remaining(); i++) {
        var candidate = new VkPhysicalDevice(list.get(i), instance);
        var id = VkPhysicalDeviceIDProperties.calloc(s).sType$Default();
        var props = VkPhysicalDeviceProperties2.calloc(s).sType$Default().pNext(id);
        vkGetPhysicalDeviceProperties2(candidate, props);
        if (!id.deviceUUID().equals(uuid)) continue;
        boolean compatible;
        try (MemoryStack probe = MemoryStack.stackPush()) {
          var ext = VulkanRuntime.deviceExtensions(candidate, probe);
          compatible =
              ext.contains("VK_KHR_external_memory_win32")
                  && ext.contains("VK_KHR_external_semaphore_win32")
                  && ext.contains(VK_KHR_SWAPCHAIN_EXTENSION_NAME);
        }
        if (!compatible) continue;
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, count, null);
        var families = VkQueueFamilyProperties.calloc(count.get(0), s);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, count, families);
        for (int j = 0; j < families.remaining(); j++)
          if ((families.get(j).queueFlags() & VK_QUEUE_GRAPHICS_BIT) != 0) {
            physical = candidate;
            family = j;
            name = props.properties().deviceNameString();
            break;
          }
        if (physical != null) break;
      }
      if (physical == null)
        throw new UnsupportedOperationException(
            "No Vulkan device matching the GL UUID and external handles");
      var queues =
          VkDeviceQueueCreateInfo.calloc(1, s)
              .sType$Default()
              .queueFamilyIndex(family)
              .pQueuePriorities(s.floats(1));
      var dc = VkDeviceCreateInfo.calloc(s).sType$Default().pQueueCreateInfos(queues);
      VulkanRuntime.deviceInfo(
          dc,
          physical,
          s,
          "VK_KHR_external_memory_win32",
          "VK_KHR_external_semaphore_win32",
          VK_KHR_SWAPCHAIN_EXTENSION_NAME);
      check(vkCreateDevice(physical, dc, null, out), "model device");
      device = new VkDevice(out.get(0), physical, dc);
      LIVE_DEVICES.incrementAndGet();
      vkGetDeviceQueue(device, family, 0, out);
      queue = new VkQueue(out.get(0), device);
      externalPresentReady = true;
      pipelineCache = new DevicePipelineCache(device, physical);
      var handle = s.mallocLong(1);
      check(
          vkCreateCommandPool(
              device,
              VkCommandPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT)
                  .queueFamilyIndex(family),
              null,
              handle),
          "model command pool");
      pool = handle.get(0);
      if (modelSlots) for (int i = 0; i < 3; i++) slots.add(new Slot());
      this.targetBudget = CachePolicy.modelBudget(this, targetBudget, sharedManaged);
    } catch (Throwable e) {
      destroy();
      throw e;
    }
  }

  Slot acquire() {
    if (WorldPresenter.pauseSurfaceSubmissions()) return null;
    if (owner != Thread.currentThread()) throw new IllegalStateException("model context thread");
    for (int i = 0; i < slots.size(); i++) {
      var slot = slots.get(Math.floorMod(next++, slots.size()));
      int status = vkGetFenceStatus(device, slot.fence);
      if (status == VK_SUCCESS) return slot;
      if (status != VK_NOT_READY) check(status, "model fence poll");
    }
    return null;
  }

  Slot acquire(int w, int h, int depth, int tw, int th) {
    if (WorldPresenter.pauseSurfaceSubmissions()) return null;
    return acquire(w, h, depth, tw, th, 1);
  }

  Slot acquire(int w, int h, int depth, int tw, int th, int levels) {
    if (WorldPresenter.pauseSurfaceSubmissions()) return null;
    return acquire(w, h, depth, tw, th, levels, new NativeModelTexture[0]);
  }

  Slot acquire(int w, int h, int depth, int tw, int th, int levels, NativeModelTexture[] extra) {
    return CachePolicy.acquire(this, w, h, depth, tw, th, levels, extra);
  }

  final class Slot implements AutoCloseable {
    VkCommandBuffer cmd;
    long fence, toVk, toGl, handleVk, handleGl, reservation, geometryReservation, lastUse;
    int glToVk, glToGl;
    SceneGpu gpu;
    SharedModelTarget target;
    ModelPixels.Region pixelRegion;
    int pixelX, pixelY;
    boolean pixelize;

    Slot() {
      try (MemoryStack s = MemoryStack.stackPush()) {
        var p = s.mallocPointer(1);
        var l = s.mallocLong(1);
        check(
            vkAllocateCommandBuffers(
                device,
                VkCommandBufferAllocateInfo.calloc(s)
                    .sType$Default()
                    .commandPool(pool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1),
                p),
            "model commands");
        cmd = new VkCommandBuffer(p.get(0), device);
        check(
            vkCreateFence(
                device,
                VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
                null,
                l),
            "model fence");
        fence = l.get(0);
        toVk = semaphore();
        toGl = semaphore();
        glToVk = importSemaphore(toVk);
        handleVk = exportedHandles.remove(exportedHandles.size() - 1);
        glToGl = importSemaphore(toGl);
        handleGl = exportedHandles.remove(exportedHandles.size() - 1);
        gpu = new SceneGpu(device, physical, pipelineCacheHandle());
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    void prepare(SceneFrame frame, int depthFormat, int tw, int th) {
      prepare(frame, depthFormat, tw, th, false, false);
    }

    void prepare(
        SceneFrame frame, int depthFormat, int tw, int th, boolean linear, boolean repeat) {
      prepare(frame, depthFormat, tw, th, 1, linear, linear, false, repeat);
    }

    void prepare(
        SceneFrame frame,
        int depthFormat,
        int tw,
        int th,
        int levels,
        boolean minLinear,
        boolean magLinear,
        boolean mipLinear,
        boolean repeat) {
      prepare(
          frame,
          depthFormat,
          tw,
          th,
          levels,
          minLinear,
          magLinear,
          mipLinear,
          repeat,
          new NativeModelTexture[0]);
    }

    void prepare(
        SceneFrame frame,
        int depthFormat,
        int tw,
        int th,
        int levels,
        boolean minLinear,
        boolean magLinear,
        boolean mipLinear,
        boolean repeat,
        NativeModelTexture[] extra) {
      long required = Math.max(65536, frame.vertices.remaining());
      if (required > geometryReservation) {
        long growth = required - geometryReservation;
        if (geometryBytes + growth > 64L * 1024 * 1024)
          throw new UnsupportedOperationException("model GPU geometry budget");
        geometryBytes += growth;
        geometryReservation = required;
      }
      if (target != null
          && target.fits(frame.width, frame.height)
          && target.depthGlFormat == depthFormat
          && target.texture.width == tw
          && target.texture.height == th
          && target.texture.levels == levels
          && target.sameExtras(extra)) {
        // POT allocation already covers this logical size — only reshape viewport/FB, never
        // re-export memory.
        if (target.width != frame.width || target.height != frame.height) {
          target.reshape(frame.width, frame.height);
          gpu.useShared(target);
        }
      } else {
        // Prefer the consumer fence over glFinish so we do not stall the whole GL queue on reshape.
        if (target != null) {
          if (!target.consumptionFinished()) target.awaitConsumption(50_000_000L);
          if (pixelRegion != null) {
            pixelRegion.close();
            pixelRegion = null;
          }
          gpu.releaseTargets();
          target.close();
          target = null;
        }
        CachePolicy.targetCreated(
            System.out,
            "[PZVulkanFramework] shared model target "
                + frame.width
                + "x"
                + frame.height
                + " alloc="
                + SharedModelTarget.allocationExtent(frame.width)
                + "x"
                + SharedModelTarget.allocationExtent(frame.height)
                + " depth="
                + depthFormat
                + " texture="
                + tw
                + "x"
                + th);
        target =
            new SharedModelTarget(
                ModelInterop.this, frame.width, frame.height, depthFormat, tw, th, levels, extra);
        initializeTarget();
        gpu.useShared(target);
      }
      boolean pixelStyle = RenderSettings.pixelModels();
      // Old-build look comes from crisp texels. Keep nearest sampling whenever the style toggle is
      // on.
      target.textureSource.linear = pixelStyle ? false : magLinear;
      target.textureSource.minLinear = pixelStyle ? false : minLinear;
      target.textureSource.mipLinear = pixelStyle ? false : mipLinear;
      target.textureSource.repeat = repeat;
      frame.textures.put(SharedModelTarget.TEXTURE_KEY, target.textureSource);
      for (int i = 0; i < extra.length; i++) {
        extra[i].sampling(target.extraSources.get(i));
        if (pixelStyle) {
          target.extraSources.get(i).linear = false;
          target.extraSources.get(i).minLinear = false;
          target.extraSources.get(i).mipLinear = false;
        }
        frame.textures.put(NativeModelTexture.KEYS[i + 1], target.extraSources.get(i));
      }
      gpu.prepare(frame);
    }

    void draw(SceneFrame frame, int destination, int sourceTexture, int vx, int vy) {
      render(frame, destination, sourceTexture, vx, vy);
      target.copyOut(destination, vx, vy);
    }

    void render(SceneFrame frame, int destination, int sourceTexture, int vx, int vy) {
      render(frame, destination, sourceTexture, vx, vy, new int[0]);
    }

    void render(SceneFrame frame, int destination, int sourceTexture, int vx, int vy, int[] extra) {
      pixelX = vx;
      pixelY = vy;
      // Screen-space 2x2 only for small on-screen footprints (distant models). Close-ups use
      // nearest textures instead — that matches old builds better than a mosaic grid.
      boolean wantStyle =
          RenderSettings.pixelModels()
              && frame.draws.stream().allMatch(d -> d.state().colorMask() == 15);
      pixelize = wantStyle && (long) frame.width * frame.height <= 128L * 128L;
      if (pixelize && pixelRegion == null) {
        if (pixels == null) pixels = new ModelPixels(ModelInterop.this);
        pixelRegion = pixels.new Region(target);
      }
      target.copyIn(destination, sourceTexture, vx, vy, extra);
      try (MemoryStack s = MemoryStack.stackPush()) {
        EXTSemaphore.glSignalSemaphoreEXT(
            glToVk, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
        GL11.glFlush();
        submit(frame);
        EXTSemaphore.glWaitSemaphoreEXT(
            glToGl, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
        target.markConsumed();
      }
    }

    /** Multiple old texture runs, one ownership transfer; preserve each run's pixel filter. */
    void renderBatch(
        SceneFrame frame,
        int destination,
        int sourceTexture,
        int vx,
        int vy,
        int[] extra,
        java.util.List<ModelCompositor.Pass> passes) {
      boolean styled = passes.stream().anyMatch(ModelCompositor.Pass::pixelize);
      if (styled && pixelRegion == null) {
        if (pixels == null) pixels = new ModelPixels(ModelInterop.this);
        pixelRegion = pixels.new Region(target);
      }
      try (MemoryStack s = MemoryStack.stackPush()) {
        check(vkResetCommandBuffer(cmd, 0), "batch reset");
        check(
            vkBeginCommandBuffer(
                cmd,
                VkCommandBufferBeginInfo.calloc(s)
                    .sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
            "batch begin");
        target.acquire(cmd, family);
        for (var pass : passes) {
          if (pass.pixelize()) pixelRegion.capture(cmd, pass.x(), pass.y(), pass.w(), pass.h());
          gpu.recordRange(cmd, 0, frame, pass.first(), pass.end());
          if (pass.pixelize())
            pixelRegion.apply(cmd, vx, vy, pass.x(), pass.y(), pass.w(), pass.h());
          // Prior depth/stencil/color writes (and optional compute filter) feed the next run.
          vkCmdPipelineBarrier(
              cmd,
              VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
              VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
              0,
              VkMemoryBarrier.calloc(1, s)
                  .sType$Default()
                  .srcAccessMask(VK_ACCESS_MEMORY_WRITE_BIT)
                  .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT),
              null,
              null);
        }
        target.release(cmd, family);
        check(vkEndCommandBuffer(cmd), "batch end");
        target.copyIn(destination, sourceTexture, vx, vy, extra);
        EXTSemaphore.glSignalSemaphoreEXT(
            glToVk, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
        GL11.glFlush();
        check(vkResetFences(device, fence), "batch reset fence");
        check(
            vkQueueSubmit(
                queue,
                VkSubmitInfo.calloc(s)
                    .sType$Default()
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(s.longs(toVk))
                    .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
                    .pCommandBuffers(s.pointers(cmd.address()))
                    .pSignalSemaphores(s.longs(toGl)),
                fence),
            "batch submit");
        EXTSemaphore.glWaitSemaphoreEXT(
            glToGl, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
        target.markConsumed();
      }
    }

    void initializeTarget() {
      try (MemoryStack s = MemoryStack.stackPush()) {
        check(vkResetCommandBuffer(cmd, 0), "initialize shared reset");
        check(
            vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
            "initialize shared begin");
        target.initialize(cmd, family);
        check(vkEndCommandBuffer(cmd), "initialize shared end");
        check(vkResetFences(device, fence), "initialize shared fence");
        check(
            vkQueueSubmit(
                queue,
                VkSubmitInfo.calloc(s)
                    .sType$Default()
                    .pCommandBuffers(s.pointers(cmd.address()))
                    .pSignalSemaphores(s.longs(toGl)),
                fence),
            "initialize shared submit");
        check(vkWaitForFences(device, fence, true, 2_000_000_000L), "initialize shared images");
        EXTSemaphore.glWaitSemaphoreEXT(
            glToGl, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
        target.markConsumed();
      }
    }

    void submit(SceneFrame frame) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        check(vkResetCommandBuffer(cmd, 0), "model reset");
        check(
            vkBeginCommandBuffer(
                cmd,
                VkCommandBufferBeginInfo.calloc(s)
                    .sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
            "model begin");
        target.acquire(cmd, family);
        if (pixelize) pixelRegion.capture(cmd);
        gpu.record(cmd, 0, frame);
        if (pixelize) pixelRegion.apply(cmd, pixelX, pixelY);
        target.release(cmd, family);
        check(vkEndCommandBuffer(cmd), "model end");
        check(vkResetFences(device, fence), "model reset fence");
        check(
            vkQueueSubmit(
                queue,
                VkSubmitInfo.calloc(s)
                    .sType$Default()
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(s.longs(toVk))
                    .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
                    .pCommandBuffers(s.pointers(cmd.address()))
                    .pSignalSemaphores(s.longs(toGl)),
                fence),
            "model submit");
      }
    }

    public void close() {
      if (pixelRegion != null) {
        pixelRegion.close();
        pixelRegion = null;
      }
      if (gpu != null) {
        gpu.close();
        gpu = null;
      }
      if (target != null) {
        target.close();
        target = null;
      }
      if (glToVk != 0) {
        EXTSemaphore.glDeleteSemaphoresEXT(glToVk);
        glToVk = 0;
      }
      if (glToGl != 0) {
        EXTSemaphore.glDeleteSemaphoresEXT(glToGl);
        glToGl = 0;
      }
      if (device != null) {
        if (toVk != 0) {
          vkDestroySemaphore(device, toVk, null);
          toVk = 0;
        }
        if (toGl != 0) {
          vkDestroySemaphore(device, toGl, null);
          toGl = 0;
        }
        if (fence != 0) {
          vkDestroyFence(device, fence, null);
          fence = 0;
        }
        if (cmd != null) {
          vkFreeCommandBuffers(device, pool, cmd);
          cmd = null;
        }
      }
      closeHandle(handleVk);
      closeHandle(handleGl);
      handleVk = handleGl = 0;
      reservedBytes -= reservation;
      geometryBytes -= geometryReservation;
      reservation = geometryReservation = 0;
    }
  }

  long semaphore() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var export =
          VkExportSemaphoreCreateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
      var out = s.mallocLong(1);
      check(
          vkCreateSemaphore(
              device, VkSemaphoreCreateInfo.calloc(s).sType$Default().pNext(export), null, out),
          "shared semaphore");
      return out.get(0);
    }
  }

  int importSemaphore(long semaphore) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var p = s.mallocPointer(1);
      check(
          KHRExternalSemaphoreWin32.vkGetSemaphoreWin32HandleKHR(
              device,
              VkSemaphoreGetWin32HandleInfoKHR.calloc(s)
                  .sType$Default()
                  .semaphore(semaphore)
                  .handleType(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT),
              p),
          "semaphore handle");
      int gl = EXTSemaphore.glGenSemaphoresEXT();
      try {
        EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(
            gl, EXTSemaphoreWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, p.get(0));
        SharedModelTarget.checkGl("import semaphore");
        exportedHandles.add(p.get(0));
        return gl;
      } catch (Throwable e) {
        EXTSemaphore.glDeleteSemaphoresEXT(gl);
        closeHandle(p.get(0));
        throw e;
      }
    }
  }

  static void closeHandle(long handle) {
    if (handle != 0)
      JNI.invokePZ(
          handle, org.lwjgl.system.windows.Kernel32.getLibrary().getFunctionAddress("CloseHandle"));
  }

  long pipelineCacheHandle() {
    return pipelineCache == null ? 0L : pipelineCache.handle();
  }

  public void close() {
    if (sharedManaged) {
      boolean release = false;
      synchronized (ModelInterop.class) {
        if (shared != this || sharedReferences <= 0) return;
        if (--sharedReferences == 0) {
          shared = null;
          release = true;
        }
      }
      if (!release) return;
    }
    destroy();
  }

  private void destroy() {
    if (destroyed) return;
    destroyed = true;
    if (device != null) {
      GL11.glFinish();
      vkDeviceWaitIdle(device);
      for (var slot : slots) if (slot != null) slot.close();
      slots.clear();
      if (pixels != null) {
        pixels.close();
        pixels = null;
      }
      if (pipelineCache != null) {
        pipelineCache.close();
        pipelineCache = null;
      }
      for (long h : exportedHandles) closeHandle(h);
      exportedHandles.clear();
      if (pool != 0) {
        vkDestroyCommandPool(device, pool, null);
        pool = 0;
      }
      vkDestroyDevice(device, null);
      device = null;
      LIVE_DEVICES.decrementAndGet();
    }
    if (instance != null) {
      vkDestroyInstance(instance, null);
      instance = null;
    }
    externalPresentReady = false;
  }
}
