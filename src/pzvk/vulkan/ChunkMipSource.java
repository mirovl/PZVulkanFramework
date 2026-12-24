// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;

/** Immutable original packed source contract. Pixel bytes stay in the shared GPU buffer. */
final class ChunkMipSource {
  final TextureID texture;
  final NativeModelTexture shape;
  final WorldMipAtlas.Stamp generation;
  final WorldMipAtlas.Layout layout;
  final ChunkAssets.Stamp stamp;

  private ChunkMipSource(
      TextureID texture, NativeModelTexture shape, WorldMipAtlas.Stamp generation) {
    this.texture = texture;
    this.shape = shape;
    this.generation = generation;
    layout = WorldMipAtlas.layout(shape.width(), shape.height(), shape.levels());
    stamp =
        new ChunkAssets.Stamp(
            shape.width(),
            shape.height(),
            shape.magLinear(),
            shape.repeat(),
            generation.revision(),
            shape.id());
  }

  static ChunkMipSource of(TextureID texture, NativeModelTexture shape) {
    var generation = WorldMipAtlas.stamp(texture, shape);
    if (generation == null)
      throw new IllegalArgumentException("Shared mip original packed source required");
    return new ChunkMipSource(texture, shape, generation);
  }

  /** Metadata only: no GL binding, format queries, upload, polling or LRU changes. */
  boolean current() {
    return matches(texture, shape, generation);
  }

  static boolean matches(
      TextureID texture, NativeModelTexture shape, WorldMipAtlas.Stamp generation) {
    return covers(texture, shape, generation) && shape.levels() == generation.levels();
  }

  static boolean covers(
      TextureID texture, NativeModelTexture shape, WorldMipAtlas.Stamp generation) {
    if (texture == null
        || shape == null
        || generation == null
        || shape.array()
        || shape.layers() != 1
        || shape.levels() <= 1
        || !texture.isReady()
        || texture.getID() != generation.id()
        || shape.id() != generation.id()
        || shape.width() != generation.width()
        || shape.height() != generation.height()
        || shape.levels() > generation.levels()) return false;
    return generation.revision() == WorldMipAtlas.revision(texture)
        && generation.path().equals(WorldMipAtlas.path(texture));
  }

  /** Run before acquiring the external buffer, so unsupported sources are recoverable. */
  void validate() {
    if (!current()) throw new IllegalArgumentException("Shared mip original source revised");
    try (var binding = new Binding(generation.id())) {
      if (!glIsTexture(generation.id())
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R) != GL_RED
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G) != GL_GREEN
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_B) != GL_BLUE
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_A) != GL_ALPHA)
        throw new IllegalArgumentException("Shared mip original source swizzle");
      for (int level = 0; level < layout.levels(); level++) {
        int format = glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_INTERNAL_FORMAT);
        if (glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_WIDTH)
                != Math.max(1, layout.width() >> level)
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_HEIGHT)
                != Math.max(1, layout.height() >> level)
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_COMPRESSED) != GL_FALSE
            || (format != GL_RGBA8 && format != GL_RGBA)
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_RED_SIZE) != 8
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_GREEN_SIZE) != 8
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_BLUE_SIZE) != 8
            || glGetTexLevelParameteri(GL_TEXTURE_2D, level, GL_TEXTURE_ALPHA_SIZE) != 8)
          throw new IllegalArgumentException("Shared mip original RGBA8 level contract");
      }
    }
    if (!current()) throw new IllegalArgumentException("Shared mip original source revised");
  }

  long imageRequirements(ModelInterop context) {
    long image = 0;
    try (var stack = MemoryStack.stackPush()) {
      var info =
          VkImageCreateInfo.calloc(stack)
              .sType$Default()
              .imageType(VK_IMAGE_TYPE_2D)
              .format(VK_FORMAT_R8G8B8A8_UNORM)
              .mipLevels(layout.levels())
              .arrayLayers(1)
              .samples(VK_SAMPLE_COUNT_1_BIT)
              .tiling(VK_IMAGE_TILING_OPTIMAL)
              .usage(VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
              .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
              .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
      info.extent().set(layout.width(), layout.height(), 1);
      var out = stack.mallocLong(1);
      check(vkCreateImage(context.device, info, null, out), "shared mip requirements image");
      image = out.get(0);
      var requirements = VkMemoryRequirements.calloc(stack);
      vkGetImageMemoryRequirements(context.device, image, requirements);
      return requirements.size();
    } finally {
      if (image != 0) vkDestroyImage(context.device, image, null);
    }
  }

  /** Called only with the shared PBO bound and its GL ownership acquired. */
  void pack(long offset) {
    try (var binding = new Binding(generation.id())) {
      for (int level = 0; level < layout.levels(); level++)
        glGetTexImage(
            GL_TEXTURE_2D,
            level,
            GL_RGBA,
            GL_UNSIGNED_BYTE,
            Math.addExact(offset, layout.offsets()[level]));
    }
  }

  void copy(VkCommandBuffer command, ChunkTransfer transfer, ChunkImages.Image image, long offset) {
    copy(command, transfer.buffer, image, offset);
  }

  void copy(VkCommandBuffer command, long buffer, ChunkImages.Image image, long offset) {
    try (var stack = MemoryStack.stackPush()) {
      barrier(
          command,
          stack,
          image,
          VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          0,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      var copies = VkBufferImageCopy.calloc(layout.levels(), stack);
      for (int level = 0; level < layout.levels(); level++) {
        var copy = copies.get(level).bufferOffset(Math.addExact(offset, layout.offsets()[level]));
        copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(level).layerCount(1);
        copy.imageExtent()
            .set(Math.max(1, layout.width() >> level), Math.max(1, layout.height() >> level), 1);
      }
      vkCmdCopyBufferToImage(
          command, buffer, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copies);
      barrier(
          command,
          stack,
          image,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_SHADER_READ_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
    }
  }

  private static void barrier(
      VkCommandBuffer command,
      MemoryStack stack,
      ChunkImages.Image image,
      int before,
      int after,
      int sourceAccess,
      int destinationAccess,
      int sourceStage,
      int destinationStage) {
    var barriers =
        VkImageMemoryBarrier.calloc(1, stack)
            .sType$Default()
            .image(image.image)
            .oldLayout(before)
            .newLayout(after)
            .srcAccessMask(sourceAccess)
            .dstAccessMask(destinationAccess)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
    barriers.subresourceRange().aspectMask(image.aspect).levelCount(image.levels).layerCount(1);
    vkCmdPipelineBarrier(command, sourceStage, destinationStage, 0, null, null, barriers);
  }

  private static final class Binding implements AutoCloseable {
    final int active = glGetInteger(GL_ACTIVE_TEXTURE), binding, cached = Texture.lastTextureID;

    Binding(int id) {
      glActiveTexture(GL_TEXTURE0);
      binding = glGetInteger(GL_TEXTURE_BINDING_2D);
      glBindTexture(GL_TEXTURE_2D, id);
    }

    public void close() {
      glBindTexture(GL_TEXTURE_2D, binding);
      Texture.lastTextureID = cached;
      glActiveTexture(active);
    }
  }
}
