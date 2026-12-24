// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Offscreen Vulkan graphics device. No window, game classes or OpenGL calls. */
public final class OffscreenContext implements AutoCloseable {
  private VkInstance instance;
  VkDevice device;
  VkPhysicalDevice physical;
  private VkQueue queue;
  private VkCommandBuffer cmd;
  private long pool, fence;
  private final Thread owner = Thread.currentThread();
  public final String name;

  public OffscreenContext() {
    VulkanRuntime.configure();
    String selected = "";
    try (MemoryStack s = MemoryStack.stackPush()) {
      var app =
          VkApplicationInfo.calloc(s)
              .sType$Default()
              .pApplicationName(s.UTF8("PZ Vulkan tiles"))
              .apiVersion(VK_API_VERSION_1_0);
      var ici = VkInstanceCreateInfo.calloc(s).sType$Default().pApplicationInfo(app);
      var ptr = s.mallocPointer(1);
      VulkanRuntime.instanceInfo(ici, s);
      check(vkCreateInstance(ici, null, ptr), "tile instance");
      instance = new VkInstance(ptr.get(0), ici);
      var count = s.ints(0);
      check(vkEnumeratePhysicalDevices(instance, count, null), "tile devices");
      var devices = s.mallocPointer(count.get(0));
      check(vkEnumeratePhysicalDevices(instance, count, devices), "tile devices");
      physical = null;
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
      VulkanRuntime.deviceInfo(ci, physical, s);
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
    } catch (Throwable e) {
      close();
      throw e;
    }
    name = selected;
  }

  private void owner() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("Tile device thread changed");
  }

  public void execute(java.util.function.Consumer<VkCommandBuffer> record) {
    owner();
    check(vkWaitForFences(device, fence, true, 5_000_000_000L), "offscreen reuse fence");
    try (MemoryStack s = MemoryStack.stackPush()) {
      check(vkResetCommandBuffer(cmd, 0), "tile reset");
      check(
          vkBeginCommandBuffer(
              cmd,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "tile begin");
      record.accept(cmd);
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
  }

  public void close() {
    owner();
    if (device != null) {
      vkDeviceWaitIdle(device);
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
