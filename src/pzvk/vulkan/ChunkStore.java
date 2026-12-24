// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.util.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Bounded private Vulkan color/depth residency, independent of command slots. A native partial/full
 * update invalidates the compatibility mirror immediately.
 */
final class ChunkStore implements AutoCloseable {
  static final long BUDGET = 128L * 1024 * 1024;
  static final int LIMIT = 32;
  final long budget;
  final int limit;
  final ModelInterop context;
  final Map<Object, Entry> entries = new IdentityHashMap<>();
  final boolean linearMipmaps;
  long bytes, clock, allocations, evictions, hits, invalidations;

  record Identity(
      Object chunk,
      Object levels,
      Object color,
      Object depth,
      int colorId,
      int depthId,
      int w,
      int h,
      boolean mipmaps) {
    boolean same(Identity b) {
      return b != null
          && chunk == b.chunk
          && levels == b.levels
          && color == b.color
          && depth == b.depth
          && colorId == b.colorId
          && depthId == b.depthId
          && w == b.w
          && h == b.h
          && mipmaps == b.mipmaps;
    }
  }

  ChunkStore(ModelInterop context) {
    this.context = context;
    try (var stack = MemoryStack.stackPush()) {
      var memory = VkPhysicalDeviceMemoryProperties.calloc(stack);
      vkGetPhysicalDeviceMemoryProperties(context.physical, memory);
      long local = 0;
      for (int i = 0; i < memory.memoryHeapCount(); i++)
        if ((memory.memoryHeaps(i).flags() & VK_MEMORY_HEAP_DEVICE_LOCAL_BIT) != 0)
          local = Math.max(local, memory.memoryHeaps(i).size());
      budget = CachePolicy.chunkBytes(local, CachePolicy.chunkSelection());
      limit = 128;
    }
    MenuBridge.log("Chunk cache budget MiB=" + (budget / 1048576) + " maxEntries=" + limit);
    try (var s = MemoryStack.stackPush()) {
      var p = VkFormatProperties.calloc(s);
      vkGetPhysicalDeviceFormatProperties(context.physical, VK_FORMAT_R8G8B8A8_UNORM, p);
      int flags =
          VK_FORMAT_FEATURE_BLIT_SRC_BIT
              | VK_FORMAT_FEATURE_BLIT_DST_BIT
              | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
      linearMipmaps = (p.optimalTilingFeatures() & flags) == flags;
    }
  }

  final class Entry implements AutoCloseable {
    final Object owner;
    final Identity identity;
    ChunkImages.Image color, depth;
    long framebuffer, lastUse;
    int refs, mixedModels;
    boolean valid;
    ChunkFingerprint fingerprint;

    Entry(Object owner, Identity identity, long renderPass) {
      this.owner = owner;
      this.identity = identity;
      try (MemoryStack s = MemoryStack.stackPush()) {
        color =
            new ChunkImages.Image(
                context,
                identity.w,
                identity.h,
                VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_ASPECT_COLOR_BIT,
                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                    | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                    | VK_IMAGE_USAGE_TRANSFER_DST_BIT
                    | VK_IMAGE_USAGE_SAMPLED_BIT,
                budget - bytes,
                identity.mipmaps
                    ? 32 - Integer.numberOfLeadingZeros(Math.max(identity.w, identity.h))
                    : 1);
        depth =
            new ChunkImages.Image(
                context,
                identity.w,
                identity.h,
                VK_FORMAT_D16_UNORM,
                VK_IMAGE_ASPECT_DEPTH_BIT,
                VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                    | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                    | VK_IMAGE_USAGE_SAMPLED_BIT,
                budget - bytes - color.bytes);
        var out = s.mallocLong(1);
        check(
            vkCreateFramebuffer(
                context.device,
                VkFramebufferCreateInfo.calloc(s)
                    .sType$Default()
                    .renderPass(renderPass)
                    .pAttachments(s.longs(color.view, depth.view))
                    .width(identity.w)
                    .height(identity.h)
                    .layers(1),
                null,
                out),
            "resident chunk framebuffer");
        framebuffer = out.get(0);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    long size() {
      return color.bytes + depth.bytes;
    }

    public void close() {
      if (framebuffer != 0) vkDestroyFramebuffer(context.device, framebuffer, null);
      if (color != null) color.close();
      if (depth != null) depth.close();
      framebuffer = 0;
    }
  }

  void invalidate(Object owner) {
    Entry e = entries.get(owner);
    if (e != null && e.valid) {
      e.valid = false;
      e.mixedModels = 0;
      e.fingerprint = null;
      invalidations++;
    }
  }

  boolean reuse(Object owner, Identity identity, ChunkFingerprint fingerprint) {
    Entry e = entries.get(owner);
    if (e == null
        || !e.valid
        || e.mixedModels != 0
        || !e.identity.same(identity)
        || !fingerprint.same(e.fingerprint)) return false;
    e.lastUse = ++clock;
    hits++;
    return true;
  }

  Entry acquire(Object owner, Identity identity, long renderPass) {
    if (identity.mipmaps && !linearMipmaps)
      throw new UnsupportedOperationException("resident mipmap format support");
    long estimate = 8L * identity.w * identity.h + 131072;
    if (estimate > budget) return null;
    Entry old = entries.get(owner);
    if (old != null) {
      if (old.refs != 0) return null;
      if (old.identity.same(identity)) {
        old.valid = false;
        old.mixedModels = 0;
        old.fingerprint = null;
        old.lastUse = ++clock;
        return old;
      }
      remove(old);
    }

    while (bytes + estimate > budget || entries.size() >= limit) {
      Entry victim = null;
      for (Entry e : entries.values())
        if (e.refs == 0 && (victim == null || e.lastUse < victim.lastUse)) victim = e;
      if (victim == null) return null;
      remove(victim);
      evictions++;
    }
    Entry entry = new Entry(owner, identity, renderPass);
    entries.put(owner, entry);
    bytes += entry.size();
    allocations++;
    entry.lastUse = ++clock;
    return entry;
  }

  private void remove(Entry e) {
    entries.remove(e.owner);
    bytes -= e.size();
    e.close();
  }

  public void close() {
    for (Entry e : entries.values()) e.close();
    entries.clear();
    bytes = 0;
  }
}
