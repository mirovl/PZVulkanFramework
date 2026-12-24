// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Resident chunk consumer. Borrows the SAME private attachments as actor geometry. No scene import,
 * export, CPU pixel read or GL call exists in this raster.
 */
final class WorldChunkRaster implements AutoCloseable {
  final FoundationDevice foundation;
  final VkDevice device;
  final long renderPass, framebuffer;
  final int w, h;
  long descriptorLayout, descriptorPool, pipelineLayout, vert, frag;
  FoundationResources.Buffer vertices;
  final Map<PipelineKey, Long> pipelines = new HashMap<>();
  final Map<Integer, Long> samplers = new HashMap<>();
  final List<Long> sets = new ArrayList<>();

  record Draw(
      ChunkStore.Entry entry, WorldTileDraw quad, float[] matrix, int alphaFunc, float alphaRef) {}

  record PipelineKey(
      boolean blend,
      int src,
      int dst,
      int srcA,
      int dstA,
      int equation,
      int mask,
      boolean depthTest,
      boolean depthWrite,
      int depthFunc) {}

  WorldChunkRaster(FoundationDevice d, ActorSceneRaster target) {
    foundation = d;
    device = d.device;
    renderPass = target.passHandle();
    framebuffer = target.framebufferHandle();
    w = target.width();
    h = target.height();
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var bindings = VkDescriptorSetLayoutBinding.calloc(2, s);
      for (int i = 0; i < 2; i++)
        bindings
            .get(i)
            .binding(i)
            .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
            .descriptorCount(1)
            .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
      check(
          vkCreateDescriptorSetLayout(
              device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings),
              null,
              out),
          "world chunk descriptor layout");
      descriptorLayout = out.get(0);
      check(
          vkCreateDescriptorPool(
              device,
              VkDescriptorPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .maxSets(128)
                  .pPoolSizes(
                      VkDescriptorPoolSize.calloc(1, s)
                          .type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                          .descriptorCount(256)),
              null,
              out),
          "world chunk descriptor pool");
      descriptorPool = out.get(0);
      check(
          vkCreatePipelineLayout(
              device,
              VkPipelineLayoutCreateInfo.calloc(s)
                  .sType$Default()
                  .pSetLayouts(s.longs(descriptorLayout))
                  .pPushConstantRanges(VkPushConstantRange.calloc(1, s).stageFlags(17).size(76)),
              null,
              out),
          "world chunk pipeline layout");
      pipelineLayout = out.get(0);
      vertices =
          new FoundationResources.Buffer(d, 128 * 120, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT, true);
      vert = shader("chunk_scene.vert.spv");
      frag = shader(target.d24Float() ? "chunk-scene-d24-float.frag.spv" : "chunk_scene.frag.spv");
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  long shader(String name) {
    ByteBuffer bytes = null;
    try (var in = getClass().getResourceAsStream("/pzvk/vulkan/shaders/" + name);
        MemoryStack s = MemoryStack.stackPush()) {
      if (in == null) throw new IllegalStateException("Missing " + name);
      byte[] raw = in.readAllBytes();
      bytes = MemoryUtil.memAlloc(raw.length).put(raw).flip();
      var out = s.mallocLong(1);
      check(
          vkCreateShaderModule(
              device, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(bytes), null, out),
          "world chunk shader");
      return out.get(0);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    } finally {
      if (bytes != null) MemoryUtil.memFree(bytes);
    }
  }

  long sampler(boolean min, boolean mag, boolean mip) {
    int key = (min ? 1 : 0) | (mag ? 2 : 0) | (mip ? 4 : 0);
    Long old = samplers.get(key);
    if (old != null) return old;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      check(
          vkCreateSampler(
              device,
              VkSamplerCreateInfo.calloc(s)
                  .sType$Default()
                  .minFilter(min ? 1 : 0)
                  .magFilter(mag ? 1 : 0)
                  .mipmapMode(mip ? 1 : 0)
                  .addressModeU(2)
                  .addressModeV(2)
                  .addressModeW(2)
                  .maxLod(mip ? 16 : 0),
              null,
              out),
          "world chunk sampler");
      samplers.put(key, out.get(0));
      return out.get(0);
    }
  }

  void prepare(List<Draw> draws) {
    if (draws.size() > 128) throw new IllegalArgumentException("World chunk budget");
    check(vkResetDescriptorPool(device, descriptorPool, 0), "world chunk descriptors reset");
    sets.clear();
    for (int i = 0; i < draws.size(); i++) {
      var draw = draws.get(i);
      WorldFramePacket.valid(draw.entry(), foundation);
      pipeline(draw.quad().state());
      var bytes = vertices.mapped.duplicate().order(ByteOrder.nativeOrder());
      bytes.position(i * 120).limit((i + 1) * 120);
      draw.quad().writeVertices(bytes.slice().order(ByteOrder.nativeOrder()));
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        check(
            vkAllocateDescriptorSets(
                device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(descriptorPool)
                    .pSetLayouts(s.longs(descriptorLayout)),
                out),
            "world chunk descriptor");
        long set = out.get(0);
        sets.add(set);
        var info = VkDescriptorImageInfo.calloc(2, s);
        var q = draw.quad();
        info.get(0)
            .sampler(sampler(q.minLinear(), q.magLinear(), q.mipLinear()))
            .imageView(draw.entry().color.sampledView)
            .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        info.get(1)
            .sampler(sampler(false, false, false))
            .imageView(draw.entry().depth.view)
            .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        var writes = VkWriteDescriptorSet.calloc(2, s);
        for (int j = 0; j < 2; j++)
          writes
              .get(j)
              .sType$Default()
              .dstSet(set)
              .dstBinding(j)
              .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(1)
              .pImageInfo(VkDescriptorImageInfo.create(info.get(j).address(), 1));
        vkUpdateDescriptorSets(device, writes, null);
      }
    }
  }

  void record(
      VkCommandBuffer cmd,
      List<Draw> draws,
      int first,
      int end,
      int vw,
      int vh,
      int x,
      int y,
      int rw,
      int rh) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var begin =
          VkRenderPassBeginInfo.calloc(s)
              .sType$Default()
              .renderPass(renderPass)
              .framebuffer(framebuffer);
      begin.renderArea().offset().set(x, y);
      begin.renderArea().extent().set(rw, rh);
      vkCmdBeginRenderPass(cmd, begin, VK_SUBPASS_CONTENTS_INLINE);
      vkCmdSetViewport(
          cmd, 0, VkViewport.calloc(1, s).width(vw).height(vh).minDepth(0).maxDepth(1));
      vkCmdBindVertexBuffers(cmd, 0, s.longs(vertices.buffer), s.longs(0));
      for (int i = first; i < end; i++) {
        var d = draws.get(i);
        var q = d.quad();
        var sc = VkRect2D.calloc(1, s);
        sc.offset().set(q.scissorX(), q.scissorY());
        sc.extent().set(q.scissorW(), q.scissorH());
        vkCmdSetScissor(cmd, 0, sc);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline(q.state()));
        vkCmdBindDescriptorSets(
            cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0, s.longs(sets.get(i)), null);
        var push = s.malloc(76).order(ByteOrder.nativeOrder());
        for (float f : d.matrix()) push.putFloat(f);
        push.putFloat(q.chunkDepth()).putInt(d.alphaFunc()).putFloat(d.alphaRef()).flip();
        vkCmdPushConstants(cmd, pipelineLayout, 17, 0, push);
        vkCmdDraw(cmd, 6, 1, i * 6, 0);
      }
      vkCmdEndRenderPass(cmd);
    }
  }

  private long pipeline(TileFrame.State state) {
    PipelineKey pipelineKey =
        new PipelineKey(
            state.blend(),
            state.src(),
            state.dst(),
            state.srcA(),
            state.dstA(),
            state.equation(),
            state.colorMask(),
            state.depthTest(),
            state.depthWrite(),
            state.depthFunc());
    Long l = this.pipelines.get(pipelineKey);
    if (l != null) {
      return l;
    }
    try (MemoryStack memoryStack = MemoryStack.stackPush(); ) {
      VkPipelineShaderStageCreateInfo.Buffer buffer =
          VkPipelineShaderStageCreateInfo.calloc(2, memoryStack);
      ((VkPipelineShaderStageCreateInfo) buffer.get(0))
          .sType$Default()
          .stage(1)
          .module(this.vert)
          .pName(memoryStack.UTF8("main"));
      ((VkPipelineShaderStageCreateInfo) buffer.get(1))
          .sType$Default()
          .stage(16)
          .module(this.frag)
          .pName(memoryStack.UTF8("main"));
      VkVertexInputBindingDescription.Buffer buffer2 =
          VkVertexInputBindingDescription.calloc(1, memoryStack).binding(0).stride(20).inputRate(0);
      VkVertexInputAttributeDescription.Buffer buffer3 =
          VkVertexInputAttributeDescription.calloc(3, memoryStack);
      ((VkVertexInputAttributeDescription) buffer3.get(0))
          .location(0)
          .binding(0)
          .format(103)
          .offset(0);
      ((VkVertexInputAttributeDescription) buffer3.get(1))
          .location(1)
          .binding(0)
          .format(103)
          .offset(8);
      ((VkVertexInputAttributeDescription) buffer3.get(2))
          .location(2)
          .binding(0)
          .format(37)
          .offset(16);
      VkPipelineVertexInputStateCreateInfo vkPipelineVertexInputStateCreateInfo =
          VkPipelineVertexInputStateCreateInfo.calloc(memoryStack)
              .sType$Default()
              .pVertexBindingDescriptions(buffer2)
              .pVertexAttributeDescriptions(buffer3);
      VkPipelineInputAssemblyStateCreateInfo vkPipelineInputAssemblyStateCreateInfo =
          VkPipelineInputAssemblyStateCreateInfo.calloc(memoryStack).sType$Default().topology(3);
      VkPipelineViewportStateCreateInfo vkPipelineViewportStateCreateInfo =
          VkPipelineViewportStateCreateInfo.calloc(memoryStack)
              .sType$Default()
              .viewportCount(1)
              .scissorCount(1);
      VkPipelineRasterizationStateCreateInfo vkPipelineRasterizationStateCreateInfo =
          VkPipelineRasterizationStateCreateInfo.calloc(memoryStack)
              .sType$Default()
              .polygonMode(0)
              .cullMode(0)
              .frontFace(0)
              .lineWidth(1.0f);
      VkPipelineMultisampleStateCreateInfo vkPipelineMultisampleStateCreateInfo =
          VkPipelineMultisampleStateCreateInfo.calloc(memoryStack)
              .sType$Default()
              .rasterizationSamples(1);
      VkPipelineDepthStencilStateCreateInfo vkPipelineDepthStencilStateCreateInfo =
          VkPipelineDepthStencilStateCreateInfo.calloc(memoryStack)
              .sType$Default()
              .depthTestEnable(pipelineKey.depthTest)
              .depthWriteEnable(pipelineKey.depthWrite)
              .depthCompareOp(WorldChunkRaster.compare(pipelineKey.depthFunc))
              .stencilTestEnable(false);
      VkPipelineColorBlendAttachmentState.Buffer buffer4 =
          VkPipelineColorBlendAttachmentState.calloc(1, memoryStack)
              .blendEnable(pipelineKey.blend)
              .srcColorBlendFactor(WorldChunkRaster.blend(pipelineKey.src))
              .dstColorBlendFactor(WorldChunkRaster.blend(pipelineKey.dst))
              .srcAlphaBlendFactor(WorldChunkRaster.blend(pipelineKey.srcA))
              .dstAlphaBlendFactor(WorldChunkRaster.blend(pipelineKey.dstA))
              .colorBlendOp(WorldChunkRaster.equation(pipelineKey.equation))
              .alphaBlendOp(WorldChunkRaster.equation(pipelineKey.equation))
              .colorWriteMask(pipelineKey.mask);
      VkPipelineColorBlendStateCreateInfo vkPipelineColorBlendStateCreateInfo =
          VkPipelineColorBlendStateCreateInfo.calloc(memoryStack)
              .sType$Default()
              .pAttachments(buffer4);
      VkPipelineDynamicStateCreateInfo vkPipelineDynamicStateCreateInfo =
          VkPipelineDynamicStateCreateInfo.calloc(memoryStack)
              .sType$Default()
              .pDynamicStates(memoryStack.ints(0, 1));
      VkGraphicsPipelineCreateInfo.Buffer buffer5 =
          VkGraphicsPipelineCreateInfo.calloc(1, memoryStack)
              .sType$Default()
              .pStages(buffer)
              .pVertexInputState(vkPipelineVertexInputStateCreateInfo)
              .pInputAssemblyState(vkPipelineInputAssemblyStateCreateInfo)
              .pViewportState(vkPipelineViewportStateCreateInfo)
              .pRasterizationState(vkPipelineRasterizationStateCreateInfo)
              .pMultisampleState(vkPipelineMultisampleStateCreateInfo)
              .pDepthStencilState(vkPipelineDepthStencilStateCreateInfo)
              .pColorBlendState(vkPipelineColorBlendStateCreateInfo)
              .pDynamicState(vkPipelineDynamicStateCreateInfo)
              .layout(this.pipelineLayout)
              .renderPass(this.renderPass)
              .subpass(0)
              .basePipelineIndex(-1);
      LongBuffer longBuffer = memoryStack.mallocLong(1);
      VulkanPresenter.check(
          VK10.vkCreateGraphicsPipelines(this.device, 0L, buffer5, null, longBuffer),
          "world tile pipeline");
      long l2 = longBuffer.get(0);
      this.pipelines.put(pipelineKey, l2);
      long l3 = l2;
      return l3;
    }
  }

  private static int blend(int n) {
    return switch (n) {
      case 0 -> 0;
      case 1 -> 1;
      case 768 -> 2;
      case 769 -> 3;
      case 770 -> 6;
      case 771 -> 7;
      case 772 -> 8;
      case 773 -> 9;
      case 774 -> 4;
      case 775 -> 5;
      default -> throw new UnsupportedOperationException("world tile blend " + n);
    };
  }

  private static int compare(int n) {
    if (n < 512 || n > 519) {
      throw new UnsupportedOperationException("world tile compare " + n);
    }
    return n - 512;
  }

  private static int equation(int n) {
    return switch (n) {
      case 32774 -> 0;
      case 32778 -> 1;
      case 32779 -> 2;
      case 32775 -> 3;
      case 32776 -> 4;
      default -> throw new UnsupportedOperationException("world tile blend equation " + n);
    };
  }

  public void close() {
    for (long p : pipelines.values()) vkDestroyPipeline(device, p, null);
    pipelines.clear();
    for (long s : samplers.values()) vkDestroySampler(device, s, null);
    samplers.clear();
    if (vertices != null) {
      vertices.close();
      vertices = null;
    }
    if (vert != 0) vkDestroyShaderModule(device, vert, null);
    if (frag != 0) vkDestroyShaderModule(device, frag, null);
    if (pipelineLayout != 0) vkDestroyPipelineLayout(device, pipelineLayout, null);
    if (descriptorPool != 0) vkDestroyDescriptorPool(device, descriptorPool, null);
    if (descriptorLayout != 0) vkDestroyDescriptorSetLayout(device, descriptorLayout, null);
    vert = frag = pipelineLayout = descriptorPool = descriptorLayout = 0;
  }
}
