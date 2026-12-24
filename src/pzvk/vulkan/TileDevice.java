// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import java.util.*;
import org.lwjgl.*;
import org.lwjgl.system.*;
import org.lwjgl.system.Platform;
import org.lwjgl.vulkan.*;

/** Offscreen Vulkan graphics device. No window, game classes or OpenGL calls. */
public final class TileDevice implements AutoCloseable {
  private VkInstance instance;
  private VkPhysicalDevice physical;
  private VkDevice device;
  private VkQueue queue;
  private VkCommandBuffer cmd;
  private long pool, fence;
  private TileGpu gpu;
  private final Thread owner = Thread.currentThread();
  public final String name;
  public final boolean sharedExport;
  private SharedTileOutput lastShared;
  private final Set<SharedTileOutput> liveShared =
      Collections.newSetFromMap(new IdentityHashMap<>());
  private final Map<Long, ArrayDeque<SharedTileOutput>> freeShared = new HashMap<>();
  private static final int SHARED_POOL_CAP = 4;

  public TileDevice() {
    VulkanRuntime.configure();
    String selected = "";
    boolean share = false;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var app =
          VkApplicationInfo.calloc(s)
              .sType$Default()
              .pApplicationName(s.UTF8("PZ Vulkan tiles"))
              .apiVersion(VK_API_VERSION_1_1);
      var ici = VkInstanceCreateInfo.calloc(s).sType$Default().pApplicationInfo(app);
      var ptr = s.mallocPointer(1);
      try {
        VulkanRuntime.instanceInfo(ici, s, "VK_KHR_get_physical_device_properties2");
      } catch (IllegalStateException e) {
        VulkanRuntime.instanceInfo(ici, s);
      }
      check(vkCreateInstance(ici, null, ptr), "tile instance");
      instance = new VkInstance(ptr.get(0), ici);
      var count = s.ints(0);
      check(vkEnumeratePhysicalDevices(instance, count, null), "tile devices");
      var devices = s.mallocPointer(count.get(0));
      check(vkEnumeratePhysicalDevices(instance, count, devices), "tile devices");
      int family = -1, best = -1;
      for (int i = 0; i < devices.remaining(); i++) {
        var candidate = new VkPhysicalDevice(devices.get(i), instance);
        var props = VkPhysicalDeviceProperties.calloc(s);
        vkGetPhysicalDeviceProperties(candidate, props);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, count, null);
        var families = VkQueueFamilyProperties.calloc(count.get(0), s);
        vkGetPhysicalDeviceQueueFamilyProperties(candidate, count, families);
        for (int f = 0; f < families.remaining(); f++)
          if ((families.get(f).queueFlags() & VK_QUEUE_GRAPHICS_BIT) != 0) {
            int score = props.deviceType() == VK_PHYSICAL_DEVICE_TYPE_DISCRETE_GPU ? 2 : 1;
            if (score > best) {
              physical = candidate;
              family = f;
              best = score;
              selected = props.deviceNameString();
            }
            break;
          }
      }
      if (physical == null) throw new IllegalStateException("No Vulkan graphics queue");
      var queues =
          VkDeviceQueueCreateInfo.calloc(1, s)
              .sType$Default()
              .queueFamilyIndex(family)
              .pQueuePriorities(s.floats(1));
      var ci = VkDeviceCreateInfo.calloc(s).sType$Default().pQueueCreateInfos(queues);
      // Probe extensions on a nested stack to avoid exhausting the outer MemoryStack.
      try (MemoryStack probe = MemoryStack.stackPush()) {
        var ext = VulkanRuntime.deviceExtensions(physical, probe);
        share =
            Platform.get() == Platform.WINDOWS
                && ext.contains("VK_KHR_external_memory")
                && ext.contains("VK_KHR_external_memory_win32");
      }
      if (share)
        VulkanRuntime.deviceInfo(
            ci, physical, s, "VK_KHR_external_memory", "VK_KHR_external_memory_win32");
      else VulkanRuntime.deviceInfo(ci, physical, s);
      check(vkCreateDevice(physical, ci, null, ptr), "tile device");
      device = new VkDevice(ptr.get(0), physical, ci);
      vkGetDeviceQueue(device, family, 0, ptr);
      queue = new VkQueue(ptr.get(0), device);
      var handle = s.mallocLong(1);
      check(
          vkCreateCommandPool(
              device,
              VkCommandPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .queueFamilyIndex(family)
                  .flags(VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT),
              null,
              handle),
          "tile command pool");
      pool = handle.get(0);
      check(
          vkAllocateCommandBuffers(
              device,
              VkCommandBufferAllocateInfo.calloc(s)
                  .sType$Default()
                  .commandPool(pool)
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              ptr),
          "tile command buffer");
      cmd = new VkCommandBuffer(ptr.get(0), device);
      check(
          vkCreateFence(
              device,
              VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
              null,
              handle),
          "tile fence");
      fence = handle.get(0);
      gpu = new TileGpu(device, physical, family);
    } catch (Throwable e) {
      close();
      throw e;
    }
    name = selected;
    sharedExport = share;
  }

  private void owner() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("Tile device thread changed");
  }

  public void render(TileFrame frame) {
    render(frame, false);
  }

  public void render(TileFrame frame, boolean preferShared) {
    owner();
    check(vkWaitForFences(device, fence, true, 5_000_000_000L), "tile reuse fence");
    gpu.resize(frame.width, frame.height);
    gpu.prepare(frame);
    SharedTileOutput shared = null;
    if (preferShared && sharedExport) {
      try {
        shared = acquireShared(frame.width, frame.height);
        liveShared.add(shared);
      } catch (UnsupportedOperationException ignored) {
        shared = null;
      }
    }
    try (MemoryStack s = MemoryStack.stackPush()) {
      check(vkResetCommandBuffer(cmd, 0), "tile reset");
      check(
          vkBeginCommandBuffer(
              cmd,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "tile begin");
      gpu.record(cmd, 0, frame, shared);
      check(vkEndCommandBuffer(cmd), "tile end");
      check(vkResetFences(device, fence), "tile reset fence");
      check(
          vkQueueSubmit(
              queue,
              VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(cmd.address())),
              fence),
          "tile submit");
      check(vkWaitForFences(device, fence, true, 5_000_000_000L), "tile readback fence");
    }
    if (shared != null) shared.externalOwned = true;
    if (lastShared != null) {
      releaseShared(lastShared);
      lastShared = null;
    }
    lastShared = shared;
  }

  private static long sharedKey(int w, int h) {
    return (((long) w) << 32) | (h & 0xffffffffL);
  }

  private SharedTileOutput acquireShared(int w, int h) {
    ArrayDeque<SharedTileOutput> q = freeShared.get(sharedKey(w, h));
    if (q != null) {
      SharedTileOutput recycled = q.pollFirst();
      if (recycled != null) return recycled;
    }
    return new SharedTileOutput(device, physical, w, h);
  }

  void releaseShared(SharedTileOutput shared) {
    owner();
    if (shared == null) return;
    liveShared.remove(shared);
    long key = sharedKey(shared.w, shared.h);
    ArrayDeque<SharedTileOutput> q = freeShared.computeIfAbsent(key, k -> new ArrayDeque<>());
    if (q.size() < SHARED_POOL_CAP) {
      q.offerLast(shared);
      return;
    }
    shared.closeVulkan();
  }

  /** Takes ownership of the last shared export, if any. */
  public SharedTileOutput takeShared() {
    owner();
    SharedTileOutput out = lastShared;
    lastShared = null;
    return out;
  }

  public ByteBuffer color() {
    owner();
    return gpu.colorPixels();
  }

  public ByteBuffer depth() {
    owner();
    return gpu.depthPixels();
  }

  public ByteBuffer depth16() {
    owner();
    return gpu.depth16Pixels();
  }

  public void close() {
    owner();
    if (device != null) {
      vkDeviceWaitIdle(device);
      if (lastShared != null) {
        releaseShared(lastShared);
        lastShared = null;
      }
      for (var s : new ArrayList<>(liveShared)) releaseShared(s);
      for (ArrayDeque<SharedTileOutput> q : freeShared.values())
        while (!q.isEmpty()) {
          SharedTileOutput o = q.pollFirst();
          if (o != null) o.closeVulkan();
        }
      freeShared.clear();
      if (gpu != null) {
        gpu.close();
        gpu = null;
      }
      if (fence != 0) vkDestroyFence(device, fence, null);
      if (pool != 0) vkDestroyCommandPool(device, pool, null);
      vkDestroyDevice(device, null);
      device = null;
    }
    if (instance != null) {
      vkDestroyInstance(instance, null);
      instance = null;
    }
  }
}
