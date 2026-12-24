// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.file.*;

final class CachePolicy {
  static long chunkBytes(long deviceLocal, int selection) {
    long mib = 1024L * 1024;
    return switch (selection) {
      case 2 -> 128 * mib;
      case 3 -> 256 * mib;
      case 4 -> 512 * mib;
      default -> Math.max(64 * mib, Math.min(512 * mib, deviceLocal / 64 / mib * mib));
    };
  }

  static long modelBudget(ModelInterop context, long requested, boolean shared) {
    long mib = 1024L * 1024;
    if (!shared || requested != 128 * mib) return requested;
    long local = 0;
    try (var stack = org.lwjgl.system.MemoryStack.stackPush()) {
      var memory = org.lwjgl.vulkan.VkPhysicalDeviceMemoryProperties.calloc(stack);
      org.lwjgl.vulkan.VK10.vkGetPhysicalDeviceMemoryProperties(context.physical, memory);
      for (int i = 0; i < memory.memoryHeapCount(); i++)
        if ((memory.memoryHeaps(i).flags() & org.lwjgl.vulkan.VK10.VK_MEMORY_HEAP_DEVICE_LOCAL_BIT)
            != 0) local = Math.max(local, memory.memoryHeaps(i).size());
    }
    long budget =
        Math.max(128 * mib, chunkBytes(local, selection("modelCache", "pz.vulkan.modelCacheMiB")));
    MenuBridge.log("Model cache budget MiB=" + (budget / mib));
    return budget;
  }

  private static final boolean FIRST_FIT = Boolean.getBoolean("pz.vulkan.modelFirstFit");
  private static long requests, reuses, logicalPixels, allocatedPixels, oversized, fencePolls;

  static String modelSelectionStats() {
    return "targetRequests="
        + requests
        + " targetReuses="
        + reuses
        + " logicalPixels="
        + logicalPixels
        + " allocatedPixels="
        + allocatedPixels
        + " oversized="
        + oversized
        + " fencePolls="
        + fencePolls
        + " selection="
        + (FIRST_FIT ? "first" : "smallest");
  }

  static ModelInterop.Slot acquire(
      ModelInterop context,
      int w,
      int h,
      int depth,
      int tw,
      int th,
      int levels,
      NativeModelTexture[] extra) {
    if (context.owner != Thread.currentThread())
      throw new IllegalStateException("model context thread");
    ModelInterop.Slot empty = null, best = null;
    long bestArea = Long.MAX_VALUE;
    for (var slot : context.slots) {
      var candidate = slot.target;
      // Pure CPU rejection precedes driver access. An incompatible or worse fitting
      // target cannot win selection; never wait for it or query its fence here.
      if (!FIRST_FIT && candidate != null) {
        if (!candidate.fits(w, h)
            || candidate.depthGlFormat != depth
            || candidate.texture.width != tw
            || candidate.texture.height != th
            || candidate.texture.levels != levels
            || !candidate.sameExtras(extra)) continue;
        long area = (long) candidate.allocW * candidate.allocH;
        if (best != null && (area > bestArea || area == bestArea && slot.lastUse <= best.lastUse))
          continue;
      }
      fencePolls++;
      int status = org.lwjgl.vulkan.VK10.vkGetFenceStatus(context.device, slot.fence);
      if (status == org.lwjgl.vulkan.VK10.VK_NOT_READY) continue;
      VulkanPresenter.check(status, "model fence poll");
      if (slot.target == null) {
        empty = slot;
        continue;
      }
      var t = slot.target;
      if (!t.fits(w, h)
          || t.depthGlFormat != depth
          || t.texture.width != tw
          || t.texture.height != th
          || t.texture.levels != levels
          || !t.sameExtras(extra)) continue;
      long area = (long) t.allocW * t.allocH;
      if (best == null || area < bestArea || (area == bestArea && slot.lastUse > best.lastUse)) {
        best = slot;
        bestArea = area;
      }
      if (FIRST_FIT) break;
    }
    requests++;
    if (best != null) {
      best.lastUse = ++context.clock;
      reuses++;
      logicalPixels += (long) w * h;
      allocatedPixels += bestArea;
      if (bestArea > 4L * w * h) oversized++;
      return best;
    }
    long estimate =
        (long) Math.max(1, SharedModelTarget.allocationExtent(w))
                * Math.max(1, SharedModelTarget.allocationExtent(h))
                * 20
            + (long) tw * th * (levels > 1 ? 6 : 4);
    for (var t : extra) estimate += t.bytes();
    if (estimate > context.targetBudget) {
      context.busy++;
      return null;
    }
    while (context.reservedBytes + estimate - (empty == null ? 0 : empty.reservation)
            > context.targetBudget
        || (empty == null && context.slots.size() >= context.slotLimit)) {
      ModelInterop.Slot victim = null;
      for (var slot : context.slots) {
        if (slot == empty
            || slot.target == null
            || org.lwjgl.vulkan.VK10.vkGetFenceStatus(context.device, slot.fence)
                != org.lwjgl.vulkan.VK10.VK_SUCCESS
            || !slot.target.consumptionFinished()) continue;
        if (victim == null || slot.lastUse < victim.lastUse) victim = slot;
      }
      if (victim == null) {
        context.busy++;
        return null;
      }
      context.slots.remove(victim);
      victim.close();
      context.retired++;
    }
    if (empty == null) {
      empty = context.new Slot();
      context.slots.add(empty);
    }
    context.reservedBytes += estimate - empty.reservation;
    empty.reservation = estimate;
    empty.lastUse = ++context.clock;
    return empty;
  }

  private static long targetAllocations;

  static void targetCreated(java.io.PrintStream stream, String message) {
    long count = ++targetAllocations;
    if (count <= 16 || count % 256 == 0) stream.println(message + " targetAllocations=" + count);
  }

  static int chunkSelection() {
    return selection("chunkCache", "pz.vulkan.chunkCacheMiB");
  }

  static int selection(String id, String property) {
    String override = System.getProperty(property);
    if (override != null)
      return switch (override) {
        case "128" -> 2;
        case "256" -> 3;
        case "512" -> 4;
        default -> 1;
      };
    try {
      Path path = Path.of(zombie.ZomboidFileSystem.instance.getCacheDir(), "Lua", "ModOptions.ini");
      if (Files.isRegularFile(path))
        for (String line : Files.readAllLines(path))
          if (line.startsWith("combobox|PZVKShaders|" + id + "|")) {
            int value = Integer.parseInt(line.substring(line.lastIndexOf('|') + 1));
            return value >= 1 && value <= 4 ? value : 1;
          }
    } catch (Exception e) {
      MenuBridge.log("Chunk cache option unavailable, using Auto: " + e);
    }
    return 1;
  }
}
