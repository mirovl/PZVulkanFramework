// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.util.shaderc.Shaderc.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.io.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** AMD FSR 1.0.2, FP32 EASU followed by RCAS. All images are private to Vulkan. */
final class Fsr implements AutoCloseable {
  final ModelInterop context;
  long layout, pipelineLayout, pool, easu, rcas, sampler;

  Fsr(ModelInterop context) {
    this.context = context;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var count = s.ints(0);
      vkGetPhysicalDeviceQueueFamilyProperties(context.physical, count, null);
      var families = VkQueueFamilyProperties.calloc(count.get(0), s);
      vkGetPhysicalDeviceQueueFamilyProperties(context.physical, count, families);
      if ((families.get(context.family).queueFlags() & VK_QUEUE_COMPUTE_BIT) == 0)
        throw new UnsupportedOperationException("FSR requires a compute-capable graphics queue");
      var bindings = VkDescriptorSetLayoutBinding.calloc(4, s);
      int[] types = {
        VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
        VK_DESCRIPTOR_TYPE_STORAGE_IMAGE,
        VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER,
        VK_DESCRIPTOR_TYPE_STORAGE_BUFFER
      };
      for (int i = 0; i < 4; i++)
        bindings
            .get(i)
            .binding(i)
            .descriptorCount(1)
            .descriptorType(types[i])
            .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
      var out = s.mallocLong(1);
      check(
          vkCreateDescriptorSetLayout(
              context.device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings),
              null,
              out),
          "FSR descriptor layout");
      layout = out.get(0);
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
                  .pSetLayouts(s.longs(layout))
                  .pPushConstantRanges(push),
              null,
              out),
          "FSR pipeline layout");
      pipelineLayout = out.get(0);
      var sizes = VkDescriptorPoolSize.calloc(3, s);
      sizes.get(0).type(types[0]).descriptorCount(4);
      sizes.get(1).type(types[1]).descriptorCount(2);
      sizes.get(2).type(types[3]).descriptorCount(2);
      check(
          vkCreateDescriptorPool(
              context.device,
              VkDescriptorPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                  .maxSets(2)
                  .pPoolSizes(sizes),
              null,
              out),
          "FSR pool");
      pool = out.get(0);
      check(
          vkCreateSampler(
              context.device,
              VkSamplerCreateInfo.calloc(s)
                  .sType$Default()
                  .magFilter(VK_FILTER_LINEAR)
                  .minFilter(VK_FILTER_LINEAR)
                  .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                  .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                  .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                  .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                  .maxLod(0),
              null,
              out),
          "FSR sampler");
      sampler = out.get(0);
      easu = pipeline(shader(false));
      rcas = pipeline(shader(true));
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  static String shader(boolean sharpen) {
    String common =
        """
        #version 450
        #define A_GPU 1
        #define A_GLSL 1
        """
            + resource("ffx_a.h")
            + "\n#define "
            + (sharpen ? "FSR_RCAS_F" : "FSR_EASU_F")
            + " 1\n"
            + resource("ffx_fsr1.h")
            + """
            layout(local_size_x=8,local_size_y=8) in;
            layout(push_constant) uniform Params { vec4 sizes; vec4 tuning; } p;
            layout(set=0,binding=0) uniform sampler2D inputImage;
            layout(set=0,binding=1,rgba8) uniform writeonly image2D easuImage;
            layout(set=0,binding=2) uniform sampler2D sharpImage;
            layout(set=0,binding=3,std430) writeonly buffer Output { uint pixels[]; };
            """;
    return common
        + (sharpen
            ? """
            AF4 FsrRcasLoadF(ASU2 q){return texelFetch(sharpImage,clamp(q,ivec2(0),ivec2(p.sizes.zw)-1),0);}
            void FsrRcasInputF(inout AF1 r,inout AF1 g,inout AF1 b){}
            void main(){uvec2 q=gl_GlobalInvocationID.xy;if(any(greaterThanEqual(q,uvec2(p.sizes.zw))))return;
             vec3 c;
             if(p.tuning.x<=0.0)c=FsrRcasLoadF(ivec2(q)).rgb;
             else {uvec4 con;FsrRcasCon(con,2.0*(1.0-p.tuning.x));FsrRcasF(c.r,c.g,c.b,q,con);}
             pixels[q.y*uint(p.sizes.z)+q.x]=packUnorm4x8(vec4(clamp(c,0.0,1.0),1.0));}
            """
            : """
            AF4 FsrEasuRF(AF2 uv){return textureGather(inputImage,uv,0);}
            AF4 FsrEasuGF(AF2 uv){return textureGather(inputImage,uv,1);}
            AF4 FsrEasuBF(AF2 uv){return textureGather(inputImage,uv,2);}
            void main(){uvec2 q=gl_GlobalInvocationID.xy;if(any(greaterThanEqual(q,uvec2(p.sizes.zw))))return;
             uvec4 c0,c1,c2,c3;FsrEasuCon(c0,c1,c2,c3,p.sizes.x,p.sizes.y,p.sizes.x,p.sizes.y,p.sizes.z,p.sizes.w);
             vec3 c;FsrEasuF(c,q,c0,c1,c2,c3);imageStore(easuImage,ivec2(q),vec4(clamp(c,0.0,1.0),1.0));}
            """);
  }

  static String resource(String name) {
    try (var in = Fsr.class.getResourceAsStream("fsr1/" + name)) {
      if (in == null) throw new IOException(name);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("Missing pinned FSR source", e);
    }
  }

  static byte[] compile(String source) {
    return SpirvCache.getOrCompile(
        "fsr1-fp32",
        shaderc_compute_shader,
        source,
        () -> {
          long compiler = shaderc_compiler_initialize(),
              options = shaderc_compile_options_initialize(),
              result = 0;
          // AMD's portable headers exceed LWJGL's small per-thread stack. Source belongs on the
          // heap.
          ByteBuffer text = MemoryUtil.memUTF8(source, false),
              name = MemoryUtil.memUTF8("fsr1"),
              entry = MemoryUtil.memUTF8("main");
          try {
            shaderc_compile_options_set_target_env(
                options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_1);
            shaderc_compile_options_set_optimization_level(
                options, shaderc_optimization_level_performance);
            result =
                shaderc_compile_into_spv(
                    compiler, text, shaderc_compute_shader, name, entry, options);
            if (result == 0
                || shaderc_result_get_compilation_status(result)
                    != shaderc_compilation_status_success)
              throw new UnsupportedOperationException(
                  result == 0 ? "FSR compiler failed" : shaderc_result_get_error_message(result));
            ByteBuffer bytes = shaderc_result_get_bytes(result);
            if (bytes.remaining() > 1024 * 1024)
              throw new UnsupportedOperationException("FSR SPIR-V budget");
            byte[] copy = new byte[bytes.remaining()];
            bytes.get(copy);
            return copy;
          } finally {
            if (result != 0) shaderc_result_release(result);
            shaderc_compile_options_release(options);
            shaderc_compiler_release(compiler);
            MemoryUtil.memFree(text);
            MemoryUtil.memFree(name);
            MemoryUtil.memFree(entry);
          }
        });
  }

  long pipeline(String source) {
    byte[] code = compile(source);
    ByteBuffer bytes = MemoryUtil.memAlloc(code.length);
    long module = 0;
    try (MemoryStack s = MemoryStack.stackPush()) {
      bytes.put(code).flip();
      var out = s.mallocLong(1);
      check(
          vkCreateShaderModule(
              context.device,
              VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(bytes),
              null,
              out),
          "FSR module");
      module = out.get(0);
      var ci = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().layout(pipelineLayout);
      ci.stage()
          .sType$Default()
          .stage(VK_SHADER_STAGE_COMPUTE_BIT)
          .module(module)
          .pName(s.UTF8("main"));
      check(
          vkCreateComputePipelines(context.device, context.pipelineCacheHandle(), ci, null, out),
          "FSR pipeline");
      return out.get(0);
    } finally {
      if (module != 0) vkDestroyShaderModule(context.device, module, null);
      MemoryUtil.memFree(bytes);
    }
  }

  final class Target implements AutoCloseable {
    final int w, h;
    long image, memory, view, set;
    boolean initialized;

    Target(int w, int h, long sourceView, long output, long outputBytes) {
      this.w = w;
      this.h = h;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        var ci =
            VkImageCreateInfo.calloc(s)
                .sType$Default()
                .imageType(VK_IMAGE_TYPE_2D)
                .format(VK_FORMAT_R8G8B8A8_UNORM)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(VK_IMAGE_USAGE_STORAGE_BIT | VK_IMAGE_USAGE_SAMPLED_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
        ci.extent().set(w, h, 1);
        check(vkCreateImage(context.device, ci, null, out), "FSR intermediate image");
        image = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetImageMemoryRequirements(context.device, image, req);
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
        if (type < 0) throw new UnsupportedOperationException("FSR device memory");
        check(
            vkAllocateMemory(
                context.device,
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .allocationSize(req.size())
                    .memoryTypeIndex(type),
                null,
                out),
            "FSR memory");
        memory = out.get(0);
        check(vkBindImageMemory(context.device, image, memory, 0), "FSR bind");
        var vi =
            VkImageViewCreateInfo.calloc(s)
                .sType$Default()
                .image(image)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(VK_FORMAT_R8G8B8A8_UNORM);
        vi.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
        check(vkCreateImageView(context.device, vi, null, out), "FSR view");
        view = out.get(0);
        check(
            vkAllocateDescriptorSets(
                context.device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(pool)
                    .pSetLayouts(s.longs(layout)),
                out),
            "FSR set");
        set = out.get(0);
        var writes = VkWriteDescriptorSet.calloc(4, s);
        for (int i = 0; i < 3; i++)
          writes
              .get(i)
              .sType$Default()
              .dstSet(set)
              .dstBinding(i)
              .descriptorCount(1)
              .descriptorType(
                  i == 1
                      ? VK_DESCRIPTOR_TYPE_STORAGE_IMAGE
                      : VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .pImageInfo(
                  VkDescriptorImageInfo.calloc(1, s)
                      .sampler(i == 1 ? 0 : sampler)
                      .imageView(i == 0 ? sourceView : view)
                      .imageLayout(VK_IMAGE_LAYOUT_GENERAL));
        writes
            .get(3)
            .sType$Default()
            .dstSet(set)
            .dstBinding(3)
            .descriptorCount(1)
            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
            .pBufferInfo(
                VkDescriptorBufferInfo.calloc(1, s).buffer(output).offset(0).range(outputBytes));
        vkUpdateDescriptorSets(context.device, writes, null);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    void dispatch(VkCommandBuffer cmd, long source, int sw, int sh, float sharpness) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        transition(
            cmd,
            source,
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_IMAGE_LAYOUT_GENERAL,
            VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
            VK_ACCESS_SHADER_READ_BIT);
        transition(
            cmd,
            image,
            initialized ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_UNDEFINED,
            VK_IMAGE_LAYOUT_GENERAL,
            initialized ? VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT : VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            initialized ? VK_ACCESS_SHADER_READ_BIT : 0,
            VK_ACCESS_SHADER_WRITE_BIT);
        vkCmdBindDescriptorSets(
            cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, s.longs(set), null);
        vkCmdPushConstants(
            cmd,
            pipelineLayout,
            VK_SHADER_STAGE_COMPUTE_BIT,
            0,
            s.floats(sw, sh, w, h, sharpness, 0, 0, 0));
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, easu);
        vkCmdDispatch(cmd, (w + 7) / 8, (h + 7) / 8, 1);
        transition(
            cmd,
            image,
            VK_IMAGE_LAYOUT_GENERAL,
            VK_IMAGE_LAYOUT_GENERAL,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            VK_ACCESS_SHADER_WRITE_BIT,
            VK_ACCESS_SHADER_READ_BIT);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_COMPUTE, rcas);
        vkCmdDispatch(cmd, (w + 7) / 8, (h + 7) / 8, 1);
        initialized = true;
      }
    }

    public void close() {
      if (set != 0) vkFreeDescriptorSets(context.device, pool, set);
      if (view != 0) vkDestroyImageView(context.device, view, null);
      if (image != 0) vkDestroyImage(context.device, image, null);
      if (memory != 0) vkFreeMemory(context.device, memory, null);
      set = view = image = memory = 0;
    }
  }

  static void transition(
      VkCommandBuffer cmd, long image, int old, int next, int from, int to, int src, int dst) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var b =
          VkImageMemoryBarrier.calloc(1, s)
              .sType$Default()
              .image(image)
              .oldLayout(old)
              .newLayout(next)
              .srcAccessMask(src)
              .dstAccessMask(dst)
              .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
      b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
      vkCmdPipelineBarrier(cmd, from, to, 0, null, null, b);
    }
  }

  public void close() {
    if (easu != 0) vkDestroyPipeline(context.device, easu, null);
    if (rcas != 0) vkDestroyPipeline(context.device, rcas, null);
    if (sampler != 0) vkDestroySampler(context.device, sampler, null);
    if (pool != 0) vkDestroyDescriptorPool(context.device, pool, null);
    if (pipelineLayout != 0) vkDestroyPipelineLayout(context.device, pipelineLayout, null);
    if (layout != 0) vkDestroyDescriptorSetLayout(context.device, layout, null);
    easu = rcas = sampler = pool = pipelineLayout = layout = 0;
  }
}
