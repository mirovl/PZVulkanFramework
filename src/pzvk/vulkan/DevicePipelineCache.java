// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.util.HexFormat;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/**
 * Per-device VkPipelineCache persisted under ~/Zomboid/cache/PZVulkanFramework/pso-vN. Steam-like:
 * first session builds PSOs; later sessions load the blob and skip driver JIT stalls.
 */
final class DevicePipelineCache implements AutoCloseable {
  static final String VERSION = "1";
  final VkDevice device;
  final Path file;
  long cache;
  long loadedBytes;

  DevicePipelineCache(VkDevice device, VkPhysicalDevice physical) {
    this.device = device;
    String id;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var props = VkPhysicalDeviceProperties.calloc(s);
      vkGetPhysicalDeviceProperties(physical, props);
      byte[] uuid = new byte[16];
      props.pipelineCacheUUID().get(uuid);
      id =
          HexFormat.of().formatHex(uuid)
              + "-"
              + Integer.toHexString(props.vendorID())
              + "-"
              + Integer.toHexString(props.deviceID());
    }
    Path dir =
        Path.of(
            System.getProperty("user.home"),
            "Zomboid",
            "cache",
            "PZVulkanFramework",
            "pso-v" + VERSION);
    file = dir.resolve(id + ".bin");
    byte[] initial = null;
    try {
      Files.createDirectories(dir);
      if (Files.isRegularFile(file)) {
        initial = Files.readAllBytes(file);
        if (initial.length > 32L * 1024 * 1024) initial = null;
      }
    } catch (IOException e) {
      System.out.println("[PZVulkanFramework] PSO cache read skipped: " + e.getMessage());
    }
    try (MemoryStack s = MemoryStack.stackPush()) {
      var info = VkPipelineCacheCreateInfo.calloc(s).sType$Default();
      ByteBuffer data = null;
      if (initial != null && initial.length > 0) {
        data = MemoryUtil.memAlloc(initial.length);
        data.put(initial).flip();
        info.pInitialData(data);
        loadedBytes = initial.length;
      }
      var out = s.mallocLong(1);
      try {
        check(vkCreatePipelineCache(device, info, null, out), "pipeline cache");
        cache = out.get(0);
      } finally {
        if (data != null) MemoryUtil.memFree(data);
      }
    }
    if (loadedBytes > 0)
      System.out.println(
          "[PZVulkanFramework] PSO cache loaded " + loadedBytes + " B from " + file.getFileName());
  }

  long handle() {
    return cache;
  }

  synchronized void save() {
    if (device == null || cache == 0) return;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var size = s.pointers(0);
      check(vkGetPipelineCacheData(device, cache, size, null), "pipeline cache size");
      long bytes = size.get(0);
      if (bytes <= 0 || bytes > 32L * 1024 * 1024) return;
      ByteBuffer data = MemoryUtil.memAlloc((int) bytes);
      try {
        size.put(0, bytes);
        check(vkGetPipelineCacheData(device, cache, size, data), "pipeline cache data");
        byte[] raw = new byte[data.remaining()];
        data.get(raw);
        Files.createDirectories(file.getParent());
        Path tmp = Files.createTempFile(file.getParent(), "pso-", ".tmp");
        Files.write(tmp, raw);
        try {
          Files.move(
              tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
          Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        }
      } finally {
        MemoryUtil.memFree(data);
      }
    } catch (Exception e) {
      System.out.println("[PZVulkanFramework] PSO cache save skipped: " + e.getMessage());
    }
  }

  public void close() {
    save();
    if (cache != 0) {
      vkDestroyPipelineCache(device, cache, null);
      cache = 0;
    }
  }
}
