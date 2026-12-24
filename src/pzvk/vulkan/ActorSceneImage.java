// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;

import java.nio.ByteBuffer;

/** Borrowed private Vulkan image, valid until the scene fence completes. No GL input. */
final class ActorSceneImage implements UiFrame.TextureSource {
  final FoundationResources.Sampled owner;
  final ChunkAssets.Asset atlas;
  final WorldBodyPair body;
  final WorldMipAtlas.Stamp originalMip;
  final boolean depthPlane;
  final long view, generation, contentVersion;
  final int layout, width, height;
  final boolean linear, repeat, minLinear, mipLinear;
  final int levels;

  ActorSceneImage(FoundationResources.Sampled image, boolean linear, boolean repeat) {
    this(image, linear, repeat, linear, false, 1);
  }

  ActorSceneImage(
      FoundationResources.Sampled image,
      boolean linear,
      boolean repeat,
      boolean minLinear,
      boolean mipLinear,
      int levels) {
    this(image, linear, repeat, minLinear, mipLinear, levels, null);
  }

  ActorSceneImage(
      FoundationResources.Sampled image,
      boolean linear,
      boolean repeat,
      boolean minLinear,
      boolean mipLinear,
      int levels,
      WorldMipAtlas.Stamp originalMip) {
    owner = image;
    atlas = null;
    body = null;
    this.originalMip = originalMip;
    depthPlane = false;
    contentVersion = 0;
    layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    this.view = image.color.view;
    generation = image.ref().generation();
    width = image.color.w;
    height = image.color.h;
    this.linear = linear;
    this.repeat = repeat;
    this.minLinear = minLinear;
    this.mipLinear = mipLinear;
    this.levels = levels;
  }

  private static final java.util.Map<ChunkAssets.Asset, Long> ids = new java.util.WeakHashMap<>();
  private static long next;

  ActorSceneImage(ChunkAssets.Asset asset, NativeModelTexture shape) {
    if (asset == null
        || shape == null
        || shape.array()
        || shape.layers() != 1
        || shape.levels() < 1
        || asset.image == null
        || asset.stamp.glId() != shape.id()
        || asset.stamp.w() != shape.width()
        || asset.stamp.h() != shape.height()
        || asset.image.levels < shape.levels()
        || shape.levels() > 1
            && (asset.image.sampledView == 0 || asset.image.sampledView == asset.image.view)
        || asset.r8Version != 0
            && (asset.format != VK_FORMAT_R8_UNORM
                || shape.levels() != 1
                || asset.mipStamp != null
                || asset.directEpoch != 0))
      throw new IllegalArgumentException("Resident atlas source shape/mip range");
    owner = null;
    atlas = asset;
    body = null;
    originalMip = asset.mipStamp;
    depthPlane = false;
    contentVersion = 0;
    layout = VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL;
    view = shape.levels() == 1 ? asset.image.view : asset.image.sampledView;
    synchronized (ids) {
      generation = ids.computeIfAbsent(asset, a -> ++next);
    }
    width = shape.width();
    height = shape.height();
    linear = shape.magLinear();
    repeat = shape.repeat();
    minLinear = shape.minLinear();
    mipLinear = shape.mipLinear();
    levels = shape.levels();
    valid();
  }

  ActorSceneImage(WorldBodyPair pair, boolean depth, NativeModelTexture shape) {
    if (pair == null
        || shape == null
        || shape.array()
        || shape.layers() != 1
        || shape.levels() != 1
        || shape.width() != pair.w
        || shape.height() != pair.h) throw new IllegalArgumentException("Body source shape");
    owner = null;
    atlas = null;
    body = pair;
    originalMip = null;
    depthPlane = depth;
    generation = pair.generation;
    contentVersion = pair.version;
    layout = VK_IMAGE_LAYOUT_GENERAL;
    view = pair.view(depth);
    width = pair.w;
    height = pair.h;
    linear = shape.magLinear();
    repeat = shape.repeat();
    minLinear = shape.minLinear();
    mipLinear = shape.mipLinear();
    levels = 1;
    valid();
  }

  /**
   * A sampler view preserves the already admitted original image generation. Native shape/LOD
   * validation must precede this effective rendering policy.
   */
  private ActorSceneImage(
      ActorSceneImage source, boolean linear, boolean minLinear, boolean mipLinear) {
    source.valid();
    owner = source.owner;
    atlas = source.atlas;
    body = source.body;
    originalMip = source.originalMip;
    depthPlane = source.depthPlane;
    view = source.view;
    generation = source.generation;
    contentVersion = source.contentVersion;
    layout = source.layout;
    width = source.width;
    height = source.height;
    this.linear = linear;
    repeat = source.repeat;
    this.minLinear = minLinear;
    this.mipLinear = mipLinear;
    levels = source.levels;
    valid();
  }

  ActorSceneImage nearest() {
    valid();
    return !linear && !minLinear && !mipLinear
        ? this
        : new ActorSceneImage(this, false, false, false);
  }

  void valid() {
    if (body != null) {
      body.valid(generation, contentVersion);
      if (body.view(depthPlane) != view || view == 0)
        throw new IllegalArgumentException("Retired body source view");
    } else if (owner != null) {
      if (owner.d.resources.get(owner.ref().key()) != owner || owner.color.view != view)
        throw new IllegalArgumentException("Retired actor batch source");
    } else if (atlas == null
        || !atlas.ready
        || atlas.pending
        || !atlas.counted
        || atlas.image == null
        || atlas.image.image == 0
        || atlas.image.levels < levels
        || view == 0
        || (levels == 1 ? atlas.image.view : atlas.image.sampledView) != view)
      throw new IllegalArgumentException("Retired resident atlas source");
  }

  Object key() {
    String resource =
        body != null
            ? "world-body/" + generation + "/" + contentVersion + "/" + depthPlane + "/" + layout
            : owner == null ? "resident-atlas/" + generation : owner.ref().key() + "/" + generation;
    return (resource + "/" + linear + "/" + repeat + "/" + minLinear + "/" + mipLinear + "/"
            + levels)
        .intern();
  }

  public int width() {
    return width;
  }

  public int height() {
    return height;
  }

  public boolean linear() {
    return linear;
  }

  public boolean repeat() {
    return repeat;
  }

  public boolean dynamic() {
    return false;
  }

  public long revision() {
    return generation;
  }

  public void read(ByteBuffer b) {
    throw new IllegalStateException("Private Vulkan actor image must not be read on the CPU");
  }
}
