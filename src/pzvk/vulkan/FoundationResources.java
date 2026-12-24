// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.FoundationDevice.check;
import static pzvk.vulkan.FoundationFrame.*;

import java.nio.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Vulkan-only allocations. Immutable versions retire after their last queue serial completes. */
final class FoundationResources {
  record Meta(Ref ref, int vertices, int width, int height) {}

  abstract static class Resource implements AutoCloseable {
    final FoundationDevice d;
    final Meta meta;
    long lastUse;

    Resource(FoundationDevice d, Ref ref, int vertices) {
      this(d, new Meta(ref, vertices, 0, 0));
    }

    Resource(FoundationDevice d, Meta meta) {
      this.d = d;
      this.meta = meta;
    }

    Ref ref() {
      return meta.ref;
    }

    abstract void upload(VkCommandBuffer cmd, Buffer staging);

    public abstract void close();
  }

  static Resource create(FoundationDevice d, Change c) {
    if (c instanceof FoundationFrame.Texture t) return new Texture(d, t);
    if (c instanceof FoundationFrame.Mesh m) return new Mesh(d, m);
    return new Target(d, (FoundationFrame.Target) c);
  }

  static Meta meta(Change c) {
    return new Meta(
        c.ref(),
        c instanceof FoundationFrame.Mesh m ? m.vertices : 0,
        c instanceof FoundationFrame.Target t ? t.width() : 0,
        c instanceof FoundationFrame.Target t ? t.height() : 0);
  }

  static final class Buffer implements AutoCloseable {
    final FoundationDevice d;
    final int capacity;
    long buffer, memory, bytes;
    ByteBuffer mapped;

    Buffer(FoundationDevice d, int size, int usage, boolean host) {
      this.d = d;
      capacity = size;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        check(
            vkCreateBuffer(
                d.device,
                VkBufferCreateInfo.calloc(s)
                    .sType$Default()
                    .size(size)
                    .usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
                null,
                out),
            "buffer");
        buffer = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetBufferMemoryRequirements(d.device, buffer, req);
        bytes = req.size();
        memory =
            d.allocate(
                req,
                host
                    ? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
                    : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        check(vkBindBufferMemory(d.device, buffer, memory, 0), "buffer memory");
        if (host) {
          var ptr = s.mallocPointer(1);
          check(vkMapMemory(d.device, memory, 0, size, 0, ptr), "mapped upload");
          mapped = MemoryUtil.memByteBuffer(ptr.get(0), size).order(ByteOrder.nativeOrder());
        }
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      if (mapped != null) {
        vkUnmapMemory(d.device, memory);
        mapped = null;
      }
      if (buffer != 0) {
        vkDestroyBuffer(d.device, buffer, null);
        buffer = 0;
      }
      d.free(memory, bytes);
      memory = 0;
    }
  }

  static final class Image implements AutoCloseable {
    final FoundationDevice d;
    final int w, h, levels;
    long image, memory, view, bytes;

    Image(FoundationDevice d, int w, int h, int levels, int format, int usage, int aspect) {
      this.d = d;
      this.w = w;
      this.h = h;
      this.levels = levels;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var ci =
            VkImageCreateInfo.calloc(s)
                .sType$Default()
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format)
                .mipLevels(levels)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(usage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        ci.extent().set(w, h, 1);
        var out = s.mallocLong(1);
        check(vkCreateImage(d.device, ci, null, out), "image");
        image = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetImageMemoryRequirements(d.device, image, req);
        bytes = req.size();
        memory = d.allocate(req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        check(vkBindImageMemory(d.device, image, memory, 0), "image memory");
        var vi =
            VkImageViewCreateInfo.calloc(s)
                .sType$Default()
                .image(image)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(format);
        vi.subresourceRange().aspectMask(aspect).levelCount(levels).layerCount(1);
        check(vkCreateImageView(d.device, vi, null, out), "image view");
        view = out.get(0);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      if (view != 0) {
        vkDestroyImageView(d.device, view, null);
        view = 0;
      }
      if (image != 0) {
        vkDestroyImage(d.device, image, null);
        image = 0;
      }
      d.free(memory, bytes);
      memory = 0;
    }
  }

  abstract static class Sampled extends Resource {
    Image color;
    long sampler, set;

    Sampled(FoundationDevice d, Ref ref) {
      super(d, ref, 0);
    }

    Sampled(FoundationDevice d, Meta meta) {
      super(d, meta);
    }

    void descriptor(boolean linear, boolean repeat) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        int filter = linear ? VK_FILTER_LINEAR : VK_FILTER_NEAREST,
            wrap = repeat ? VK_SAMPLER_ADDRESS_MODE_REPEAT : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        var out = s.mallocLong(1);
        check(
            vkCreateSampler(
                d.device,
                VkSamplerCreateInfo.calloc(s)
                    .sType$Default()
                    .magFilter(filter)
                    .minFilter(filter)
                    .mipmapMode(
                        linear ? VK_SAMPLER_MIPMAP_MODE_LINEAR : VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(wrap)
                    .addressModeV(wrap)
                    .addressModeW(wrap)
                    .maxLod(color.levels - 1),
                null,
                out),
            "sampler");
        sampler = out.get(0);
        set = d.raster.imageSet(color.view, sampler);
      }
    }

    public void close() {
      if (set != 0) {
        vkFreeDescriptorSets(d.device, d.raster.texturePool, set);
        set = 0;
      }
      if (sampler != 0) {
        vkDestroySampler(d.device, sampler, null);
        sampler = 0;
      }
      if (color != null) {
        color.close();
        color = null;
      }
    }
  }

  static final class Texture extends Sampled {
    FoundationFrame.Texture source;
    final boolean cutout;

    Texture(FoundationDevice d, FoundationFrame.Texture t) {
      super(d, t.ref);
      source = t;
      cutout = t.binaryAlpha && !t.linear;
      try {
        color =
            new Image(
                d,
                t.width,
                t.height,
                t.levelCount(),
                VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT);
        descriptor(t.linear, t.repeat);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    void upload(VkCommandBuffer cmd, Buffer staging) {
      int start = staging.mapped.position();
      source.copyTo(staging.mapped);
      try (MemoryStack s = MemoryStack.stackPush()) {
        imageBarrier(
            cmd,
            s,
            color,
            VK_IMAGE_LAYOUT_UNDEFINED,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            0,
            VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT);
        var copies = VkBufferImageCopy.calloc(color.levels, s);
        int w = color.w, h = color.h, offset = start;
        for (int i = 0; i < color.levels; i++) {
          var c = copies.get(i).bufferOffset(offset);
          c.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(i).layerCount(1);
          c.imageExtent().set(w, h, 1);
          offset += w * h * 4;
          w = Math.max(1, w / 2);
          h = Math.max(1, h / 2);
        }
        vkCmdCopyBufferToImage(
            cmd, staging.buffer, color.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copies);
        imageBarrier(
            cmd,
            s,
            color,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_ACCESS_SHADER_READ_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
      }
      source = null;
    }
  }

  static final class Mesh extends Resource {
    Buffer vertices;
    FoundationFrame.Mesh source;

    Mesh(FoundationDevice d, FoundationFrame.Mesh m) {
      super(d, m.ref, m.vertices);
      source = m;
      vertices =
          new Buffer(
              d,
              m.bytes(),
              VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_VERTEX_BUFFER_BIT,
              false);
    }

    void upload(VkCommandBuffer cmd, Buffer staging) {
      int offset = staging.mapped.position();
      source.copyTo(staging.mapped);
      try (MemoryStack s = MemoryStack.stackPush()) {
        vkCmdCopyBuffer(
            cmd,
            staging.buffer,
            vertices.buffer,
            VkBufferCopy.calloc(1, s).srcOffset(offset).dstOffset(0).size(source.bytes()));
        var b =
            VkBufferMemoryBarrier.calloc(1, s)
                .sType$Default()
                .buffer(vertices.buffer)
                .offset(0)
                .size(VK_WHOLE_SIZE)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_VERTEX_ATTRIBUTE_READ_BIT);
        vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_VERTEX_INPUT_BIT,
            0,
            null,
            b,
            null);
      }
      source = null;
    }

    public void close() {
      if (vertices != null) {
        vertices.close();
        vertices = null;
      }
      source = null;
    }
  }

  static final class Target extends Sampled {
    Image depth;
    long framebuffer, depthSet;
    boolean ready, spriteCutout;
    long contentVersion;

    Target(FoundationDevice d, FoundationFrame.Target t) {
      super(d, meta(t));
      try (MemoryStack s = MemoryStack.stackPush()) {
        color =
            new Image(
                d,
                t.width(),
                t.height(),
                1,
                VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                    | VK_IMAGE_USAGE_SAMPLED_BIT
                    | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                    | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT);
        depth =
            new Image(
                d,
                t.width(),
                t.height(),
                1,
                d.raster.depthFormat,
                VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                    | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                    | VK_IMAGE_USAGE_TRANSFER_DST_BIT
                    | (d.raster.sampledDepth ? VK_IMAGE_USAGE_SAMPLED_BIT : 0),
                FoundationDepth.aspects(d.raster.depthFormat));
        var out = s.mallocLong(1);
        check(
            vkCreateFramebuffer(
                d.device,
                VkFramebufferCreateInfo.calloc(s)
                    .sType$Default()
                    .renderPass(d.raster.renderPass)
                    .pAttachments(s.longs(color.view, depth.view))
                    .width(t.width())
                    .height(t.height())
                    .layers(1),
                null,
                out),
            "private framebuffer");
        framebuffer = out.get(0);
        descriptor(t.linear(), false);
        if (d.raster.sampledDepth && !t.linear()) depthSet = d.raster.imageSet(depth.view, sampler);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    void upload(VkCommandBuffer cmd, Buffer staging) {}

    public void close() {
      if (depthSet != 0) {
        vkFreeDescriptorSets(d.device, d.raster.texturePool, depthSet);
        depthSet = 0;
      }
      if (framebuffer != 0) {
        vkDestroyFramebuffer(d.device, framebuffer, null);
        framebuffer = 0;
      }
      if (depth != null) {
        depth.close();
        depth = null;
      }
      super.close();
    }
  }

  static void imageBarrier(
      VkCommandBuffer cmd,
      MemoryStack s,
      Image im,
      int from,
      int to,
      int srcAccess,
      int dstAccess,
      int srcStage,
      int dstStage) {
    var b =
        VkImageMemoryBarrier.calloc(1, s)
            .sType$Default()
            .image(im.image)
            .oldLayout(from)
            .newLayout(to)
            .srcAccessMask(srcAccess)
            .dstAccessMask(dstAccess)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
    b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(im.levels).layerCount(1);
    vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, null, null, b);
  }
}
