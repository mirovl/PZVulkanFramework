// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.io.IOException;
import java.nio.*;
import java.util.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Samples the actual resident images on their producing VkDevice. No cache import. */
final class ChunkSceneGpu implements AutoCloseable {
  final ModelInterop context;
  final VkDevice device;
  final VkPhysicalDevice physical;
  final int w, h;
  ChunkImages.Image color, depth;
  Buffer vertices;
  long descriptorLayout, descriptorPool, pipelineLayout, renderPass, framebuffer, vert, frag;
  final Map<PipelineKey, Long> pipelines = new HashMap<>();
  final Map<Integer, Long> samplers = new HashMap<>();
  static final int HOST =
      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;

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

  record Draw(
      ChunkStore.Entry entry, WorldTileDraw quad, float[] matrix, int alphaFunc, float alphaRef) {
    Draw(ChunkStore.Entry entry, WorldTileDraw quad, float[] matrix) {
      this(entry, quad, matrix, 519, 0);
    }
  }

  final List<Long> sets = new ArrayList<>();

  ChunkSceneGpu(ModelInterop context, int w, int h) {
    this.context = context;
    device = context.device;
    physical = context.physical;
    this.w = w;
    this.h = h;
    try (var s = MemoryStack.stackPush()) {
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
          "chunk scene descriptor layout");
      descriptorLayout = out.get(0);
      var size =
          VkDescriptorPoolSize.calloc(1, s)
              .type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(256);
      check(
          vkCreateDescriptorPool(
              device,
              VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(128).pPoolSizes(size),
              null,
              out),
          "chunk scene descriptor pool");
      descriptorPool = out.get(0);
      var push =
          VkPushConstantRange.calloc(1, s)
              .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT)
              .size(76);
      check(
          vkCreatePipelineLayout(
              device,
              VkPipelineLayoutCreateInfo.calloc(s)
                  .sType$Default()
                  .pSetLayouts(s.longs(descriptorLayout))
                  .pPushConstantRanges(push),
              null,
              out),
          "chunk scene layout");
      pipelineLayout = out.get(0);
      vert = shader("chunk_scene.vert.spv");
      frag = shader("chunk_scene.frag.spv");
      vertices = new Buffer(128 * 120, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
      color =
          new ChunkImages.Image(
              context,
              w,
              h,
              VK_FORMAT_R8G8B8A8_UNORM,
              VK_IMAGE_ASPECT_COLOR_BIT,
              VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                  | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                  | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
              64L * 1024 * 1024);
      depth =
          new ChunkImages.Image(
              context,
              w,
              h,
              VK_FORMAT_D32_SFLOAT,
              VK_IMAGE_ASPECT_DEPTH_BIT,
              VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                  | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                  | VK_IMAGE_USAGE_TRANSFER_DST_BIT,
              64L * 1024 * 1024);
      var attachments = VkAttachmentDescription.calloc(2, s);
      attachments
          .get(0)
          .format(VK_FORMAT_R8G8B8A8_UNORM)
          .samples(1)
          .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
          .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
          .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
          .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
          .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
          .finalLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
      attachments
          .get(1)
          .format(VK_FORMAT_D32_SFLOAT)
          .samples(1)
          .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
          .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
          .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
          .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
          .initialLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
          .finalLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
      var c =
          VkAttachmentReference.calloc(1, s)
              .attachment(0)
              .layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
      var d =
          VkAttachmentReference.calloc(s)
              .attachment(1)
              .layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
      var sub =
          VkSubpassDescription.calloc(1, s)
              .pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
              .colorAttachmentCount(1)
              .pColorAttachments(c)
              .pDepthStencilAttachment(d);
      check(
          RenderPassSync.create(
              device,
              VkRenderPassCreateInfo.calloc(s)
                  .sType$Default()
                  .pAttachments(attachments)
                  .pSubpasses(sub),
              null,
              out),
          "chunk scene pass");
      renderPass = out.get(0);
      check(
          vkCreateFramebuffer(
              device,
              VkFramebufferCreateInfo.calloc(s)
                  .sType$Default()
                  .renderPass(renderPass)
                  .pAttachments(s.longs(color.view, depth.view))
                  .width(w)
                  .height(h)
                  .layers(1),
              null,
              out),
          "chunk scene framebuffer");
      framebuffer = out.get(0);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  long sampler(boolean min, boolean mag, boolean mip, boolean depth) {
    int key = (min ? 1 : 0) | (mag ? 2 : 0) | (mip ? 4 : 0) | (depth ? 8 : 0);
    Long existing = samplers.get(key);
    if (existing != null) return existing;
    try (var s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      check(
          vkCreateSampler(
              device,
              VkSamplerCreateInfo.calloc(s)
                  .sType$Default()
                  .minFilter(min ? VK_FILTER_LINEAR : VK_FILTER_NEAREST)
                  .magFilter(mag ? VK_FILTER_LINEAR : VK_FILTER_NEAREST)
                  .mipmapMode(mip ? VK_SAMPLER_MIPMAP_MODE_LINEAR : VK_SAMPLER_MIPMAP_MODE_NEAREST)
                  .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                  .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                  .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                  .maxLod(mip ? 16 : 0),
              null,
              out),
          "chunk scene sampler");
      long value = out.get(0);
      samplers.put(key, value);
      return value;
    }
  }

  void prepare(List<Draw> draws) {
    if (draws.isEmpty() || draws.size() > 128)
      throw new UnsupportedOperationException("scene draw budget");
    check(vkResetDescriptorPool(device, descriptorPool, 0), "scene descriptor reset");
    sets.clear();
    for (int i = 0; i < draws.size(); i++) {
      var draw = draws.get(i);
      pipeline(draw.quad.state());
      ByteBuffer dst = vertices.mapped.duplicate().order(ByteOrder.nativeOrder());
      dst.position(i * 120).limit((i + 1) * 120);
      draw.quad.writeVertices(dst.slice().order(ByteOrder.nativeOrder()));
      try (var s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        check(
            vkAllocateDescriptorSets(
                device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(descriptorPool)
                    .pSetLayouts(s.longs(descriptorLayout)),
                out),
            "chunk scene descriptor");
        long set = out.get(0);
        sets.add(set);
        var images = VkDescriptorImageInfo.calloc(2, s);
        images
            .get(0)
            .sampler(
                sampler(draw.quad.minLinear(), draw.quad.magLinear(), draw.quad.mipLinear(), false))
            .imageView(draw.entry.color.sampledView)
            .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        images
            .get(1)
            .sampler(sampler(false, false, false, true))
            .imageView(draw.entry.depth.view)
            .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        var writes = VkWriteDescriptorSet.calloc(2, s);
        for (int n = 0; n < 2; n++)
          writes
              .get(n)
              .sType$Default()
              .dstSet(set)
              .dstBinding(n)
              .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(1)
              .pImageInfo(VkDescriptorImageInfo.create(images.get(n).address(), 1));
        vkUpdateDescriptorSets(device, writes, null);
      }
    }
  }

  void record(VkCommandBuffer cmd, long buffer, List<Draw> draws) {
    record(cmd, buffer, draws, ChunkSceneRegion.full(w, h), null);
  }

  void record(
      VkCommandBuffer cmd,
      long buffer,
      List<Draw> draws,
      ChunkSceneRegion region,
      ChunkSceneProfile profile) {
    if (profile != null) profile.vk(cmd, 0);
    try (var s = MemoryStack.stackPush()) {
      for (var im : new ChunkImages.Image[] {color, depth})
        im.barrier(
            cmd,
            VK_IMAGE_LAYOUT_UNDEFINED,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            0,
            VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT);
      var copy = VkBufferImageCopy.calloc(1, s);
      copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      copy.imageOffset().set(region.x(), region.y(), 0);
      copy.imageExtent().set(region.w(), region.h(), 1);
      vkCmdCopyBufferToImage(cmd, buffer, color.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
      copy.bufferOffset(region.pixels() * 4);
      copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
      vkCmdCopyBufferToImage(cmd, buffer, depth.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
      color.barrier(
          cmd,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT);
      depth.barrier(
          cmd,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
              | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT);
      var begin =
          VkRenderPassBeginInfo.calloc(s)
              .sType$Default()
              .renderPass(renderPass)
              .framebuffer(framebuffer);
      begin.renderArea().offset().set(region.x(), region.y());
      begin.renderArea().extent().set(region.w(), region.h());
      if (profile != null) profile.vk(cmd, 1);
      vkCmdBeginRenderPass(cmd, begin, VK_SUBPASS_CONTENTS_INLINE);
      vkCmdSetViewport(cmd, 0, VkViewport.calloc(1, s).width(w).height(h).minDepth(0).maxDepth(1));
      vkCmdBindVertexBuffers(cmd, 0, s.longs(vertices.buffer), s.longs(0));
    }
    for (int i = 0; i < draws.size(); i++)
      try (var s = MemoryStack.stackPush()) {
        var d = draws.get(i);
        var q = d.quad;
        var scissor = VkRect2D.calloc(1, s);
        int left = Math.max(q.scissorX(), region.x()), bottom = Math.max(q.scissorY(), region.y());
        int right = Math.min(q.scissorX() + q.scissorW(), region.x() + region.w()),
            top = Math.min(q.scissorY() + q.scissorH(), region.y() + region.h());
        scissor.offset().set(Math.min(w, left), Math.min(h, bottom));
        scissor.extent().set(Math.max(0, right - left), Math.max(0, top - bottom));
        vkCmdSetScissor(cmd, 0, scissor);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline(q.state()));
        vkCmdBindDescriptorSets(
            cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0, s.longs(sets.get(i)), null);
        var params = s.malloc(76).order(ByteOrder.nativeOrder());
        for (float f : d.matrix) params.putFloat(f);
        params.putFloat(q.chunkDepth()).putInt(d.alphaFunc).putFloat(d.alphaRef).flip();
        vkCmdPushConstants(
            cmd,
            pipelineLayout,
            VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT,
            0,
            params);
        vkCmdDraw(cmd, 6, 1, i * 6, 0);
      }
    vkCmdEndRenderPass(cmd);
    if (profile != null) profile.vk(cmd, 2);
    try (var s = MemoryStack.stackPush()) {
      var barrier =
          VkMemoryBarrier.calloc(1, s)
              .sType$Default()
              .srcAccessMask(
                  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                      | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT
                      | VK_ACCESS_TRANSFER_READ_BIT)
              .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          0,
          barrier,
          null,
          null);
      var copy = VkBufferImageCopy.calloc(1, s);
      copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      copy.imageOffset().set(region.x(), region.y(), 0);
      copy.imageExtent().set(region.w(), region.h(), 1);
      vkCmdCopyImageToBuffer(cmd, color.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer, copy);
      copy.bufferOffset(region.pixels() * 4);
      copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
      vkCmdCopyImageToBuffer(cmd, depth.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer, copy);
      if (profile != null) profile.vk(cmd, 3);
    }
  }

  private long pipeline(TileFrame.State state) {
    var key =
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
    Long found = pipelines.get(key);
    if (found != null) return found;
    try (MemoryStack s = MemoryStack.stackPush()) {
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
      var binding =
          VkVertexInputBindingDescription.calloc(1, s)
              .binding(0)
              .stride(20)
              .inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
      var attrs = VkVertexInputAttributeDescription.calloc(3, s);
      attrs.get(0).location(0).binding(0).format(VK_FORMAT_R32G32_SFLOAT).offset(0);
      attrs.get(1).location(1).binding(0).format(VK_FORMAT_R32G32_SFLOAT).offset(8);
      attrs.get(2).location(2).binding(0).format(VK_FORMAT_R8G8B8A8_UNORM).offset(16);
      var vertex =
          VkPipelineVertexInputStateCreateInfo.calloc(s)
              .sType$Default()
              .pVertexBindingDescriptions(binding)
              .pVertexAttributeDescriptions(attrs);
      var assembly =
          VkPipelineInputAssemblyStateCreateInfo.calloc(s)
              .sType$Default()
              .topology(VK_PRIMITIVE_TOPOLOGY_TRIANGLE_LIST);
      var viewport =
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
      var depth =
          VkPipelineDepthStencilStateCreateInfo.calloc(s)
              .sType$Default()
              .depthTestEnable(key.depthTest)
              .depthWriteEnable(key.depthWrite)
              .depthCompareOp(compare(key.depthFunc))
              .stencilTestEnable(false);
      var attachment =
          VkPipelineColorBlendAttachmentState.calloc(1, s)
              .blendEnable(key.blend)
              .srcColorBlendFactor(blend(key.src))
              .dstColorBlendFactor(blend(key.dst))
              .srcAlphaBlendFactor(blend(key.srcA))
              .dstAlphaBlendFactor(blend(key.dstA))
              .colorBlendOp(equation(key.equation))
              .alphaBlendOp(equation(key.equation))
              .colorWriteMask(key.mask);
      var blending =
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
              .pRasterizationState(raster)
              .pMultisampleState(multi)
              .pDepthStencilState(depth)
              .pColorBlendState(blending)
              .pDynamicState(dynamic)
              .layout(pipelineLayout)
              .renderPass(renderPass)
              .subpass(0)
              .basePipelineIndex(-1);
      var out = s.mallocLong(1);
      check(vkCreateGraphicsPipelines(device, 0, ci, null, out), "world tile pipeline");
      long made = out.get(0);
      pipelines.put(key, made);
      return made;
    }
  }

  private final class Buffer implements AutoCloseable {
    long buffer, memory;
    ByteBuffer mapped;

    Buffer(int bytes, int usage) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        check(
            vkCreateBuffer(
                device,
                VkBufferCreateInfo.calloc(s)
                    .sType$Default()
                    .size(bytes)
                    .usage(usage)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
                null,
                out),
            "world tile vertex buffer");
        buffer = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetBufferMemoryRequirements(device, buffer, req);
        check(
            vkAllocateMemory(
                device,
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .allocationSize(req.size())
                    .memoryTypeIndex(memoryType(req.memoryTypeBits(), HOST)),
                null,
                out),
            "world tile vertex memory");
        memory = out.get(0);
        check(vkBindBufferMemory(device, buffer, memory, 0), "world tile vertex bind");
        var ptr = s.mallocPointer(1);
        check(vkMapMemory(device, memory, 0, bytes, 0, ptr), "world tile vertex map");
        mapped = MemoryUtil.memByteBuffer(ptr.get(0), bytes).order(ByteOrder.nativeOrder());
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      if (mapped != null) {
        vkUnmapMemory(device, memory);
        mapped = null;
      }
      if (buffer != 0) {
        vkDestroyBuffer(device, buffer, null);
        buffer = 0;
      }
      if (memory != 0) {
        vkFreeMemory(device, memory, null);
        memory = 0;
      }
    }
  }

  private int memoryType(int bits, int flags) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var props = VkPhysicalDeviceMemoryProperties.calloc(s);
      vkGetPhysicalDeviceMemoryProperties(physical, props);
      for (int i = 0; i < props.memoryTypeCount(); i++)
        if ((bits & (1 << i)) != 0 && (props.memoryTypes(i).propertyFlags() & flags) == flags)
          return i;
      throw new UnsupportedOperationException(
          "world tile memory type flags=" + flags + " bits=" + bits);
    }
  }

  private void bufferBarrier(
      VkCommandBuffer cmd,
      long buffer,
      int srcFamily,
      int dstFamily,
      int srcAccess,
      int dstAccess) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var b =
          VkBufferMemoryBarrier.calloc(1, s)
              .sType$Default()
              .srcAccessMask(srcAccess)
              .dstAccessMask(dstAccess)
              .srcQueueFamilyIndex(srcFamily)
              .dstQueueFamilyIndex(dstFamily)
              .buffer(buffer)
              .offset(0)
              .size(VK_WHOLE_SIZE);
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          0,
          null,
          b,
          null);
    }
  }

  private void imageBarrier(
      VkCommandBuffer cmd,
      long image,
      int aspect,
      int base,
      int levels,
      int oldLayout,
      int newLayout,
      int srcAccess,
      int dstAccess,
      int srcStage,
      int dstStage) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var b =
          VkImageMemoryBarrier.calloc(1, s)
              .sType$Default()
              .oldLayout(oldLayout)
              .newLayout(newLayout)
              .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .srcAccessMask(srcAccess)
              .dstAccessMask(dstAccess)
              .image(image);
      b.subresourceRange().aspectMask(aspect).baseMipLevel(base).levelCount(levels).layerCount(1);
      vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, null, null, b);
    }
  }

  private long shader(String name) {
    ByteBuffer bytes = null;
    try (var in = ChunkSceneGpu.class.getResourceAsStream("/pzvk/vulkan/shaders/" + name);
        MemoryStack s = MemoryStack.stackPush()) {
      if (in == null) throw new IllegalStateException("Missing shader " + name);
      byte[] raw = in.readAllBytes();
      bytes = MemoryUtil.memAlloc(raw.length).put(raw).flip();
      var out = s.mallocLong(1);
      check(
          vkCreateShaderModule(
              device, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(bytes), null, out),
          "world tile shader");
      return out.get(0);
    } catch (IOException e) {
      throw new IllegalStateException(e);
    } finally {
      if (bytes != null) MemoryUtil.memFree(bytes);
    }
  }

  private static int blend(int gl) {
    return switch (gl) {
      case 0 -> VK_BLEND_FACTOR_ZERO;
      case 1 -> VK_BLEND_FACTOR_ONE;
      case 768 -> VK_BLEND_FACTOR_SRC_COLOR;
      case 769 -> VK_BLEND_FACTOR_ONE_MINUS_SRC_COLOR;
      case 770 -> VK_BLEND_FACTOR_SRC_ALPHA;
      case 771 -> VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA;
      case 772 -> VK_BLEND_FACTOR_DST_ALPHA;
      case 773 -> VK_BLEND_FACTOR_ONE_MINUS_DST_ALPHA;
      case 774 -> VK_BLEND_FACTOR_DST_COLOR;
      case 775 -> VK_BLEND_FACTOR_ONE_MINUS_DST_COLOR;
      default -> throw new UnsupportedOperationException("world tile blend " + gl);
    };
  }

  private static int compare(int gl) {
    if (gl < 512 || gl > 519) throw new UnsupportedOperationException("world tile compare " + gl);
    return gl - 512;
  }

  private static int equation(int gl) {
    return switch (gl) {
      case 32774 -> VK_BLEND_OP_ADD;
      case 32778 -> VK_BLEND_OP_SUBTRACT;
      case 32779 -> VK_BLEND_OP_REVERSE_SUBTRACT;
      case 32775 -> VK_BLEND_OP_MIN;
      case 32776 -> VK_BLEND_OP_MAX;
      default -> throw new UnsupportedOperationException("world tile blend equation " + gl);
    };
  }

  public void close() {
    if (framebuffer != 0) vkDestroyFramebuffer(device, framebuffer, null);
    for (long pipeline : pipelines.values()) vkDestroyPipeline(device, pipeline, null);
    for (long sampler : samplers.values()) vkDestroySampler(device, sampler, null);
    if (renderPass != 0) vkDestroyRenderPass(device, renderPass, null);
    if (color != null) color.close();
    if (depth != null) depth.close();
    if (vertices != null) vertices.close();
    if (vert != 0) vkDestroyShaderModule(device, vert, null);
    if (frag != 0) vkDestroyShaderModule(device, frag, null);
    if (pipelineLayout != 0) vkDestroyPipelineLayout(device, pipelineLayout, null);
    if (descriptorPool != 0) vkDestroyDescriptorPool(device, descriptorPool, null);
    if (descriptorLayout != 0) vkDestroyDescriptorSetLayout(device, descriptorLayout, null);
  }
}
