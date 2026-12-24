// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.FoundationFrame.*;

import java.lang.reflect.Field;
import java.util.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;

/**
 * Exact original packed RGBA mip generations. Pixels travel only GL -> shared PBO -> Vulkan. The
 * caller is limited to the new special-sprite families; no global source fallback changes.
 */
final class WorldMipAtlas {
  static final long BUDGET = 128L * 1024 * 1024, MAX_SOURCE = 32L * 1024 * 1024;
  // Share the Foundation owner's fixed budget with appearance sources/targets and
  // other world consumers. The hard cache cap remains128MiB; normal residency,
  // including the external transfer allocation, uses at most one third of the
  // Foundation limit, and new imports leave another third for later consumers.
  static final long RESIDENT_TARGET = Math.min(BUDGET, FoundationDevice.MEMORY_LIMIT / 3);
  static final long OTHER_OWNER_RESERVE = FoundationDevice.MEMORY_LIMIT / 3;
  static final int LIMIT = 32;

  record Layout(int width, int height, int levels, long bytes, long[] offsets) {}

  record Stamp(int id, int width, int height, int levels, long revision, String path) {}

  static long sequence,
      hits,
      imports,
      importedBytes,
      evictions,
      revisionMisses,
      peakBytes,
      pressureEvictions,
      sharedRetirements;
  private static Field revisionsField;
  private static Bank bank;

  private WorldMipAtlas() {}

  static Layout layout(int width, int height, int levels) {
    if (width < 1
        || height < 1
        || (width & (width - 1)) != 0
        || (height & (height - 1)) != 0
        || (long) width * height > 4194304
        || levels < 2
        || levels > 32 - Integer.numberOfLeadingZeros(Math.max(width, height)))
      throw new IllegalArgumentException("Packed mip shape");
    long[] offsets = new long[levels];
    long bytes = 0;
    int w = width, h = height;
    for (int level = 0; level < levels; level++) {
      offsets[level] = bytes;
      bytes = Math.addExact(bytes, Math.multiplyExact((long) w * h, 4));
      w = Math.max(1, w / 2);
      h = Math.max(1, h / 2);
    }
    if (bytes > MAX_SOURCE) throw new IllegalArgumentException("Packed mip source budget");
    return new Layout(width, height, levels, bytes, offsets);
  }

  @SuppressWarnings("unchecked")
  static long revision(TextureID id) {
    try {
      if (revisionsField == null) {
        revisionsField = PzUiAdapter.class.getDeclaredField("revisions");
        revisionsField.setAccessible(true);
      }
      var revisions = (Map<TextureID, Long>) revisionsField.get(null);
      if (revisions == null) throw new IllegalArgumentException("Packed mip revisions unavailable");
      synchronized (revisions) {
        return revisions.getOrDefault(id, 0L);
      }
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Packed mip revision API changed", e);
    }
  }

  static String path(TextureID id) {
    if (id == null) return null;
    var path = id.getPath();
    String value = path == null ? null : path.getPath();
    if (value == null) value = id.getPathFileName();
    return value;
  }

  static Stamp stamp(TextureID id, NativeModelTexture shape) {
    String path = path(id);
    if (path == null || !path.startsWith("@pack@/") || shape == null || shape.levels() <= 1)
      return null;
    if (id.getID() <= 0
        || id.getID() != shape.id()
        || !id.isReady()
        || shape.array()
        || shape.layers() != 1)
      throw new IllegalArgumentException("Packed mip source identity/readiness");
    layout(shape.width(), shape.height(), shape.levels());
    return new Stamp(shape.id(), shape.width(), shape.height(), shape.levels(), revision(id), path);
  }

  /** Metadata-only eligibility; does not start a device, bind GL, upload, or mutate the cache. */
  static boolean known(TextureID id, NativeModelTexture shape) {
    try {
      return stamp(id, shape) != null;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** Metadata-only current immutable ownership, suitable for native-oracle provenance checks. */
  static boolean ready(TextureID id, NativeModelTexture shape) {
    if (bank == null || bank.closed || bank.failed || bank.device != LiveActorMaterials.gpu)
      return false;
    try {
      Stamp stamp = stamp(id, shape);
      Entry entry = bank.entries.get(id);
      return stamp != null
          && entry != null
          && entry.ready
          && entry.stamp.equals(stamp)
          && entry.image.color != null
          && bank.device.resources.get(entry.image.ref().key()) == entry.image;
    } catch (IllegalArgumentException e) {
      return false;
    }
  }

  /** No request, GL operation or access-order mutation. */
  static ActorSceneImage readyImage(TextureID id, NativeModelTexture shape) {
    return ready(id, shape) ? view(bank.entries.get(id), shape) : null;
  }

  /**
   * Ready-only admission. No device start, bank creation, poll, import, copy, eviction or source
   * read. Ownership remains with the original Foundation bank; its existing pre-retirement world
   * boundaries remain mandatory.
   */
  static ActorSceneImage reuseReady(
      TextureID id, NativeModelTexture shape, ModelInterop expectedHost) {
    if (!WorldAtlas.readyMipReuseEnabled()) return null;
    Bank captured = bank;
    if (!reuseOwner(captured, expectedHost)) return null;
    Stamp wanted;
    try {
      wanted = stamp(id, shape);
    } catch (IllegalArgumentException unsupported) {
      return null;
    }
    if (wanted == null) return null;
    Entry entry = captured.entries.get(id);
    if (!reuseEntry(captured, id, entry, wanted)) return null;
    var color = entry.image.color;
    long image = color.image, memory = color.memory, view = color.view;
    // Never substitute a revision-only hit for the original warm validation.
    // Unsupported storage throws before callers can enqueue a duplicate import.
    validateSource(wanted);
    if (bank != captured
        || !reuseOwner(captured, expectedHost)
        || !reuseEntry(captured, id, entry, wanted)
        || entry.image.color != color
        || color.image != image
        || color.memory != memory
        || color.view != view
        || !wanted.equals(stamp(id, shape))) return null;
    var result = view(entry, shape);
    result.valid();
    entry.lastUse = ++captured.clock;
    hits++;
    return result;
  }

  private static boolean reuseOwner(Bank captured, ModelInterop expectedHost) {
    if (captured == null
        || captured.closed
        || captured.failed
        || expectedHost == null
        || captured.host != expectedHost
        || captured.host != LiveActorMaterials.host
        || captured.device != LiveActorMaterials.gpu
        || Thread.currentThread() != captured.owner
        || Thread.currentThread() != expectedHost.owner
        || expectedHost.device == null
        || expectedHost.queue == null
        || captured.device.device == null
        || captured.device.queue == null
        || captured.device.device.address() != expectedHost.device.address()
        || captured.device.queue.address() != expectedHost.queue.address()
        || captured.device.family != expectedHost.family) return false;
    return captured.glContext != 0
        && captured.glContext == org.lwjgl.glfw.GLFW.glfwGetCurrentContext()
        && captured.capabilities == org.lwjgl.opengl.GL.getCapabilities();
  }

  private static boolean reuseEntry(Bank captured, TextureID id, Entry entry, Stamp wanted) {
    return entry != null
        && entry.ready
        && captured.entries.get(id) == entry
        && entry.stamp.equals(wanted)
        && entry.image.d == captured.device
        && entry.image.color != null
        && entry.image.color.d == captured.device
        && entry.image.color.image != 0
        && entry.image.color.memory != 0
        && entry.image.color.view != 0
        && entry.image.color.w == wanted.width()
        && entry.image.color.h == wanted.height()
        && entry.image.color.levels == wanted.levels()
        && captured.device.resources.get(entry.image.ref().key()) == entry.image;
  }

  /** Flush queued world users before retiring the redundant fallback generation. */
  static void retireShared(TextureID id, NativeModelTexture shape) {
    if (!redundantShared(id, shape)) return;
    ActorBatchSession.boundary("shared original mip generation");
    if (ActorBatchSession.busy || OwnedWorldSession.busy)
      throw new IllegalArgumentException("Shared mip retirement while world busy");
    if (!redundantShared(id, shape)) return;
    bank.remove(id, bank.entries.get(id));
    sharedRetirements++;
  }

  private static boolean redundantShared(TextureID id, NativeModelTexture shape) {
    if (bank == null || shape == null || shape.array() || shape.layers() != 1) return false;
    var entry = bank.entries.get(id);
    if (entry == null
        || entry.stamp.id() != shape.id()
        || entry.stamp.width() != shape.width()
        || entry.stamp.height() != shape.height()) return false;
    // A sampler may request a smaller LOD range. Retire only when the shared
    // generation covers the entire older fallback, not merely this draw.
    var full =
        new NativeModelTexture(
            shape.id(),
            shape.width(),
            shape.height(),
            entry.stamp.levels(),
            shape.minLinear(),
            shape.magLinear(),
            shape.mipLinear(),
            shape.repeat(),
            1,
            false);
    return ready(id, full) && WorldAtlas.readyShared(id, full) != null;
  }

  static ActorSceneImage image(TextureID id, NativeModelTexture shape) {
    Stamp stamp = stamp(id, shape);
    if (stamp == null) return null;
    LiveActorMaterials.start();
    var device = LiveActorMaterials.gpu;
    var host = LiveActorMaterials.host;
    device.owner();
    if (host == null
        || host.device == null
        || host.queue == null
        || device.device == null
        || device.queue == null
        || host.device.address() != device.device.address()
        || host.queue.address() != device.queue.address()
        || host.family != device.family)
      throw new IllegalArgumentException("Foreign packed mip device/queue");
    if (bank != null && bank.closed) bank = null;
    if (bank != null && (bank.device != device || bank.host != host))
      throw new IllegalArgumentException("Packed mip device owner changed before cache close");
    if (bank == null) {
      bank = new Bank(host, device);
      Bank registered = bank;
      device.afterIdle(registered::closeAfterDeviceIdle);
    }
    if (bank.failed) throw new IllegalStateException("Packed mip importer faulted");
    bank.device.owner();
    validateSource(stamp);
    Entry found = bank.entries.get(id);
    if (found != null
        && found.ready
        && found.stamp.equals(stamp)
        && device.resources.get(found.image.ref().key()) == found.image
        && found.image.color != null) {
      found.lastUse = ++bank.clock;
      hits++;
      return view(found, shape);
    }
    ActorBatchSession.boundary("packed mip generation");
    if (ActorBatchSession.busy || OwnedWorldSession.busy)
      throw new IllegalArgumentException("Packed mip source while world busy");
    if (found != null) {
      bank.remove(id, found);
      revisionMisses++;
    }
    Layout layout = layout(stamp.width, stamp.height, stamp.levels);
    long imageNeed = imageRequirements(device, layout), transferNeed = bank.transferBytes();
    if (bank.transfer == null || bank.transfer.capacity < layout.bytes)
      transferNeed = transferRequirements(host, layout.bytes);
    if (imageNeed > MAX_SOURCE + 65536 || imageNeed + transferNeed > RESIDENT_TARGET)
      throw new IllegalArgumentException("Packed mip allocation budget");
    // This is the already-flushed admission boundary, before any Foundation
    // transaction snapshots its resource map. Never evict during allocate().
    while (!bank.entries.isEmpty()
        && (bank.entries.size() >= LIMIT
            || bank.bytes + imageNeed + transferNeed > RESIDENT_TARGET
            || imageNeed
                > FoundationDevice.MEMORY_LIMIT - OTHER_OWNER_RESERVE - device.allocated)) {
      boolean pressured =
          imageNeed > FoundationDevice.MEMORY_LIMIT - OTHER_OWNER_RESERVE - device.allocated;
      bank.evict();
      if (pressured) pressureEvictions++;
    }
    if (bank.bytes + imageNeed + transferNeed > RESIDENT_TARGET
        || imageNeed > FoundationDevice.MEMORY_LIMIT - OTHER_OWNER_RESERVE - device.allocated)
      throw new IllegalArgumentException("Packed mip residency budget");
    bank.ensureTransfer(layout.bytes, transferNeed);
    Mips owner = null;
    try {
      owner =
          new Mips(device, new Ref(Kind.TEXTURE, "world-packed-mips-" + (++sequence), 1), layout);
      if (owner.color.bytes > imageNeed
          || bank.bytes + owner.color.bytes + bank.transferBytes() > RESIDENT_TARGET)
        throw new IllegalStateException("Packed mip allocation requirements changed");
      device.resources.put(owner.ref().key(), owner);
      Entry entry = new Entry(stamp, owner, ++bank.clock);
      bank.entries.put(id, entry);
      bank.bytes += owner.color.bytes;
      peakBytes = Math.max(peakBytes, bank.bytes + bank.transferBytes());
      bank.capture(stamp, layout, owner);
      if (!stamp.equals(stamp(id, shape)))
        throw new IllegalStateException("Packed mip source changed during import");
      entry.ready = true;
      imports++;
      importedBytes += layout.bytes;
      return view(entry, shape);
    } catch (Throwable error) {
      // An uncertain submitted transfer retains its image/transfer until device idle.
      // Never free an image while a failed or timed-out command could still use it.
      bank.failed = true;
      if (owner != null && device.resources.get(owner.ref().key()) != owner && owner.color != null)
        owner.close();
      throw new IllegalStateException("Packed mip import failed before draw admission", error);
    }
  }

  private static ActorSceneImage view(Entry entry, NativeModelTexture shape) {
    var view =
        new ActorSceneImage(
            entry.image,
            shape.magLinear(),
            shape.repeat(),
            shape.minLinear(),
            shape.mipLinear(),
            shape.levels(),
            entry.stamp);
    view.valid();
    return view;
  }

  private static final class Entry {
    final Stamp stamp;
    final Mips image;
    long lastUse;
    boolean ready;

    Entry(Stamp stamp, Mips image, long lastUse) {
      this.stamp = stamp;
      this.image = image;
      this.lastUse = lastUse;
    }
  }

  /** Resource map ownership gives ordinary SceneFrame/ActorSceneImage lifetime validation. */
  private static final class Mips extends FoundationResources.Sampled {
    Mips(FoundationDevice device, Ref ref, Layout layout) {
      super(device, ref);
      color =
          new FoundationResources.Image(
              device,
              layout.width,
              layout.height,
              layout.levels,
              VK_FORMAT_R8G8B8A8_UNORM,
              VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
              VK_IMAGE_ASPECT_COLOR_BIT);
    }

    void upload(VkCommandBuffer command, FoundationResources.Buffer staging) {
      throw new IllegalStateException("Packed mips are imported by the shared GPU buffer");
    }
  }

  private static final class Binding implements AutoCloseable {
    final int active = glGetInteger(GL_ACTIVE_TEXTURE),
        binding,
        pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING),
        cached = Texture.lastTextureID;

    Binding(int texture) {
      glActiveTexture(GL_TEXTURE0);
      binding = glGetInteger(GL_TEXTURE_BINDING_2D);
      glPushClientAttrib(GL_CLIENT_PIXEL_STORE_BIT);
      glBindTexture(GL_TEXTURE_2D, texture);
    }

    public void close() {
      glPopClientAttrib();
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
      glBindTexture(GL_TEXTURE_2D, binding);
      Texture.lastTextureID = cached;
      glActiveTexture(active);
    }
  }

  private static void validateSource(Stamp stamp) {
    try (var binding = new Binding(stamp.id)) {
      if (!glIsTexture(stamp.id)
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R) != GL_RED
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G) != GL_GREEN
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_B) != GL_BLUE
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_A) != GL_ALPHA)
        throw new IllegalArgumentException("Packed mip source swizzle");
      for (int level = 0; level < stamp.levels; level++) {
        int format = glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_INTERNAL_FORMAT);
        if (glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_WIDTH)
                != Math.max(1, stamp.width >> level)
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_HEIGHT)
                != Math.max(1, stamp.height >> level)
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_COMPRESSED) != GL_FALSE
            || (format != GL_RGBA8 && format != GL_RGBA)
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_RED_SIZE) != 8
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_GREEN_SIZE) != 8
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_BLUE_SIZE) != 8
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_ALPHA_SIZE) != 8)
          throw new IllegalArgumentException("Packed mip RGBA8 level contract");
      }
    }
  }

  private static long imageRequirements(FoundationDevice device, Layout layout) {
    long image = 0;
    try (var stack = MemoryStack.stackPush()) {
      var info =
          VkImageCreateInfo.calloc(stack)
              .sType$Default()
              .imageType(VK_IMAGE_TYPE_2D)
              .format(VK_FORMAT_R8G8B8A8_UNORM)
              .mipLevels(layout.levels)
              .arrayLayers(1)
              .samples(VK_SAMPLE_COUNT_1_BIT)
              .tiling(VK_IMAGE_TILING_OPTIMAL)
              .usage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
              .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
              .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
      info.extent().set(layout.width, layout.height, 1);
      var out = stack.mallocLong(1);
      FoundationDevice.check(
          vkCreateImage(device.device, info, null, out), "packed mip requirements image");
      image = out.get(0);
      var requirements = VkMemoryRequirements.calloc(stack);
      vkGetImageMemoryRequirements(device.device, image, requirements);
      return requirements.size();
    } finally {
      if (image != 0) vkDestroyImage(device.device, image, null);
    }
  }

  private static long transferRequirements(ModelInterop host, long capacity) {
    long buffer = 0;
    try (var stack = MemoryStack.stackPush()) {
      var external =
          VkExternalMemoryBufferCreateInfo.calloc(stack)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
      var info =
          VkBufferCreateInfo.calloc(stack)
              .sType$Default()
              .pNext(external)
              .size(capacity)
              .usage(VK_BUFFER_USAGE_TRANSFER_SRC_BIT | VK_BUFFER_USAGE_TRANSFER_DST_BIT)
              .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
      var out = stack.mallocLong(1);
      FoundationDevice.check(
          vkCreateBuffer(host.device, info, null, out), "packed mip requirements buffer");
      buffer = out.get(0);
      var requirements = VkMemoryRequirements.calloc(stack);
      vkGetBufferMemoryRequirements(host.device, buffer, requirements);
      return requirements.size();
    } finally {
      if (buffer != 0) vkDestroyBuffer(host.device, buffer, null);
    }
  }

  private static final class Bank {
    final ModelInterop host;
    final FoundationDevice device;
    final Map<TextureID, Entry> entries = new IdentityHashMap<>();
    final Thread owner;
    final long glContext;
    final Object capabilities;
    ChunkTransfer transfer;
    long bytes, clock;
    boolean failed, closed;

    Bank(ModelInterop host, FoundationDevice device) {
      this.host = host;
      this.device = device;
      owner = Thread.currentThread();
      glContext = org.lwjgl.glfw.GLFW.glfwGetCurrentContext();
      capabilities = org.lwjgl.opengl.GL.getCapabilities();
    }

    long transferBytes() {
      return transfer == null ? 0 : transfer.allocated;
    }

    void waitTransfer() {
      if (transfer != null)
        FoundationDevice.check(
            vkWaitForFences(host.device, transfer.fence, true, 2_000_000_000L),
            "packed mip transfer fence");
    }

    void ensureTransfer(long capacity, long reserved) {
      if (transfer != null && transfer.capacity >= capacity) return;
      waitTransfer();
      if (transfer != null) {
        transfer.close();
        transfer = null;
      }
      transfer = new ChunkTransfer(host, capacity);
      if (transfer.allocated > reserved || bytes + transfer.allocated > RESIDENT_TARGET)
        throw new IllegalStateException("Packed mip transfer allocation changed");
      waitTransfer();
    }

    void capture(Stamp stamp, Layout layout, Mips destination) {
      waitTransfer();
      try (var binding = new Binding(stamp.id)) {
        transfer.beginGl();
        glBindBuffer(GL_PIXEL_PACK_BUFFER, transfer.glBuffer);
        glPixelStorei(GL_PACK_ALIGNMENT, 1);
        glPixelStorei(GL_PACK_ROW_LENGTH, 0);
        glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
        glPixelStorei(GL_PACK_SKIP_ROWS, 0);
        glPixelStorei(GL_PACK_SWAP_BYTES, 0);
        glPixelStorei(GL_PACK_LSB_FIRST, 0);
        for (int level = 0; level < layout.levels; level++)
          glGetTexImage(GL_TEXTURE_2D, level, GL_RGBA, GL_UNSIGNED_BYTE, layout.offsets[level]);
        transfer.endGl();
        SharedModelTarget.checkGl("packed original mip GPU pack");
        VkCommandBuffer command = transfer.begin();
        try (var stack = MemoryStack.stackPush()) {
          FoundationResources.imageBarrier(
              command,
              stack,
              destination.color,
              VK_IMAGE_LAYOUT_UNDEFINED,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              0,
              VK_ACCESS_TRANSFER_WRITE_BIT,
              VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
              VK_PIPELINE_STAGE_TRANSFER_BIT);
          var copies = VkBufferImageCopy.calloc(layout.levels, stack);
          for (int level = 0; level < layout.levels; level++) {
            var copy = copies.get(level).bufferOffset(layout.offsets[level]);
            copy.imageSubresource()
                .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
                .mipLevel(level)
                .layerCount(1);
            copy.imageExtent()
                .set(Math.max(1, layout.width >> level), Math.max(1, layout.height >> level), 1);
          }
          vkCmdCopyBufferToImage(
              command,
              transfer.buffer,
              destination.color.image,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              copies);
          FoundationResources.imageBarrier(
              command,
              stack,
              destination.color,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
              VK_ACCESS_TRANSFER_WRITE_BIT,
              VK_ACCESS_SHADER_READ_BIT,
              VK_PIPELINE_STAGE_TRANSFER_BIT,
              VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
        }
        transfer.submit();
        waitTransfer();
      }
    }

    void remove(TextureID id, Entry entry) {
      entries.remove(id);
      if (entry.image.color != null) bytes -= entry.image.color.bytes;
      device.resources.remove(entry.image.ref().key(), entry.image);
      entry.image.close();
    }

    void evict() {
      var victim =
          entries.entrySet().stream()
              .min(Comparator.comparingLong(e -> e.getValue().lastUse))
              .orElseThrow();
      remove(victim.getKey(), victim.getValue());
      evictions++;
    }

    void closeIdle() {
      closeCompleted(false);
    }

    /**
     * Only FoundationDevice.afterIdle (after successful vkDeviceWaitIdle), or the explicit
     * failed-import shutdown below, may supply this idle proof.
     */
    void closeAfterDeviceIdle() {
      closeCompleted(true);
    }

    private void closeCompleted(boolean deviceIdleProven) {
      if (closed) return;
      if (transfer != null) {
        if (deviceIdleProven) transfer.submitted = false;
        else waitTransfer();
        // Keep orphanGl intact: ChunkTransfer.close performs glFinish if a
        // failed submit left GL ownership outstanding. Only the obsolete
        // Vulkan fence is bypassed after genuine device-idle completion.
        transfer.close();
        transfer = null;
      }
      for (var entry : new ArrayList<>(entries.entrySet()))
        remove(entry.getKey(), entry.getValue());
      bytes = 0;
      closed = true;
    }
  }

  static String stats() {
    return "packedMipImports="
        + imports
        + " packedMipHits="
        + hits
        + " packedMipImportedBytes="
        + importedBytes
        + " packedMipBytes="
        + (bank == null ? 0 : bank.bytes + bank.transferBytes())
        + " packedMipPeakBytes="
        + peakBytes
        + " packedMipEntries="
        + (bank == null ? 0 : bank.entries.size())
        + " packedMipEvictions="
        + evictions
        + " packedMipRevisions="
        + revisionMisses
        + " packedMipResidentTarget="
        + RESIDENT_TARGET
        + " packedMipOtherOwnerReserve="
        + OTHER_OWNER_RESERVE
        + " packedMipPressureEvictions="
        + pressureEvictions
        + " packedMipSharedRetirements="
        + sharedRetirements;
  }

  static void close() {
    if (bank == null) return;
    ActorBatchSession.boundary("packed mip close");
    if (ActorBatchSession.busy || OwnedWorldSession.busy)
      throw new IllegalStateException("Packed mip close while world busy");
    if (bank.failed) {
      FoundationDevice.check(
          vkDeviceWaitIdle(bank.device.device), "packed mip failed-import shutdown idle");
      bank.closeAfterDeviceIdle();
    } else bank.closeIdle();
    bank = null;
  }
}
