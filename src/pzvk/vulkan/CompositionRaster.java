// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Vulkan-owned screen attachment; only buffers are shared with the legacy window. */
final class CompositionRaster implements AutoCloseable {
  final ModelInterop context;
  long pass, vertex;

  CompositionRaster(ModelInterop context) {
    this.context = context;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var attachment =
          VkAttachmentDescription.calloc(1, s)
              .format(VK_FORMAT_R8G8B8A8_UNORM)
              .samples(VK_SAMPLE_COUNT_1_BIT)
              .loadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
              .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
              .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
              .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
              .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
              .finalLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
      var color =
          VkAttachmentReference.calloc(1, s)
              .attachment(0)
              .layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
      var sub =
          VkSubpassDescription.calloc(1, s)
              .pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
              .colorAttachmentCount(1)
              .pColorAttachments(color);
      var dep =
          VkSubpassDependency.calloc(1, s)
              .srcSubpass(0)
              .dstSubpass(VK_SUBPASS_EXTERNAL)
              .srcStageMask(VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT)
              .dstStageMask(VK_PIPELINE_STAGE_TRANSFER_BIT)
              .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
              .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
      check(
          vkCreateRenderPass(
              context.device,
              VkRenderPassCreateInfo.calloc(s)
                  .sType$Default()
                  .pAttachments(attachment)
                  .pSubpasses(sub)
                  .pDependencies(dep),
              null,
              out),
          "composition pass");
      pass = out.get(0);
      vertex =
          module(
              NativeModelProgram.compileStage(
                  """
                  #version 450
                  layout(set=0,binding=2,std140) readonly buffer Parameters { layout(offset=1088) mat4 screenMVP; layout(offset=1152) vec4 vertices[4]; };
                  layout(location=0) out vec2 vUV;
                  const int corners[6]=int[6](0,1,2,0,2,3);
                  void main(){vec4 p=vertices[corners[gl_VertexIndex]];gl_Position=screenMVP*vec4(p.xy,0,1);vUV=p.zw;}
                  """,
                  org.lwjgl.util.shaderc.Shaderc.shaderc_vertex_shader));
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  long module(byte[] code) {
    ByteBuffer bytes = MemoryUtil.memAlloc(code.length);
    try (MemoryStack s = MemoryStack.stackPush()) {
      bytes.put(code).flip();
      var out = s.mallocLong(1);
      check(
          vkCreateShaderModule(
              context.device,
              VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(bytes),
              null,
              out),
          "composition shader");
      return out.get(0);
    } finally {
      MemoryUtil.memFree(bytes);
    }
  }

  long pipeline(CompositionProgram program, long layout) {
    long fragment = module(program.code);
    try (MemoryStack s = MemoryStack.stackPush()) {
      var stages = VkPipelineShaderStageCreateInfo.calloc(2, s);
      stages
          .get(0)
          .sType$Default()
          .stage(VK_SHADER_STAGE_VERTEX_BIT)
          .module(vertex)
          .pName(s.UTF8("main"));
      stages
          .get(1)
          .sType$Default()
          .stage(VK_SHADER_STAGE_FRAGMENT_BIT)
          .module(fragment)
          .pName(s.UTF8("main"));
      var vi = VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default();
      var ia =
          VkPipelineInputAssemblyStateCreateInfo.calloc(s)
              .sType$Default()
              .topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
      var vp =
          VkPipelineViewportStateCreateInfo.calloc(s)
              .sType$Default()
              .viewportCount(1)
              .scissorCount(1);
      var raster =
          VkPipelineRasterizationStateCreateInfo.calloc(s)
              .sType$Default()
              .polygonMode(VK_POLYGON_MODE_FILL)
              .cullMode(VK_CULL_MODE_NONE)
              .frontFace(VK_FRONT_FACE_COUNTER_CLOCKWISE)
              .lineWidth(1);
      var multi =
          VkPipelineMultisampleStateCreateInfo.calloc(s)
              .sType$Default()
              .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
      var blend =
          VkPipelineColorBlendStateCreateInfo.calloc(s)
              .sType$Default()
              .pAttachments(VkPipelineColorBlendAttachmentState.calloc(1, s).colorWriteMask(15));
      var dyn =
          VkPipelineDynamicStateCreateInfo.calloc(s)
              .sType$Default()
              .pDynamicStates(s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
      var ci =
          VkGraphicsPipelineCreateInfo.calloc(1, s)
              .sType$Default()
              .pStages(stages)
              .pVertexInputState(vi)
              .pInputAssemblyState(ia)
              .pViewportState(vp)
              .pRasterizationState(raster)
              .pMultisampleState(multi)
              .pColorBlendState(blend)
              .pDynamicState(dyn)
              .layout(layout)
              .renderPass(pass)
              .subpass(0)
              .basePipelineIndex(-1);
      var out = s.mallocLong(1);
      check(
          vkCreateGraphicsPipelines(context.device, context.pipelineCacheHandle(), ci, null, out),
          "composition graphics");
      return out.get(0);
    } finally {
      vkDestroyShaderModule(context.device, fragment, null);
    }
  }

  final class Target implements AutoCloseable {
    final int w, h;
    long image, memory, view, fbo;

    Target(int w, int h) {
      this.w = w;
      this.h = h;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        var info =
            VkImageCreateInfo.calloc(s)
                .sType$Default()
                .imageType(VK_IMAGE_TYPE_2D)
                .format(VK_FORMAT_R8G8B8A8_UNORM)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(
                    VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                        | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                        | VK_IMAGE_USAGE_SAMPLED_BIT)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE);
        info.extent().set(w, h, 1);
        check(vkCreateImage(context.device, info, null, out), "composition image");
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
        if (type < 0) throw new UnsupportedOperationException("Composition memory");
        check(
            vkAllocateMemory(
                context.device,
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .allocationSize(req.size())
                    .memoryTypeIndex(type),
                null,
                out),
            "composition memory");
        memory = out.get(0);
        check(vkBindImageMemory(context.device, image, memory, 0), "composition bind");
        var iv =
            VkImageViewCreateInfo.calloc(s)
                .sType$Default()
                .image(image)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(VK_FORMAT_R8G8B8A8_UNORM);
        iv.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
        check(vkCreateImageView(context.device, iv, null, out), "composition view");
        view = out.get(0);
        check(
            vkCreateFramebuffer(
                context.device,
                VkFramebufferCreateInfo.calloc(s)
                    .sType$Default()
                    .renderPass(pass)
                    .pAttachments(s.longs(view))
                    .width(w)
                    .height(h)
                    .layers(1),
                null,
                out),
            "composition framebuffer");
        fbo = out.get(0);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    void draw(VkCommandBuffer cmd, long pipeline, long layout, long set, long output) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        var begin =
            VkRenderPassBeginInfo.calloc(s).sType$Default().renderPass(pass).framebuffer(fbo);
        begin.renderArea().extent().set(w, h);
        vkCmdBeginRenderPass(cmd, begin, VK_SUBPASS_CONTENTS_INLINE);
        vkCmdSetViewport(
            cmd, 0, VkViewport.calloc(1, s).x(0).y(0).width(w).height(h).minDepth(0).maxDepth(1));
        var sc = VkRect2D.calloc(1, s);
        sc.extent().set(w, h);
        vkCmdSetScissor(cmd, 0, sc);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
        vkCmdBindDescriptorSets(
            cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, layout, 0, s.longs(set), null);
        vkCmdDraw(cmd, 6, 1, 0, 0);
        vkCmdEndRenderPass(cmd);
        if (output == 0) return;
        var copy = VkBufferImageCopy.calloc(1, s);
        copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        copy.imageExtent().set(w, h, 1);
        vkCmdCopyImageToBuffer(cmd, image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, output, copy);
      }
    }

    public void close() {
      if (fbo != 0) vkDestroyFramebuffer(context.device, fbo, null);
      if (view != 0) vkDestroyImageView(context.device, view, null);
      if (image != 0) vkDestroyImage(context.device, image, null);
      if (memory != 0) vkFreeMemory(context.device, memory, null);
      fbo = view = image = memory = 0;
    }
  }

  public void close() {
    if (vertex != 0) vkDestroyShaderModule(context.device, vertex, null);
    if (pass != 0) vkDestroyRenderPass(context.device, pass, null);
    vertex = pass = 0;
  }
}
