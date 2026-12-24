// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.FoundationDevice.check;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * RGBA + sampled depth -> owned Vulkan destination. No GL, readback, resampling, or destination
 * import/export. Only certified opaque/cutout snapshots enter here.
 */
final class FoundationSpriteRaster implements AutoCloseable {
  final FoundationRaster raster;
  final VkDevice device;
  long layout, pipeline, vert, frag;
  final long renderPass;
  long draws;

  FoundationSpriteRaster(FoundationRaster raster) {
    this(raster, raster.loadPass);
  }

  FoundationSpriteRaster(FoundationRaster raster, long renderPass) {
    this.raster = raster;
    device = raster.d.device;
    this.renderPass = renderPass;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var push = VkPushConstantRange.calloc(1, s).stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT).size(8);
      check(
          vkCreatePipelineLayout(
              device,
              VkPipelineLayoutCreateInfo.calloc(s)
                  .sType$Default()
                  .pSetLayouts(s.longs(raster.textureLayout, raster.textureLayout))
                  .pPushConstantRanges(push),
              null,
              out),
          "sprite layout");
      layout = out.get(0);
      vert = raster.shader("foundation-sprite.vert.spv");
      frag = raster.shader("foundation-sprite.frag.spv");
      var stages = VkPipelineShaderStageCreateInfo.calloc(2, s);
      stages
          .get(0)
          .sType$Default()
          .stage(VK_SHADER_STAGE_VERTEX_BIT)
          .module(vert)
          .pName(s.UTF8("main"));
      stages
          .get(1)
          .sType$Default()
          .stage(VK_SHADER_STAGE_FRAGMENT_BIT)
          .module(frag)
          .pName(s.UTF8("main"));
      var vertex = VkPipelineVertexInputStateCreateInfo.calloc(s).sType$Default();
      var assembly =
          VkPipelineInputAssemblyStateCreateInfo.calloc(s)
              .sType$Default()
              .topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
      var viewport =
          VkPipelineViewportStateCreateInfo.calloc(s)
              .sType$Default()
              .viewportCount(1)
              .scissorCount(1);
      var state =
          VkPipelineRasterizationStateCreateInfo.calloc(s)
              .sType$Default()
              .polygonMode(VK_POLYGON_MODE_FILL)
              .cullMode(VK_CULL_MODE_NONE)
              .frontFace(VK_FRONT_FACE_CLOCKWISE)
              .lineWidth(1);
      var multi =
          VkPipelineMultisampleStateCreateInfo.calloc(s)
              .sType$Default()
              .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
      var depth =
          VkPipelineDepthStencilStateCreateInfo.calloc(s)
              .sType$Default()
              .depthTestEnable(true)
              .depthWriteEnable(true)
              .depthCompareOp(VK_COMPARE_OP_LESS);
      // Alpha is already proven binary. Blending it again is unnecessary; partial alpha is rejected
      // upstream.
      var attachment = VkPipelineColorBlendAttachmentState.calloc(1, s).colorWriteMask(15);
      var blend =
          VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(attachment);
      var dynamic =
          VkPipelineDynamicStateCreateInfo.calloc(s)
              .sType$Default()
              .pDynamicStates(s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR));
      var ci =
          VkGraphicsPipelineCreateInfo.calloc(1, s)
              .sType$Default()
              .pStages(stages)
              .pVertexInputState(vertex)
              .pInputAssemblyState(assembly)
              .pViewportState(viewport)
              .pRasterizationState(state)
              .pMultisampleState(multi)
              .pDepthStencilState(depth)
              .pColorBlendState(blend)
              .pDynamicState(dynamic)
              .layout(layout)
              .renderPass(renderPass)
              .basePipelineIndex(-1);
      check(vkCreateGraphicsPipelines(device, 0, ci, null, out), "sprite pipeline");
      pipeline = out.get(0);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  void record(
      VkCommandBuffer cmd,
      FoundationResources.Target dest,
      FoundationResources.Target source,
      int x,
      int y) {
    recordExternal(
        cmd,
        dest.framebuffer,
        dest.color.w,
        dest.color.h,
        source,
        x,
        y,
        0,
        0,
        dest.color.w,
        dest.color.h);
  }

  // Caller retains the sprite lease until this external queue's fence completes.
  void recordExternal(
      VkCommandBuffer cmd,
      long framebuffer,
      int dw,
      int dh,
      FoundationResources.Target source,
      int x,
      int y,
      int sx,
      int sy,
      int sw,
      int sh) {
    int left = Math.max(Math.max(0, x), sx),
        bottom = Math.max(Math.max(0, y), sy),
        right = Math.min(Math.min(dw, x + source.color.w), sx + sw),
        top = Math.min(Math.min(dh, y + source.color.h), sy + sh);
    if (right <= left || top <= bottom) return;
    try (MemoryStack s = MemoryStack.stackPush()) {
      depthBarrier(cmd, s, source, true);
      var begin =
          VkRenderPassBeginInfo.calloc(s)
              .sType$Default()
              .renderPass(renderPass)
              .framebuffer(framebuffer);
      // Legacy adapter initializes only this ROI, never the rest of the private canvas.
      begin.renderArea().offset().set(left, bottom);
      begin.renderArea().extent().set(right - left, top - bottom);
      vkCmdBeginRenderPass(cmd, begin, VK_SUBPASS_CONTENTS_INLINE);
      vkCmdSetViewport(
          cmd, 0, VkViewport.calloc(1, s).width(dw).height(dh).minDepth(0).maxDepth(1));
      var scissor = VkRect2D.calloc(1, s);
      scissor.offset().set(left, bottom);
      scissor.extent().set(right - left, top - bottom);
      vkCmdSetScissor(cmd, 0, scissor);
      vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
      vkCmdBindDescriptorSets(
          cmd,
          VK_PIPELINE_BIND_POINT_GRAPHICS,
          layout,
          0,
          s.longs(source.set, source.depthSet),
          null);
      vkCmdPushConstants(cmd, layout, VK_SHADER_STAGE_FRAGMENT_BIT, 0, s.ints(x, y));
      vkCmdDraw(cmd, 3, 1, 0, 0);
      vkCmdEndRenderPass(cmd);
      depthBarrier(cmd, s, source, false);
      draws++;
    }
  }

  static void depthBarrier(
      VkCommandBuffer cmd, MemoryStack s, FoundationResources.Target source, boolean sample) {
    var b =
        VkImageMemoryBarrier.calloc(1, s)
            .sType$Default()
            .image(source.depth.image)
            .oldLayout(
                sample
                    ? VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL
                    : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL)
            .newLayout(
                sample
                    ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL
                    : VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
            .srcAccessMask(
                sample
                    ? VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT
                    : VK_ACCESS_SHADER_READ_BIT)
            .dstAccessMask(
                sample
                    ? VK_ACCESS_SHADER_READ_BIT
                    : VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
    b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT).levelCount(1).layerCount(1);
    vkCmdPipelineBarrier(
        cmd,
        sample ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT,
        sample ? VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT : VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        0,
        null,
        null,
        b);
  }

  public void close() {
    if (pipeline != 0) vkDestroyPipeline(device, pipeline, null);
    if (layout != 0) vkDestroyPipelineLayout(device, layout, null);
    if (vert != 0) vkDestroyShaderModule(device, vert, null);
    if (frag != 0) vkDestroyShaderModule(device, frag, null);
    pipeline = layout = vert = frag = 0;
  }
}
