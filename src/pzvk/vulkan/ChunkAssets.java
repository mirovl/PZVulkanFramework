// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.util.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import zombie.core.textures.TextureID;

/**
 * One immutable-generation atlas bank shared by all chunk command slots. The optional direct path
 * stages certified original loader bytes without GL pixel reads.
 */
final class ChunkAssets implements AutoCloseable {
  static final long BUDGET = 256L * 1024 * 1024,
      BATCH = 64L * 1024 * 1024,
      R8_BUDGET = 32L * 1024 * 1024;
  final ModelInterop context;
  final Map<Object, Asset> current = new IdentityHashMap<>();
  final Set<Asset> all = Collections.newSetFromMap(new IdentityHashMap<>());
  long layout, pool, bytes, importedBytes, allocations, hits, evictions, clock;
  long mipImports, mipImportedBytes, mipHits, mipPromotions, mipRejected, mipCancelled;
  long directUploads,
      directUploadedBytes,
      directSourceReadsAvoided,
      directBaseUploads,
      directMipUploads;
  long nonpackedUploads, nonpackedUploadedBytes, nonpackedSourceReadsAvoided;
  long r8Bytes, r8Uploads, r8UploadedBytes, r8Hits, r8Cancelled, r8Evictions;
  long nativeBlockedByR8,
      nativeBlockedByRgba,
      nativeColdOwnBatch,
      nativeColdCpuDeferred,
      nativeDemandRemembered,
      nativeDemandKept,
      nativeDemandRejected;
  long nativeDemandServed,
      nativeDemandStale,
      nativeDemandQueued,
      nativeDemandDeferred,
      nativeDemandReady,
      nativeDemandR8Yields;
  long nativeCpuPboBatches,
      nativeCpuPboQueuedSources,
      nativeCpuPboUploads,
      nativeCpuPboBytes,
      nativeCpuPboCancelled,
      nativeCpuPboUnknownSources;
  ChunkCpuTransfer cpuTransfer;
  boolean cpuMode;
  final Map<Asset, DirectAssetSources.Lease> directLeases = new IdentityHashMap<>();
  ChunkTransfer transfer;
  List<Import> pending;
  boolean cpuFirstPending;
  Asset white;
  boolean whiteInitialized, failed;

  record Stamp(int w, int h, boolean linear, boolean repeat, long revision, int glId) {
    static Stamp of(UiFrame.TextureSource s) {
      return new Stamp(
          s.width(),
          s.height(),
          s.linear(),
          s.repeat(),
          s.revision(),
          s instanceof PzUiAdapter.Source p ? p.texture.getID() : 0);
    }
  }

  record Import(Asset asset, PzUiAdapter.Source source, long offset) {}

  record DemandSource(TextureID owner, PzUiAdapter.Source source, Stamp stamp) {}

  /** One deferred native working set. No frame, vertices, pixels or byte lease. */
  record NativeDemand(List<DemandSource> sources, long bytes) {}

  NativeDemand nativeDemand;

  ChunkAssets(ModelInterop context) {
    this.context = context;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var binding =
          VkDescriptorSetLayoutBinding.calloc(1, s)
              .binding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(1)
              .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
      check(
          vkCreateDescriptorSetLayout(
              context.device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(binding),
              null,
              out),
          "chunk asset layout");
      layout = out.get(0);
      var size =
          VkDescriptorPoolSize.calloc(1, s)
              .type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(2048);
      check(
          vkCreateDescriptorPool(
              context.device,
              VkDescriptorPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                  .maxSets(2048)
                  .pPoolSizes(size),
              null,
              out),
          "chunk asset pool");
      pool = out.get(0);
      white = new Asset(null, new Stamp(1, 1, false, false, 0, 0));
      white.ready = true;
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  final class Asset implements AutoCloseable {
    final Object key;
    final Stamp stamp;
    final ChunkMipSource mipSource;
    final WorldMipAtlas.Stamp mipStamp;
    final long directEpoch;
    final boolean directRehydrated, directNonpacked;
    final long r8Version, nativeFallbackEpoch;
    final boolean nativeCompatibilityPbo, cpuFirstDeferred;
    final int format;
    ChunkImages.Image image;
    long sampler, set, lastUse;
    int refs;
    boolean ready, pending, counted;
    WorldSpriteDepth.R8Metadata r8Metadata;

    Asset(Object key, Stamp stamp) {
      this(key, stamp, null);
    }

    Asset(Object key, Stamp stamp, ChunkMipSource mipSource) {
      this(key, stamp, mipSource, 0);
    }

    Asset(Object key, Stamp stamp, ChunkMipSource mipSource, long directEpoch) {
      this(key, stamp, mipSource, directEpoch, false);
    }

    Asset(
        Object key,
        Stamp stamp,
        ChunkMipSource mipSource,
        long directEpoch,
        boolean directRehydrated) {
      this(key, stamp, mipSource, directEpoch, directRehydrated, false);
    }

    Asset(
        Object key,
        Stamp stamp,
        ChunkMipSource mipSource,
        long directEpoch,
        boolean directRehydrated,
        boolean directNonpacked) {
      this(key, stamp, mipSource, directEpoch, directRehydrated, directNonpacked, 0);
    }

    Asset(
        Object key,
        Stamp stamp,
        ChunkMipSource mipSource,
        long directEpoch,
        boolean directRehydrated,
        boolean directNonpacked,
        long r8Version) {
      this(
          key,
          stamp,
          mipSource,
          directEpoch,
          directRehydrated,
          directNonpacked,
          r8Version,
          0,
          false);
    }

    Asset(
        Object key,
        Stamp stamp,
        ChunkMipSource mipSource,
        long directEpoch,
        boolean directRehydrated,
        boolean directNonpacked,
        long r8Version,
        long nativeFallbackEpoch,
        boolean nativeCompatibilityPbo) {
      this(
          key,
          stamp,
          mipSource,
          directEpoch,
          directRehydrated,
          directNonpacked,
          r8Version,
          nativeFallbackEpoch,
          nativeCompatibilityPbo,
          false);
    }

    Asset(
        Object key,
        Stamp stamp,
        ChunkMipSource mipSource,
        long directEpoch,
        boolean directRehydrated,
        boolean directNonpacked,
        long r8Version,
        long nativeFallbackEpoch,
        boolean nativeCompatibilityPbo,
        boolean cpuFirstDeferred) {
      this.key = key;
      this.stamp = stamp;
      this.mipSource = mipSource;
      this.mipStamp = mipSource == null ? null : mipSource.generation;
      this.directEpoch = directEpoch;
      this.directRehydrated = directRehydrated;
      this.directNonpacked = directNonpacked;
      this.r8Version = r8Version;
      this.nativeFallbackEpoch = nativeFallbackEpoch;
      this.nativeCompatibilityPbo = nativeCompatibilityPbo;
      this.cpuFirstDeferred = cpuFirstDeferred;
      format = r8Version == 0 ? VK_FORMAT_R8G8B8A8_UNORM : VK_FORMAT_R8_UNORM;
      if (r8Version < 0
          || r8Version != 0
              && (!(key instanceof TextureID)
                  || mipSource != null
                  || directEpoch != 0
                  || directRehydrated
                  || directNonpacked))
        throw new IllegalArgumentException("Typed R8 asset provenance");
      if (nativeFallbackEpoch < 0
          || nativeFallbackEpoch != 0 && (!nativeCompatibilityPbo || !(key instanceof TextureID))
          || nativeCompatibilityPbo
              && (mipSource != null
                  || directEpoch != 0
                  || directRehydrated
                  || directNonpacked
                  || r8Version != 0))
        throw new IllegalArgumentException("Native PBO compatibility provenance");
      if (cpuFirstDeferred
          && (!(key instanceof TextureID)
              || directEpoch == 0
              || mipSource != null
              || directNonpacked
              || r8Version != 0
              || nativeCompatibilityPbo
              || nativeFallbackEpoch != 0))
        throw new IllegalArgumentException("CPU-first deferred source provenance");
      try (MemoryStack s = MemoryStack.stackPush()) {
        if (r8Version != 0) {
          r8Metadata =
              WorldSpriteDepth.pinR8((TextureID) key, r8Version, stamp.glId, stamp.w, stamp.h);
          if (r8Metadata == null)
            throw new IllegalArgumentException("Typed R8 asset source revised");
        }
        image =
            new ChunkImages.Image(
                context,
                stamp.w,
                stamp.h,
                format,
                VK_IMAGE_ASPECT_COLOR_BIT,
                VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                r8Version == 0 ? BUDGET - bytes : Math.min(BUDGET - bytes, R8_BUDGET - r8Bytes),
                mipSource == null ? 1 : mipSource.layout.levels());
        int filter = stamp.linear ? VK_FILTER_LINEAR : VK_FILTER_NEAREST,
            wrap =
                stamp.repeat
                    ? VK_SAMPLER_ADDRESS_MODE_REPEAT
                    : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        var out = s.mallocLong(1);
        check(
            vkCreateSampler(
                context.device,
                VkSamplerCreateInfo.calloc(s)
                    .sType$Default()
                    .magFilter(filter)
                    .minFilter(filter)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(wrap)
                    .addressModeV(wrap)
                    .addressModeW(wrap)
                    .maxLod(0),
                null,
                out),
            "chunk asset sampler");
        sampler = out.get(0);
        check(
            vkAllocateDescriptorSets(
                context.device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(pool)
                    .pSetLayouts(s.longs(layout)),
                out),
            "chunk asset descriptor");
        set = out.get(0);
        var info =
            VkDescriptorImageInfo.calloc(1, s)
                .sampler(sampler)
                .imageView(image.view)
                .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        vkUpdateDescriptorSets(
            context.device,
            VkWriteDescriptorSet.calloc(1, s)
                .sType$Default()
                .dstSet(set)
                .dstBinding(0)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1)
                .pImageInfo(info),
            null);
        all.add(this);
        bytes += image.bytes;
        if (r8Version != 0) r8Bytes += image.bytes;
        allocations++;
        counted = true;
        lastUse = ++clock;
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      try {
        if (counted) {
          bytes -= image.bytes;
          if (r8Version != 0) r8Bytes -= image.bytes;
          all.remove(this);
          counted = false;
        }
        if (set != 0) vkFreeDescriptorSets(context.device, pool, set);
        if (sampler != 0) vkDestroySampler(context.device, sampler, null);
        if (image != null) image.close();
        set = sampler = 0;
      } finally {
        if (r8Metadata != null) {
          var metadata = r8Metadata;
          r8Metadata = null;
          metadata.close();
        }
      }
    }

    boolean currentSource() {
      if (r8Version != 0)
        return key instanceof TextureID id
            && WorldSpriteDepth.currentR8(id, r8Version, stamp.glId, stamp.w, stamp.h);
      if (nativeFallbackEpoch != 0
          && (!(key instanceof TextureID id)
              || !DirectAssetSources.current(id, nativeFallbackEpoch))) return false;
      return directEpoch == 0
          || key instanceof TextureID id && DirectAssetSources.current(id, directEpoch);
    }
  }

  final class Lease implements AutoCloseable {
    final Map<Object, Asset> pinned = new IdentityHashMap<>();
    boolean closed;
    private final Map<TextureID, Asset> modelPins = new IdentityHashMap<>();

    Asset modelAsset(TextureID owner) {
      return modelPins.getOrDefault(owner, pinned.get(owner));
    }

    boolean owns(Asset asset) {
      return pinned.containsValue(asset) || modelPins.containsValue(asset);
    }

    void pinModel(TextureID owner, Asset asset) {
      if (closed
          || asset == null
          || current.get(owner) != asset
          || !asset.ready
          || !asset.currentSource())
        throw new IllegalArgumentException("Mixed chunk texture generation changed");
      if (pinned.get(owner) == asset || modelPins.get(owner) == asset) return;
      if (modelPins.putIfAbsent(owner, asset) != null)
        throw new IllegalArgumentException("Mixed chunk texture generation conflict");
      asset.refs++;
      asset.lastUse = ++clock;
    }

    Lease(TileFrame frame) {
      this(frame.textures);
    }

    private Lease(Map<Object, UiFrame.TextureSource> sources) {
      pinned.put(null, white);
      for (Object key : sources.keySet()) pinned.put(key, current.get(key));
      for (Asset a : pinned.values()) {
        a.refs++;
        a.lastUse = ++clock;
      }
    }

    long descriptor(Object key) {
      Asset a = pinned.get(key);
      if (a == null) throw new IllegalStateException("missing pinned atlas");
      return a.set;
    }

    public void close() {
      if (closed) return;
      closed = true;
      for (Asset a : pinned.values()) a.refs--;
      for (Asset a : modelPins.values()) a.refs--;
      modelPins.clear();
      collect();
    }
  }

  /** Pure current-generation capability. Never polls, binds GL, imports or changes LRU. */
  Asset readyMips(TextureID id, NativeModelTexture shape) {
    if (failed || id == null || shape == null) return null;
    Asset asset = current.get(id);
    if (asset == null
        || asset.r8Version != 0
        || !asset.ready
        || asset.pending
        || !asset.counted
        || asset.mipStamp == null
        || asset.image == null
        || asset.image.image == 0
        || asset.image.view == 0
        || asset.image.sampledView == 0
        || asset.image.sampledView == asset.image.view
        || asset.image.levels < shape.levels()
        || asset.image.context != context
        || !asset.currentSource()) return null;
    try {
      return ChunkMipSource.covers(id, shape, asset.mipStamp) ? asset : null;
    } catch (IllegalArgumentException e) {
      return null;
    }
  }

  /**
   * Asynchronous promotion into this same bounded source bank. A pending/budget miss returns null
   * and leaves the caller's original-source fallback available.
   */
  Asset requestMips(TextureID id, NativeModelTexture shape) {
    ChunkMipSource source = ChunkMipSource.of(id, shape);
    source.validate();
    Asset ready = readyMips(id, shape);
    if (ready != null) {
      ready.lastUse = ++clock;
      mipHits++;
      return ready;
    }
    poll();
    ready = readyMips(id, shape);
    if (ready != null) {
      ready.lastUse = ++clock;
      mipHits++;
      return ready;
    }
    if (pending != null || !transfersReady()) return null;
    // Source rejection occurs before external-buffer acquisition or any image submit.
    long need = source.imageRequirements(context);
    if (source.layout.bytes() > BATCH || need > BUDGET) {
      mipRejected++;
      return null;
    }
    Asset old = current.get(id);
    boolean retainDepth = FullFrameMode.enabled();
    long reclaimable = 0;
    int reclaimCount = 0;
    for (Asset asset : all)
      if (asset != white && asset.refs == 0 && !asset.pending) {
        reclaimable += asset.image.bytes;
        reclaimCount++;
      }
    if (need > BUDGET - (bytes - reclaimable) || all.size() - reclaimCount >= 2048) {
      mipRejected++;
      return null;
    }
    while (need > BUDGET - bytes || all.size() >= 2048) {
      Asset victim =
          old != null && old != white && old.counted && old.refs == 0 && !old.pending ? old : null;
      if (victim == null)
        for (Asset asset : all)
          if (asset != white
              && asset.refs == 0
              && !asset.pending
              && preferVictim(asset, victim, retainDepth)) victim = asset;
      if (victim == null) {
        mipRejected++;
        return null;
      }
      evict(victim, victim != old);
    }
    // A retired, pinned base generation is included in bytes until its lease/fence ends.
    DirectAssetSources.Lease direct;
    boolean deferred;
    synchronized (WorldSources.class) {
      direct = DirectAssetSources.acquire(id, source);
      deferred = direct == null && DirectAssetSources.defer(id);
    }
    // The native draw remains available while its certified CPU source is
    // restored asynchronously. Do not race it with a new GL source copy.
    if (deferred) return null;
    Asset asset;
    try {
      asset =
          new Asset(
              id,
              source.stamp,
              source,
              direct == null ? 0 : direct.epoch(),
              direct != null && direct.rehydrated());
    } catch (Throwable error) {
      if (direct != null) direct.close();
      throw error;
    }
    if (asset.image.bytes > need) {
      asset.close();
      if (direct != null) direct.close();
      mipRejected++;
      return null;
    }
    try {
      selectTransfer(direct != null, source.layout.bytes());
    } catch (Throwable error) {
      asset.close();
      if (direct != null) direct.close();
      throw error;
    }
    if (direct != null) directLeases.put(asset, direct);
    asset.pending = true;
    current.put(id, asset);
    pending = List.of(new Import(asset, null, 0));
    if (old != null && old.mipStamp == null) mipPromotions++;
    collect();
    enqueueIfReady();
    return null;
  }

  /** Typed DEPTH capability. No GL, allocation, polling, LRU touch or CPU byte lease. */
  Asset readyR8(TextureID id, NativeModelTexture shape) {
    if (failed
        || !WorldSpriteDepth.typedEnabled()
        || id == null
        || shape == null
        || shape.array()
        || shape.layers() != 1
        || shape.levels() != 1
        || id.getID() != shape.id()) return null;
    Asset asset = current.get(id);
    if (asset == null
        || asset.r8Version == 0
        || asset.format != VK_FORMAT_R8_UNORM
        || !asset.ready
        || asset.pending
        || !asset.counted
        || asset.image == null
        || asset.image.context != context
        || asset.image.image == 0
        || asset.image.view == 0
        || asset.image.levels != 1
        || asset.stamp.glId != shape.id()
        || asset.stamp.w != shape.width()
        || asset.stamp.h != shape.height()
        || !asset.currentSource()) return null;
    return asset;
  }

  /** Probe the same format/usage before evicting an existing generation. No memory is allocated. */
  private long r8Requirements(NativeModelTexture shape) {
    long image = 0;
    try (var stack = MemoryStack.stackPush()) {
      var properties = VkFormatProperties.calloc(stack);
      vkGetPhysicalDeviceFormatProperties(context.physical, VK_FORMAT_R8_UNORM, properties);
      int required =
          VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT | VK_FORMAT_FEATURE_SAMPLED_IMAGE_FILTER_LINEAR_BIT;
      if ((properties.optimalTilingFeatures() & required) != required)
        throw new UnsupportedOperationException("Typed R8 sampled/filter format unavailable");
      var out = stack.mallocLong(1);
      var info =
          VkImageCreateInfo.calloc(stack)
              .sType$Default()
              .imageType(VK_IMAGE_TYPE_2D)
              .format(VK_FORMAT_R8_UNORM)
              .mipLevels(1)
              .arrayLayers(1)
              .samples(VK_SAMPLE_COUNT_1_BIT)
              .tiling(VK_IMAGE_TILING_OPTIMAL)
              .usage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
              .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
              .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
      info.extent().set(shape.width(), shape.height(), 1);
      check(vkCreateImage(context.device, info, null, out), "typed R8 image requirements");
      image = out.get(0);
      var requirements = VkMemoryRequirements.calloc(stack);
      vkGetImageMemoryRequirements(context.device, image, requirements);
      long need = requirements.size();
      if (need < (long) shape.width() * shape.height() || need > R8_BUDGET)
        throw new UnsupportedOperationException("Typed R8 allocation budget");
      return need;
    } finally {
      if (image != 0) vkDestroyImage(context.device, image, null);
    }
  }

  /** Enqueue one exact byte-per-pixel source on the existing asynchronous CPU transfer. */
  Asset requestR8(TextureID id, NativeModelTexture shape) {
    if (!WorldSpriteDepth.typedEnabled()) return null;
    if (Thread.currentThread() != context.owner)
      throw new IllegalStateException("Typed R8 source owner thread");
    if (failed) throw new IllegalStateException("Chunk source importer faulted");
    poll();
    Asset ready = readyR8(id, shape);
    if (ready != null) {
      ready.lastUse = ++clock;
      r8Hits++;
      return ready;
    }
    if (pending != null || !transfersReady()) return null;
    if (serviceNativeDemand()) {
      nativeDemandR8Yields++;
      return null;
    }
    try (var lease = WorldSpriteDepth.acquireR8(id, shape)) {
      if (lease == null) return null;
      // Lazy certification may restore a retained current bank image.
      // Reuse it before probing, evicting or allocating another image.
      ready = readyR8(id, shape);
      if (ready != null) {
        ready.lastUse = ++clock;
        r8Hits++;
        return ready;
      }
      long payload = (long) shape.width() * shape.height();
      if (payload < 1 || payload > BATCH || lease.bytes() != payload)
        throw new IllegalArgumentException("Typed R8 complete payload");
      long need = r8Requirements(shape), reclaimable = 0, redReclaimable = 0;
      int reclaimCount = 0;
      for (Asset asset : all)
        if (asset != white && asset.refs == 0 && !asset.pending) {
          reclaimable += asset.image.bytes;
          reclaimCount++;
          if (asset.r8Version != 0) redReclaimable += asset.image.bytes;
        }
      if (need > BUDGET - (bytes - reclaimable)
          || need > R8_BUDGET - (r8Bytes - redReclaimable)
          || all.size() - reclaimCount >= 2048) return null;
      Asset old = current.get(id);
      boolean retainDepth = FullFrameMode.enabled();
      while (need > BUDGET - bytes || need > R8_BUDGET - r8Bytes || all.size() >= 2048) {
        boolean redPressure = need > R8_BUDGET - r8Bytes;
        Asset victim =
            old != null
                    && old.counted
                    && old.refs == 0
                    && !old.pending
                    && (!redPressure || old.r8Version != 0)
                ? old
                : null;
        if (victim == null)
          for (Asset asset : all)
            if (asset != white
                && asset.refs == 0
                && !asset.pending
                && (!redPressure || asset.r8Version != 0)
                && preferVictim(asset, victim, retainDepth)) victim = asset;
        if (victim == null) return null;
        evict(victim, true);
      }
      Asset asset = null;
      try {
        asset =
            new Asset(
                id,
                new Stamp(
                    shape.width(),
                    shape.height(),
                    shape.magLinear(),
                    shape.repeat(),
                    lease.version(),
                    shape.id()),
                null,
                0,
                false,
                false,
                lease.version());
        if (asset.image.bytes > need)
          throw new UnsupportedOperationException("Typed R8 requirement changed");
        selectTransfer(true, payload);
        // This synchronous copy only fills mapped staging. The shared Vulkan fence owns it after
        // submit.
        lease.copyTo(cpuTransfer.mapped.duplicate().position(0));
        lease.close();
        if (!asset.currentSource()) {
          asset.close();
          r8Cancelled++;
          return null;
        }
        asset.pending = true;
        current.put(id, asset);
        pending = List.of(new Import(asset, null, 0));
        // enqueueCpu rechecks current identity without retaining the lease or source arrays.
        r8Staged = true;
        collect();
        enqueueIfReady();
        return null;
      } catch (Throwable error) {
        if (asset != null && !asset.pending) asset.close();
        throw error;
      }
    }
  }

  /**
   * Prefer to preserve the small depth working set under combined-bank pressure. The caller has
   * already excluded pinned, pending and otherwise ineligible images.
   */
  static boolean preferVictim(Asset candidate, Asset victim, boolean retainDepth) {
    if (victim == null) return true;
    boolean candidateDepth = candidate.r8Version != 0, victimDepth = victim.r8Version != 0;
    if (retainDepth && candidateDepth != victimDepth) return !candidateDepth;
    return candidate.lastUse < victim.lastUse;
  }

  private void evict(Asset victim, boolean count) {
    current.remove(victim.key, victim);
    if (victim.r8Version != 0) r8Evictions++;
    victim.close();
    if (count) evictions++;
  }

  boolean r8Staged;

  private static Stamp demandStamp(PzUiAdapter.Source source) {
    // Generic request preflight has already inspected these fields. Never
    // trigger Source.inspect's lazy GL binding while retaining metadata.
    return source.w < 1 || source.h < 1
        ? null
        : new Stamp(
            source.w,
            source.h,
            source.linear,
            source.repeat,
            source.revision(),
            source.texture.getID());
  }

  private static boolean actualNativeFrame(TileFrame frame) {
    return frame != null && frame.width > 1 && frame.height > 1 && !frame.draws.isEmpty();
  }

  /**
   * Actual native chunks only. Keep one bounded stamped working set when an optional R8 transfer
   * occupied its admission opportunity. Metadata only.
   */
  boolean rememberNativeDemand(TileFrame frame) {
    if (!WorldSpriteDepth.typedEnabled() || !actualNativeFrame(frame)) return false;
    if (nativeDemand != null) {
      nativeDemandKept++;
      return false;
    }
    if (frame.textures.isEmpty() || frame.textures.size() > 2048) {
      nativeDemandRejected++;
      return false;
    }
    var sources = new ArrayList<DemandSource>();
    long needed = 0;
    for (var entry : frame.textures.entrySet()) {
      if (!(entry.getKey() instanceof TextureID id)
          || !(entry.getValue() instanceof PzUiAdapter.Source source)
          || source.texture.getTextureId() != id
          || !id.isReady()
          || source.dynamic()) {
        nativeDemandRejected++;
        return false;
      }
      Stamp stamp = demandStamp(source);
      if (stamp == null || stamp.glId <= 0 || stamp.w > BATCH / 4 / stamp.h) {
        nativeDemandRejected++;
        return false;
      }
      long count = 4L * stamp.w * stamp.h;
      if (needed > BUDGET - 4096 - count) {
        nativeDemandRejected++;
        return false;
      }
      needed += count;
      sources.add(new DemandSource(id, source, stamp));
    }
    nativeDemand = new NativeDemand(List.copyOf(sources), needed);
    nativeDemandRemembered++;
    return true;
  }

  private boolean serviceNativeDemand() {
    NativeDemand demand = nativeDemand;
    if (demand == null) return false;
    // Consume once even if its owner revised or the old importer defers it.
    nativeDemand = null;
    var sources = new LinkedHashMap<Object, UiFrame.TextureSource>();
    for (var entry : demand.sources) {
      if (!entry.owner.isReady()
          || entry.source.texture.getTextureId() != entry.owner
          || entry.owner.getID() != entry.stamp.glId
          || entry.source.dynamic()
          || !entry.stamp.equals(demandStamp(entry.source))) {
        nativeDemandStale++;
        return false;
      }
      sources.put(entry.owner, entry.source);
    }
    nativeDemandServed++;
    try (var lease = requestSources(sources, true)) {
      if (lease != null) nativeDemandReady++;
      else if (pending != null) nativeDemandQueued++;
      else nativeDemandDeferred++;
    }
    return true;
  }

  Lease request(TileFrame frame) {
    boolean nativeRequest = actualNativeFrame(frame);
    Lease result = requestSources(frame.textures, nativeRequest);
    if (result == null
        && WorldSpriteDepth.typedEnabled()
        && nativeRequest
        && pending != null
        && pending.stream().anyMatch(imp -> imp.asset.r8Version != 0)) rememberNativeDemand(frame);
    return result;
  }

  /**
   * Populate the original cached source metadata before bounded queue capture. Source inspection
   * may read GL shape/sampler metadata, never source pixels; no import, lease, GPU allocation,
   * worker scheduling or polling occurs here.
   */
  boolean inspectDeferredSources(TileFrame frame) {
    if (!CpuFirstDeferredSources.enabled() || !actualNativeFrame(frame))
      throw new IllegalArgumentException("CPU-first deferred source scope");
    long needed = 0;
    boolean complete = true;
    for (var entry : frame.textures.entrySet()) {
      var source = entry.getValue();
      long n = 4L * source.width() * source.height();
      if (source.dynamic() || !(source instanceof PzUiAdapter.Source) || n < 4 || n > BATCH)
        throw new UnsupportedOperationException("unsupported GPU source atlas");
      needed += n;
      Asset old = current.get(entry.getKey());
      if (old == null
          || old.r8Version != 0
          || !old.stamp.equals(Stamp.of(source))
          || !old.ready
          || !old.currentSource()) complete = false;
    }
    if (needed > BUDGET - 4096) throw new UnsupportedOperationException("chunk atlas set budget");
    CpuFirstDeferredSources.inspections++;
    return complete;
  }

  /**
   * Caller retains an exact bounded deferred snapshot before using this path.
   * Ordinary/native-demand clients never inherit this policy.
   */
  Lease requestDeferredSources(TileFrame frame) {
    if (!CpuFirstDeferredSources.enabled()) return request(frame);
    if (!actualNativeFrame(frame))
      throw new IllegalArgumentException("CPU-first deferred source scope");
    // Freeze current strict eligibility before polling or scheduling work.
    // A worker failure later in this attempt may permit a subsequent legacy
    // retry, but must not convert an already protected page to a PBO read.
    var protectedSources = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
    synchronized (WorldSources.class) {
      for (var entry : frame.textures.entrySet()) {
        if (entry.getKey() instanceof TextureID id
            && entry.getValue() instanceof PzUiAdapter.Source source
            && source.texture.getTextureId() == id
            && DirectAssetSources.restorableBase(id, demandStamp(source))) protectedSources.add(id);
      }
    }
    CpuFirstDeferredSources.requests++;
    return requestSources(frame.textures, true, true, protectedSources);
  }

  /** One frozen world L0 owner, retained even if its worker fails during poll. */
  Lease requestRestoredNonpacked(TileFrame frame, TextureID protectedOwner) {
    if (frame == null
        || protectedOwner == null
        || frame.textures.size() != 1
        || !(frame.textures.get(protectedOwner) instanceof PzUiAdapter.Source source)
        || source.texture.getTextureId() != protectedOwner)
      throw new IllegalArgumentException("Protected nonpacked source scope");
    // A legacy batch admitted earlier may still await its initial external
    // release. Revoke it before this protected attempt can poll/pack pixels.
    // Submitted work keeps its existing fence-owned lifetime untouched.
    if (pending != null
        && !queued
        && !cpuMode
        && pending.stream().anyMatch(imp -> imp.asset.key == protectedOwner)) cancelPending();
    return requestSources(frame.textures, false, false, Set.of(), Set.of(protectedOwner));
  }

  private Lease requestSources(Map<Object, UiFrame.TextureSource> sources, boolean nativeRequest) {
    return requestSources(sources, nativeRequest, false, Set.of());
  }

  private Lease requestSources(
      Map<Object, UiFrame.TextureSource> sources,
      boolean nativeRequest,
      boolean cpuFirst,
      Set<Object> protectedSources) {
    return requestSources(sources, nativeRequest, cpuFirst, protectedSources, Set.of());
  }

  private Lease requestSources(
      Map<Object, UiFrame.TextureSource> sources,
      boolean nativeRequest,
      boolean cpuFirst,
      Set<Object> protectedSources,
      Set<Object> protectedNonpacked) {
    nativeRequest = WorldSpriteDepth.typedEnabled() && nativeRequest;
    cpuFirst = cpuFirst && nativeRequest && CpuFirstDeferredSources.enabled();
    poll();
    long needed = 0;
    boolean complete = true;
    boolean retainDepth = FullFrameMode.enabled();
    for (var entry : sources.entrySet()) {
      var source = entry.getValue();
      long n = 4L * source.width() * source.height();
      if (source.dynamic() || !(source instanceof PzUiAdapter.Source) || n < 4 || n > BATCH)
        throw new UnsupportedOperationException("unsupported GPU source atlas");
      needed += n;
      Asset old = current.get(entry.getKey());
      if (old == null
          || old.r8Version != 0
          || !old.stamp.equals(Stamp.of(source))
          || !old.ready
          || !old.currentSource()) complete = false;
    }
    if (needed > BUDGET - 4096) throw new UnsupportedOperationException("chunk atlas set budget");
    if (complete) {
      hits++;
      return new Lease(sources);
    }
    if (pending != null || !transfersReady()) {
      if (nativeRequest && pending != null) {
        if (pending.stream().anyMatch(imp -> imp.asset.r8Version != 0)) nativeBlockedByR8++;
        else nativeBlockedByRgba++;
      }
      return null;
    }
    // Prefer a homogeneous direct batch. Other sources retain their existing
    // PBO fallback on the following request; a single batch never mixes transports.
    var candidates = new IdentityHashMap<Object, DirectAssetSources.Lease>();
    var deferred = Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>());
    Set<Object> eligibleCandidates =
        cpuFirst ? Collections.newSetFromMap(new IdentityHashMap<Object, Boolean>()) : Set.of();
    Map<Object, Long> nativeEpochs = nativeRequest ? new IdentityHashMap<>() : Map.of();
    List<Import> batch = new ArrayList<>();
    long size = 0;
    try {
      for (var entry : sources.entrySet()) {
        var source = (PzUiAdapter.Source) entry.getValue();
        Stamp stamp = Stamp.of(source);
        Asset old = current.get(entry.getKey());
        if (old != null
            && old.r8Version == 0
            && old.stamp.equals(stamp)
            && old.ready
            && old.currentSource()) continue;
        if (entry.getKey() instanceof TextureID id && source.texture.getTextureId() == id) {
          synchronized (WorldSources.class) {
            var direct = DirectAssetSources.acquireBase(id, stamp);
            if (direct != null) candidates.put(id, direct);
            if (cpuFirst && DirectAssetSources.restorableBase(id, stamp)) {
              protectedSources.add(id);
              if (direct != null) eligibleCandidates.add(id);
            }
            if (protectedNonpacked.contains(id) && direct == null) deferred.add(id);
            else if (cpuFirst && protectedSources.contains(id) && direct == null) deferred.add(id);
            else if (!cpuFirst && direct == null && DirectAssetSources.defer(id)) deferred.add(id);
            if (nativeRequest) {
              long epoch = DirectAssetSources.currentEpoch(id);
              if (epoch != 0) nativeEpochs.put(id, epoch);
            }
          }
        }
      }
      if (!deferred.isEmpty() && nativeRequest) nativeColdCpuDeferred++;
      if (cpuFirst && !deferred.isEmpty()) {
        CpuFirstDeferredSources.waits++;
        CpuFirstDeferredSources.protectedMissing += deferred.size();
      }
      // A native dirty chunk may never retry after its stock cache is
      // rendered. Only this scoped compatibility path may use the old
      // homogeneous GL/PBO importer while certified CPU restoration lags.
      // Durable CPU-first jobs preserve their candidates and skip every
      // protected missing page; only unknown entries may reach that PBO.
      boolean nativePbo =
          nativeRequest && !deferred.isEmpty() && (!cpuFirst || candidates.isEmpty());
      if (nativePbo && !cpuFirst) {
        for (var candidate : candidates.values()) candidate.close();
        candidates.clear();
        deferred.clear();
      }
      boolean direct = !candidates.isEmpty();
      for (var entry : sources.entrySet()) {
        var source = (PzUiAdapter.Source) entry.getValue();
        Stamp stamp = Stamp.of(source);
        Asset old = current.get(entry.getKey());
        if (old != null
            && old.r8Version == 0
            && old.stamp.equals(stamp)
            && old.ready
            && old.currentSource()) continue;
        if (deferred.contains(entry.getKey())) continue;
        var lease = candidates.remove(entry.getKey());
        if (direct && lease == null) continue;
        try {
          long n = 4L * stamp.w * stamp.h;
          if (size + n > BATCH) continue;
          if (old != null) {
            current.remove(entry.getKey());
            collect();
          }
          while (bytes + n + 65536 > BUDGET || all.size() >= 2048) {
            Asset victim = null;
            for (Asset a : all)
              if (a != white
                  && a.refs == 0
                  && !a.pending
                  && !sources.containsKey(a.key)
                  && preferVictim(a, victim, retainDepth)) victim = a;
            if (victim == null) break;
            evict(victim, true);
          }
          if (bytes + n + 65536 > BUDGET || all.size() >= 2048) break;
          long fallbackEpoch = nativePbo ? nativeEpochs.getOrDefault(entry.getKey(), 0L) : 0;
          Asset asset =
              new Asset(
                  entry.getKey(),
                  stamp,
                  null,
                  lease == null ? 0 : lease.epoch(),
                  lease != null && lease.rehydrated(),
                  lease != null && lease.nonpacked(),
                  0,
                  fallbackEpoch,
                  nativePbo,
                  cpuFirst && lease != null && eligibleCandidates.contains(entry.getKey()));
          if (lease != null) {
            directLeases.put(asset, lease);
            lease = null;
          }
          asset.pending = true;
          current.put(entry.getKey(), asset);
          batch.add(new Import(asset, source, size));
          size += n;
        } finally {
          if (lease != null) lease.close();
        }
      }
      if (!batch.isEmpty()) {
        selectTransfer(direct, size);
        pending = batch;
        cpuFirstPending = cpuFirst;
        if (cpuFirst) {
          long protectedCount = batch.stream().filter(imp -> imp.asset.cpuFirstDeferred).count();
          if (protectedCount > 0) {
            CpuFirstDeferredSources.directBatches++;
            CpuFirstDeferredSources.directSources += protectedCount;
          }
          if (!direct) {
            CpuFirstDeferredSources.legacyBatches++;
            CpuFirstDeferredSources.legacySources += batch.size();
          }
        }
        if (nativeRequest) nativeColdOwnBatch++;
        if (nativePbo) {
          nativeCpuPboBatches++;
          nativeCpuPboQueuedSources += batch.size();
          for (Import imp : batch)
            if (imp.asset.nativeFallbackEpoch == 0) nativeCpuPboUnknownSources++;
        }
      }
    } catch (Throwable error) {
      // No command has been submitted yet. Roll back the whole admission,
      // including earlier assets if a later constructor/source rejected it.
      for (Import imp : batch) {
        current.remove(imp.asset.key, imp.asset);
        imp.asset.pending = false;
      }
      releaseDirectLeases();
      collect();
      throw error;
    } finally {
      for (var lease : candidates.values()) lease.close();
    }
    enqueueIfReady();
    return null;
  }

  boolean queued;

  private boolean transfersReady() {
    return (transfer == null || transfer.ready()) && (cpuTransfer == null || cpuTransfer.ready());
  }

  /** Only one kind of staging allocation is retained at a time. */
  private void selectTransfer(boolean direct, long size) {
    if (pending != null || !transfersReady())
      throw new IllegalStateException("Chunk staging mode while pending");
    if (direct) {
      if (transfer != null) {
        transfer.close();
        transfer = null;
      }
      if (cpuTransfer == null || cpuTransfer.capacity < size) {
        if (cpuTransfer != null) {
          cpuTransfer.close();
          cpuTransfer = null;
        }
        cpuTransfer = new ChunkCpuTransfer(context, size);
      }
    } else {
      if (cpuTransfer != null) {
        cpuTransfer.close();
        cpuTransfer = null;
      }
      if (transfer == null || transfer.capacity < size) {
        if (transfer != null) {
          transfer.close();
          transfer = null;
        }
        transfer = new ChunkTransfer(context, size);
      }
    }
    cpuMode = direct;
  }

  private boolean sourceCurrent(Import imp) {
    return imp.asset.currentSource()
        && (imp.asset.r8Version != 0
            || (imp.asset.mipSource != null
                ? imp.asset.mipSource.current()
                : imp.asset.stamp.equals(Stamp.of(imp.source))));
  }

  private WorldMipAtlas.Layout layout(Asset asset) {
    return asset.mipSource != null
        ? asset.mipSource.layout
        : new WorldMipAtlas.Layout(
            asset.stamp.w, asset.stamp.h, 1, 4L * asset.stamp.w * asset.stamp.h, new long[] {0});
  }

  private void releaseDirectLeases() {
    for (var lease : directLeases.values()) lease.close();
    directLeases.clear();
  }

  private void enqueueCpu() {
    if (!cpuTransfer.ready()) return;
    for (Import imp : pending)
      if (!sourceCurrent(imp)) {
        cancelPending();
        return;
      }
    // Copy before command recording. Once submitted the fence owns staging;
    // no byte-bearing lease is retained in a ready image generation.
    try {
      for (Import imp : pending) {
        var bytes = cpuTransfer.mapped.duplicate();
        bytes.position(Math.toIntExact(imp.offset));
        if (imp.asset.r8Version != 0) {
          if (!r8Staged) throw new IllegalStateException("Typed R8 staging absent");
        } else directLeases.get(imp.asset).copyTo(bytes, layout(imp.asset));
      }
    } catch (IllegalArgumentException revised) {
      cancelPending();
      return;
    }
    releaseDirectLeases();
    try {
      var command = cpuTransfer.begin();
      for (Import imp : pending) {
        var asset = imp.asset;
        if (asset.mipSource != null)
          asset.mipSource.copy(command, cpuTransfer.buffer, asset.image, imp.offset);
        else {
          asset.image.barrier(
              command,
              VK_IMAGE_LAYOUT_UNDEFINED,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              0,
              VK_ACCESS_TRANSFER_WRITE_BIT,
              VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
              VK_PIPELINE_STAGE_TRANSFER_BIT);
          try (var stack = MemoryStack.stackPush()) {
            var copy = VkBufferImageCopy.calloc(1, stack).bufferOffset(imp.offset);
            copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
            copy.imageExtent().set(asset.stamp.w, asset.stamp.h, 1);
            vkCmdCopyBufferToImage(
                command,
                cpuTransfer.buffer,
                asset.image.image,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                copy);
          }
          asset.image.barrier(
              command,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
              VK_ACCESS_TRANSFER_WRITE_BIT,
              VK_ACCESS_SHADER_READ_BIT,
              VK_PIPELINE_STAGE_TRANSFER_BIT,
              VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
        }
      }
      cpuTransfer.submit();
      queued = true;
    } catch (Throwable error) {
      failed = true;
      throw error;
    }
  }

  void enqueueIfReady() {
    if (failed) throw new IllegalStateException("Chunk source importer faulted");
    if (pending == null || queued) return;
    if (cpuMode) {
      enqueueCpu();
      return;
    }
    if (!transfer.ready()) return;
    // A hot-reload can replace an atlas while the initial buffer release is
    // pending. Cancel before GL acquires it; the next request imports the new
    // generation instead of disabling the entire producer.
    for (Import imp : pending)
      if (!sourceCurrent(imp)) {
        cancelPending();
        return;
      }
    // The external ownership handshake has not begun. Unsupported/revised mip
    // sources can still be cancelled without faulting the shared source owner.
    try {
      for (Import imp : pending) if (imp.asset.mipSource != null) imp.asset.mipSource.validate();
    } catch (IllegalArgumentException e) {
      mipRejected++;
      cancelPending();
      return;
    }
    int bound = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
    int[] names = {
      GL11.GL_PACK_ALIGNMENT,
      GL11.GL_PACK_ROW_LENGTH,
      GL11.GL_PACK_SKIP_PIXELS,
      GL11.GL_PACK_SKIP_ROWS,
      GL11.GL_PACK_SWAP_BYTES,
      GL11.GL_PACK_LSB_FIRST
    };
    int[] old = new int[names.length];
    for (int i = 0; i < names.length; i++) old[i] = GL11.glGetInteger(names[i]);
    try {
      transfer.beginGl();
      GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, transfer.glBuffer);
      for (int i = 0; i < names.length; i++) GL11.glPixelStorei(names[i], i == 0 ? 1 : 0);
      for (Import imp : pending) {
        if (imp.asset.mipSource != null) {
          if (!WorldMipRead.pack(this, imp)) imp.asset.mipSource.pack(imp.offset);
        } else if (!WorldSourceRead.pack(this, imp)) imp.source.readToPbo(imp.offset);
      }
      transfer.endGl();
      SharedModelTarget.checkGl("chunk GPU atlas pack");
      VkCommandBuffer cmd = transfer.begin();
      for (Import imp : pending)
        try (MemoryStack s = MemoryStack.stackPush()) {
          var a = imp.asset;
          if (a.mipSource != null) {
            a.mipSource.copy(cmd, transfer, a.image, imp.offset);
            continue;
          }
          a.image.barrier(
              cmd,
              VK_IMAGE_LAYOUT_UNDEFINED,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              0,
              VK_ACCESS_TRANSFER_WRITE_BIT,
              VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
              VK_PIPELINE_STAGE_TRANSFER_BIT);
          var copy = VkBufferImageCopy.calloc(1, s).bufferOffset(imp.offset);
          copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
          copy.imageExtent().set(a.stamp.w, a.stamp.h, 1);
          vkCmdCopyBufferToImage(
              cmd, transfer.buffer, a.image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
          a.image.barrier(
              cmd,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
              VK_ACCESS_TRANSFER_WRITE_BIT,
              VK_ACCESS_SHADER_READ_BIT,
              VK_PIPELINE_STAGE_TRANSFER_BIT,
              VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
        }
      transfer.submit();
      queued = true;
    } catch (Throwable error) {
      // Keep pending images and the possibly orphaned transfer until the
      // existing close path waits its fence/GL ownership cleanup. Retrying
      // a consumed external semaphore after an uncertain failure is unsafe.
      failed = true;
      throw error;
    } finally {
      GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, bound);
      for (int i = 0; i < names.length; i++) GL11.glPixelStorei(names[i], old[i]);
    }
  }

  private void cancelPending() {
    if (queued) throw new IllegalStateException("Cannot cancel an in-flight chunk import");
    for (Import cancelled : pending) {
      cancelled.asset.pending = false;
      current.remove(cancelled.asset.key, cancelled.asset);
      if (cancelled.asset.mipSource != null) mipCancelled++;
      if (cancelled.asset.r8Version != 0) r8Cancelled++;
      if (cancelled.asset.nativeCompatibilityPbo) nativeCpuPboCancelled++;
    }
    releaseDirectLeases();
    pending = null;
    cpuMode = false;
    r8Staged = false;
    cpuFirstPending = false;
    collect();
  }

  void poll() {
    if (failed) throw new IllegalStateException("Chunk source importer faulted");
    if (pending == null) return;
    if (!queued) {
      enqueueIfReady();
      return;
    }
    if (cpuMode ? !cpuTransfer.ready() : !transfer.ready()) return;
    for (Import imp : pending) {
      var asset = imp.asset;
      asset.pending = false;
      long copied =
          asset.r8Version != 0
              ? (long) asset.stamp.w * asset.stamp.h
              : asset.mipSource == null
                  ? 4L * asset.stamp.w * asset.stamp.h
                  : asset.mipSource.layout.bytes();
      importedBytes += copied;
      if (asset.nativeCompatibilityPbo) {
        nativeCpuPboUploads++;
        nativeCpuPboBytes += copied;
      }
      if (cpuMode && asset.r8Version == 0) {
        directUploads++;
        directUploadedBytes += copied;
        directSourceReadsAvoided++;
        if (asset.mipSource == null) directBaseUploads++;
        else directMipUploads++;
        if (asset.directNonpacked) {
          nonpackedUploads++;
          nonpackedUploadedBytes += copied;
          nonpackedSourceReadsAvoided++;
        }
      }
      if (asset.mipSource != null) {
        mipImports++;
        mipImportedBytes += copied;
        if (!asset.mipSource.current() || !asset.currentSource()) {
          current.remove(asset.key, asset);
          mipCancelled++;
          continue;
        }
      }
      if (!asset.currentSource()) {
        current.remove(asset.key, asset);
        if (asset.r8Version != 0) r8Cancelled++;
        if (asset.nativeCompatibilityPbo) nativeCpuPboCancelled++;
        continue;
      }
      if (asset.r8Version != 0) {
        r8Uploads++;
        r8UploadedBytes += copied;
      }
      if (asset.cpuFirstDeferred) {
        CpuFirstDeferredSources.directUploads++;
        CpuFirstDeferredSources.directBytes += copied;
      }
      if (cpuMode && asset.directNonpacked && asset.directRehydrated) {
        NonpackedRehydration.completedUploads++;
        NonpackedRehydration.completedBytes += copied;
      }
      asset.ready = true;
    }
    pending = null;
    queued = false;
    cpuMode = false;
    r8Staged = false;
    cpuFirstPending = false;
    collect();
  }

  void collect() {
    for (Asset a : new ArrayList<>(all))
      if (a != white && a.refs == 0 && !a.pending && current.get(a.key) != a) a.close();
  }

  void recordWhite(VkCommandBuffer cmd) {
    if (whiteInitialized) return;
    white.image.barrier(
        cmd,
        VK_IMAGE_LAYOUT_UNDEFINED,
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        0,
        VK_ACCESS_TRANSFER_WRITE_BIT,
        VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT);
    try (MemoryStack s = MemoryStack.stackPush()) {
      var range =
          VkImageSubresourceRange.calloc(1, s)
              .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
              .levelCount(1)
              .layerCount(1);
      var color =
          VkClearColorValue.calloc(s).float32(0, 1).float32(1, 1).float32(2, 1).float32(3, 1);
      vkCmdClearColorImage(
          cmd, white.image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, color, range);
    }
    white.image.barrier(
        cmd,
        VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        VK_ACCESS_TRANSFER_WRITE_BIT,
        VK_ACCESS_SHADER_READ_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
    whiteInitialized = true;
  }

  public void close() {
    nativeDemand = null;
    cpuFirstPending = false;
    if (transfer != null) {
      transfer.close();
      transfer = null;
    }
    if (cpuTransfer != null) {
      cpuTransfer.close();
      cpuTransfer = null;
    }
    releaseDirectLeases();
    for (Asset a : new ArrayList<>(all)) a.close();
    current.clear();
    if (pool != 0) vkDestroyDescriptorPool(context.device, pool, null);
    if (layout != 0) vkDestroyDescriptorSetLayout(context.device, layout, null);
    pool = layout = 0;
  }
}
