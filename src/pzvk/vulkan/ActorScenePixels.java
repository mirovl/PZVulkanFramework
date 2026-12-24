// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Model-only color grid. Coverage/depth/stencil and unchanged background remain exact. */
final class ActorScenePixels implements AutoCloseable {
  final ModelInterop context;
  long descriptors, layout, pool, pipeline;
  private static final String SOURCE =
      """
      #version 450
      layout(local_size_x=8,local_size_y=8) in;
      layout(set=0,binding=0,rgba8) uniform writeonly image2D outputImage;
      layout(set=0,binding=1,std430) readonly buffer Before { uint pixels[]; } beforeImage;
      layout(set=0,binding=2,std430) readonly buffer After { uint pixels[]; } afterImage;
      layout(push_constant) uniform Region { int width;int height;int originX;int originY; int sx;int sy;int sw;int sh; } area;
      void main(){ivec2 local=ivec2(gl_GlobalInvocationID.xy);if(local.x>=area.sw||local.y>=area.sh)return;ivec2 p=local+ivec2(area.sx,area.sy);
       int at=local.y*area.sw+local.x;uint current=afterImage.pixels[at];
       // The fixed grid uses destination coordinates, so cropped model bounds cannot shift it.
       ivec2 q=((local+ivec2(area.originX,area.originY))/2)*2-ivec2(area.originX,area.originY);
       bool covered=all(greaterThanEqual(q,ivec2(0)))&&all(lessThan(q+1,ivec2(area.sw,area.sh)));
       if(covered){for(int y=0;y<2;y++)for(int x=0;x<2;x++){int i=(q.y+y)*area.sw+q.x+x;covered=covered&&(beforeImage.pixels[i]!=afterImage.pixels[i])&&((afterImage.pixels[i]&0xff000000u)==(current&0xff000000u));}}
       // Never spread a model onto untouched tiles or across an occluding edge. Keep
       // each pixel's alpha: changing it would change later sprite/atlas composition.
       if(covered){uint sampleColor=afterImage.pixels[(q.y+1)*area.sw+q.x+1];current=(current&0xff000000u)|(sampleColor&0x00ffffffu);}
       imageStore(outputImage,p,unpackUnorm4x8(current));
      }
      """;

  ActorScenePixels(ModelInterop context) {
    this.context = context;
    long module = 0;
    ByteBuffer bytes = null;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var bindings = VkDescriptorSetLayoutBinding.calloc(3, s);
      for (int i = 0; i < 3; i++)
        bindings
            .get(i)
            .binding(i)
            .descriptorType(
                i == 0 ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE : VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
            .descriptorCount(1)
            .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
      var out = s.mallocLong(1);
      check(
          vkCreateDescriptorSetLayout(
              context.device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings),
              null,
              out),
          "model pixels descriptors");
      descriptors = out.get(0);
      var push =
          VkPushConstantRange.calloc(1, s)
              .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
              .offset(0)
              .size(32);
      check(
          vkCreatePipelineLayout(
              context.device,
              VkPipelineLayoutCreateInfo.calloc(s)
                  .sType$Default()
                  .pSetLayouts(s.longs(descriptors))
                  .pPushConstantRanges(push),
              null,
              out),
          "model pixels layout");
      layout = out.get(0);
      var sizes = VkDescriptorPoolSize.calloc(2, s);
      sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE).descriptorCount(context.slotLimit);
      sizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(context.slotLimit * 2);
      check(
          vkCreateDescriptorPool(
              context.device,
              VkDescriptorPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                  .maxSets(context.slotLimit)
                  .pPoolSizes(sizes),
              null,
              out),
          "model pixels pool");
      pool = out.get(0);
      byte[] code =
          NativeModelProgram.compileStage(
              SOURCE, org.lwjgl.util.shaderc.Shaderc.shaderc_compute_shader);
      bytes = MemoryUtil.memAlloc(code.length);
      bytes.put(code).flip();
      check(
          vkCreateShaderModule(
              context.device,
              VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(bytes),
              null,
              out),
          "model pixels shader");
      module = out.get(0);
      var info = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().layout(layout);
      info.stage()
          .sType$Default()
          .stage(VK_SHADER_STAGE_COMPUTE_BIT)
          .module(module)
          .pName(s.UTF8("main"));
      check(
          vkCreateComputePipelines(context.device, context.pipelineCacheHandle(), info, null, out),
          "model pixels pipeline");
      pipeline = out.get(0);
    } catch (Throwable e) {
      close();
      throw e;
    } finally {
      if (module != 0) vkDestroyShaderModule(context.device, module, null);
      if (bytes != null) MemoryUtil.memFree(bytes);
    }
  }

  final class Region implements AutoCloseable {
    final ActorSceneRaster target;
    Buffer before, after;
    long set;

    Region(ActorSceneRaster target) {
      this.target = target;
      try (MemoryStack s = MemoryStack.stackPush()) {
        // Pixelized runs are bounded to 128*128 pixels even inside a larger batch.
        before = new Buffer(128L * 128L * 4);
        after = new Buffer(before.size);
        var out = s.mallocLong(1);
        check(
            vkAllocateDescriptorSets(
                context.device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(pool)
                    .pSetLayouts(s.longs(descriptors)),
                out),
            "model pixels set");
        set = out.get(0);
        var writes = VkWriteDescriptorSet.calloc(3, s);
        writes
            .get(0)
            .sType$Default()
            .dstSet(set)
            .dstBinding(0)
            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_IMAGE)
            .descriptorCount(1)
            .pImageInfo(
                VkDescriptorImageInfo.calloc(1, s)
                    .imageView(target.colorView())
                    .imageLayout(VK_IMAGE_LAYOUT_GENERAL));
        for (int i = 1; i < 3; i++) {
          Buffer b = i == 1 ? before : after;
          writes
              .get(i)
              .sType$Default()
              .dstSet(set)
              .dstBinding(i)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .pBufferInfo(VkDescriptorBufferInfo.calloc(1, s).buffer(b.buffer).range(b.size));
        }
        vkUpdateDescriptorSets(context.device, writes, null);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    void copy(VkCommandBuffer cmd, Buffer buffer, int x, int y, int w, int h) {
      if (x < 0
          || y < 0
          || w < 1
          || h < 1
          || x + w > target.width()
          || y + h > target.height()
          || (long) w * h * 4 > buffer.size) throw new IllegalArgumentException("Pixel run bounds");
      try (MemoryStack s = MemoryStack.stackPush()) {
        var region = VkBufferImageCopy.calloc(1, s);
        region.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        region.imageOffset().set(x, y, 0);
        region.imageExtent().set(w, h, 1);
        vkCmdCopyImageToBuffer(
            cmd, target.colorImage(), VK_IMAGE_LAYOUT_GENERAL, buffer.buffer, region);
      }
    }

    void capture(VkCommandBuffer cmd) {
      capture(cmd, 0, 0, target.width(), target.height());
    }

    void capture(VkCommandBuffer cmd, int x, int y, int w, int h) {
      memory(
          cmd,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
          VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
      copy(cmd, before, x, y, w, h);
      memory(
          cmd,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
          VK_ACCESS_TRANSFER_READ_BIT,
          VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
    }

    void apply(VkCommandBuffer cmd, int x, int y) {
      apply(cmd, x, y, 0, 0, target.width(), target.height());
    }

    void apply(VkCommandBuffer cmd, int x, int y, int sx, int sy, int sw, int sh) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        memory(
            cmd,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
            VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
        copy(cmd, after, sx, sy, sw, sh);
        memory(
            cmd,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
        vkCmdBindDescriptorSets(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, layout, 0, s.longs(set), null);
        vkCmdPushConstants(
            cmd,
            layout,
            VK_SHADER_STAGE_COMPUTE_BIT,
            0,
            s.ints(target.width(), target.height(), x + sx, y + sy, sx, sy, sw, sh));
        vkCmdDispatch(cmd, (sw + 7) / 8, (sh + 7) / 8, 1);
      }
    }

    public void close() {
      if (set != 0) {
        vkFreeDescriptorSets(context.device, pool, set);
        set = 0;
      }
      if (before != null) {
        before.close();
        before = null;
      }
      if (after != null) {
        after.close();
        after = null;
      }
    }
  }

  private final class Buffer implements AutoCloseable {
    final long size;
    long buffer, memory;

    Buffer(long size) {
      this.size = size;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        check(
            vkCreateBuffer(
                context.device,
                VkBufferCreateInfo.calloc(s)
                    .sType$Default()
                    .size(size)
                    .usage(VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
                null,
                out),
            "model pixels buffer");
        buffer = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetBufferMemoryRequirements(context.device, buffer, req);
        var props = VkPhysicalDeviceMemoryProperties.calloc(s);
        vkGetPhysicalDeviceMemoryProperties(context.physical, props);
        int type = -1;
        for (int i = 0; i < props.memoryTypeCount(); i++)
          if ((req.memoryTypeBits() & (1 << i)) != 0
              && (props.memoryTypes(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
                  != 0) {
            type = i;
            break;
          }
        if (type < 0) throw new UnsupportedOperationException("Model pixel memory");
        check(
            vkAllocateMemory(
                context.device,
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .allocationSize(req.size())
                    .memoryTypeIndex(type),
                null,
                out),
            "model pixels memory");
        memory = out.get(0);
        check(vkBindBufferMemory(context.device, buffer, memory, 0), "model pixels bind");
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      if (buffer != 0) vkDestroyBuffer(context.device, buffer, null);
      if (memory != 0) vkFreeMemory(context.device, memory, null);
      buffer = memory = 0;
    }
  }

  private static void memory(VkCommandBuffer cmd, int src, int dst, int access, int next) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      vkCmdPipelineBarrier(
          cmd,
          src,
          dst,
          0,
          VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(access).dstAccessMask(next),
          null,
          null);
    }
  }

  public void close() {
    if (pipeline != 0) vkDestroyPipeline(context.device, pipeline, null);
    if (pool != 0) vkDestroyDescriptorPool(context.device, pool, null);
    if (layout != 0) vkDestroyPipelineLayout(context.device, layout, null);
    if (descriptors != 0) vkDestroyDescriptorSetLayout(context.device, descriptors, null);
    pipeline = pool = layout = descriptors = 0;
  }
}
