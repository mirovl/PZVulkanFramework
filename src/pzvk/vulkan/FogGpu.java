// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Shared color+depth fog rasterizer. Noise is mirrored into SharedModelTarget.texture. */
final class FogGpu implements AutoCloseable {
  final ModelInterop context = ModelInterop.acquireShared();
  long descLayout,
      pipelineLayout,
      pool,
      sampler,
      set,
      vertModule,
      fragModule,
      pipeline,
      renderPass,
      framebuffer;
  long vertexBuffer, vertexMemory;
  ByteBuffer vertexMapped;
  int vertexCapacity;
  HostBuffer valuesBuffer;
  SharedModelTarget target;
  VkCommandBuffer cmd;
  long fence, toVk, toGl, handleVk, handleGl;
  int glVk, glGl;
  int w, h, depthGl, noiseW, noiseH;
  boolean depthTest;
  FogProgram bound;
  long frames, busy;

  FogGpu() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var bindings = VkDescriptorSetLayoutBinding.calloc(2, s);
      bindings
          .get(0)
          .binding(0)
          .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
          .descriptorCount(1)
          .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
      bindings
          .get(1)
          .binding(1)
          .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
          .descriptorCount(1)
          .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
      check(
          vkCreateDescriptorSetLayout(
              context.device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings),
              null,
              out),
          "fog descriptors");
      descLayout = out.get(0);
      check(
          vkCreatePipelineLayout(
              context.device,
              VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(descLayout)),
              null,
              out),
          "fog layout");
      pipelineLayout = out.get(0);
      var sizes = VkDescriptorPoolSize.calloc(2, s);
      sizes.get(0).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(1);
      sizes.get(1).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(1);
      check(
          vkCreateDescriptorPool(
              context.device,
              VkDescriptorPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                  .maxSets(1)
                  .pPoolSizes(sizes),
              null,
              out),
          "fog pool");
      pool = out.get(0);
      check(
          vkAllocateDescriptorSets(
              context.device,
              VkDescriptorSetAllocateInfo.calloc(s)
                  .sType$Default()
                  .descriptorPool(pool)
                  .pSetLayouts(s.longs(descLayout)),
              out),
          "fog set");
      set = out.get(0);
      valuesBuffer = new HostBuffer(context, 1024);
      ensureVertexCapacity(65536);
      var ptr = s.mallocPointer(1);
      check(
          vkAllocateCommandBuffers(
              context.device,
              VkCommandBufferAllocateInfo.calloc(s)
                  .sType$Default()
                  .commandPool(context.pool)
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              ptr),
          "fog commands");
      cmd = new VkCommandBuffer(ptr.get(0), context.device);
      check(
          vkCreateFence(
              context.device,
              VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
              null,
              out),
          "fog fence");
      fence = out.get(0);
      toVk = context.semaphore();
      toGl = context.semaphore();
      glVk = context.importSemaphore(toVk);
      handleVk = context.exportedHandles.remove(context.exportedHandles.size() - 1);
      glGl = context.importSemaphore(toGl);
      handleGl = context.exportedHandles.remove(context.exportedHandles.size() - 1);
      check(
          vkCreateSampler(
              context.device,
              VkSamplerCreateInfo.calloc(s)
                  .sType$Default()
                  .magFilter(VK_FILTER_LINEAR)
                  .minFilter(VK_FILTER_LINEAR)
                  .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                  .addressModeU(VK_SAMPLER_ADDRESS_MODE_REPEAT)
                  .addressModeV(VK_SAMPLER_ADDRESS_MODE_REPEAT)
                  .addressModeW(VK_SAMPLER_ADDRESS_MODE_REPEAT)
                  .maxLod(0),
              null,
              out),
          "fog sampler");
      sampler = out.get(0);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  boolean draw(
      FogProgram program,
      ByteBuffer uniforms,
      int rects,
      ByteBuffer vertices,
      int noiseTexture,
      int destination,
      int x,
      int y,
      int width,
      int height,
      int sharedDepth,
      boolean wantDepth) {
    if (rects < 1 || vertices.remaining() != rects * 6 * 40 || uniforms.remaining() < rects * 1024)
      throw new UnsupportedOperationException("fog mesh");
    int status = vkGetFenceStatus(context.device, fence);
    if (status == VK_NOT_READY) {
      busy++;
      return false;
    }
    check(status, "fog fence");
    ensureTarget(width, height, sharedDepth, noiseTexture);
    ensurePipeline(program, wantDepth);
    // First-rect uniforms (layer/camera.w vary per rect natively; multi-rect uses first until
    // per-draw UBO slices land).
    ByteBuffer first = MemoryUtil.memAlloc(1024).order(ByteOrder.nativeOrder());
    try {
      first.put(0, uniforms, 0, 1024);
      valuesBuffer.write(first);
    } finally {
      MemoryUtil.memFree(first);
    }
    ensureVertexCapacity(vertices.remaining());
    vertexMapped.clear();
    MemoryUtil.memCopy(
        MemoryUtil.memAddress(vertices), MemoryUtil.memAddress(vertexMapped), vertices.remaining());
    target.copyIn(destination, noiseTexture, x, y);
    try (MemoryStack s = MemoryStack.stackPush()) {
      var imageInfo =
          VkDescriptorImageInfo.calloc(1, s)
              .sampler(sampler)
              .imageView(target.texture.view)
              .imageLayout(VK_IMAGE_LAYOUT_GENERAL);
      var bufferInfo =
          VkDescriptorBufferInfo.calloc(1, s)
              .buffer(valuesBuffer.buffer)
              .offset(0)
              .range(valuesBuffer.size);
      var writes = VkWriteDescriptorSet.calloc(2, s);
      writes
          .get(0)
          .sType$Default()
          .dstSet(set)
          .dstBinding(0)
          .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
          .descriptorCount(1)
          .pImageInfo(imageInfo);
      writes
          .get(1)
          .sType$Default()
          .dstSet(set)
          .dstBinding(1)
          .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
          .descriptorCount(1)
          .pBufferInfo(bufferInfo);
      vkUpdateDescriptorSets(context.device, writes, null);
      EXTSemaphore.glSignalSemaphoreEXT(
          glVk, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
      glFlush();
      check(vkResetCommandBuffer(cmd, 0), "fog reset");
      check(
          vkBeginCommandBuffer(
              cmd,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "fog begin");
      target.acquire(cmd, context.family);
      var begin =
          VkRenderPassBeginInfo.calloc(s)
              .sType$Default()
              .renderPass(renderPass)
              .framebuffer(framebuffer);
      begin.renderArea().extent().set(w, h);
      vkCmdBeginRenderPass(cmd, begin, VK_SUBPASS_CONTENTS_INLINE);
      vkCmdSetViewport(
          cmd, 0, VkViewport.calloc(1, s).x(0).y(0).width(w).height(h).minDepth(0).maxDepth(1));
      var sc = VkRect2D.calloc(1, s);
      sc.extent().set(w, h);
      vkCmdSetScissor(cmd, 0, sc);
      vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
      vkCmdBindVertexBuffers(cmd, 0, s.longs(vertexBuffer), s.longs(0));
      vkCmdBindDescriptorSets(
          cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0, s.longs(set), null);
      vkCmdDraw(cmd, rects * 6, 1, 0, 0);
      vkCmdEndRenderPass(cmd);
      target.release(cmd, context.family);
      check(vkEndCommandBuffer(cmd), "fog end");
      check(vkResetFences(context.device, fence), "fog reset fence");
      check(
          vkQueueSubmit(
              context.queue,
              VkSubmitInfo.calloc(s)
                  .sType$Default()
                  .waitSemaphoreCount(1)
                  .pWaitSemaphores(s.longs(toVk))
                  .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
                  .pCommandBuffers(s.pointers(cmd.address()))
                  .pSignalSemaphores(s.longs(toGl)),
              fence),
          "fog submit");
      EXTSemaphore.glWaitSemaphoreEXT(
          glGl, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
      int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
          draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
      boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
      try {
        glDisable(GL_SCISSOR_TEST);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, target.fbo);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, destination);
        glBlitFramebuffer(0, 0, w, h, x, y, x + w, y + h, GL_COLOR_BUFFER_BIT, GL_NEAREST);
      } finally {
        if (scissor) glEnable(GL_SCISSOR_TEST);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
      }
      target.markConsumed();
      SharedModelTarget.checkGl("fog");
      frames++;
      return true;
    }
  }

  private void ensureVertexCapacity(int bytes) {
    if (vertexCapacity >= bytes) return;
    if (vertexBuffer != 0) {
      vkDestroyBuffer(context.device, vertexBuffer, null);
      vkFreeMemory(context.device, vertexMemory, null);
      vertexBuffer = vertexMemory = 0;
      vertexMapped = null;
    }
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      check(
          vkCreateBuffer(
              context.device,
              VkBufferCreateInfo.calloc(s)
                  .sType$Default()
                  .size(bytes)
                  .usage(VK_BUFFER_USAGE_VERTEX_BUFFER_BIT)
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "fog vertex buffer");
      vertexBuffer = out.get(0);
      var req = VkMemoryRequirements.calloc(s);
      vkGetBufferMemoryRequirements(context.device, vertexBuffer, req);
      var props = VkPhysicalDeviceMemoryProperties.calloc(s);
      vkGetPhysicalDeviceMemoryProperties(context.physical, props);
      int flags = VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT,
          type = -1;
      for (int i = 0; i < props.memoryTypeCount(); i++)
        if ((req.memoryTypeBits() & (1 << i)) != 0
            && (props.memoryTypes(i).propertyFlags() & flags) == flags) {
          type = i;
          break;
        }
      if (type < 0) throw new UnsupportedOperationException("fog vertex memory");
      check(
          vkAllocateMemory(
              context.device,
              VkMemoryAllocateInfo.calloc(s)
                  .sType$Default()
                  .allocationSize(req.size())
                  .memoryTypeIndex(type),
              null,
              out),
          "fog vertex memory");
      vertexMemory = out.get(0);
      check(vkBindBufferMemory(context.device, vertexBuffer, vertexMemory, 0), "fog vertex bind");
      var ptr = s.mallocPointer(1);
      check(vkMapMemory(context.device, vertexMemory, 0, bytes, 0, ptr), "fog vertex map");
      vertexMapped = MemoryUtil.memByteBuffer(ptr.get(0), bytes);
      vertexCapacity = bytes;
    }
  }

  private void ensureTarget(int width, int height, int sharedDepth, int noiseTexture) {
    int nw, nh, old = glGetInteger(GL_TEXTURE_BINDING_2D);
    try {
      glBindTexture(GL_TEXTURE_2D, noiseTexture);
      nw = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
      nh = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
    } finally {
      glBindTexture(GL_TEXTURE_2D, old);
    }
    if (nw < 1 || nh < 1 || nw > 4096 || nh > 4096)
      throw new UnsupportedOperationException("fog noise size");
    if (target != null
        && target.fits(width, height)
        && depthGl == sharedDepth
        && noiseW == nw
        && noiseH == nh) {
      if (w == width && h == height) return;
      // Same POT allocation — only reshape logical size and rebuild the framebuffer.
      target.reshape(width, height);
      w = width;
      h = height;
      if (framebuffer != 0) {
        vkDestroyFramebuffer(context.device, framebuffer, null);
        framebuffer = 0;
      }
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        check(
            vkCreateFramebuffer(
                context.device,
                VkFramebufferCreateInfo.calloc(s)
                    .sType$Default()
                    .renderPass(renderPass)
                    .pAttachments(s.longs(target.color.view, target.depth.view))
                    .width(w)
                    .height(h)
                    .layers(1),
                null,
                out),
            "fog framebuffer");
        framebuffer = out.get(0);
      }
      return;
    }
    idle();
    destroyPass();
    w = width;
    h = height;
    depthGl = sharedDepth;
    noiseW = nw;
    noiseH = nh;
    bound = null;
    pipeline = 0;
    target = new SharedModelTarget(context, w, h, sharedDepth, nw, nh);
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var attachments = VkAttachmentDescription.calloc(2, s);
      attachments
          .get(0)
          .format(VK_FORMAT_R8G8B8A8_UNORM)
          .samples(VK_SAMPLE_COUNT_1_BIT)
          .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
          .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
          .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
          .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
          .initialLayout(VK_IMAGE_LAYOUT_GENERAL)
          .finalLayout(VK_IMAGE_LAYOUT_GENERAL);
      attachments
          .get(1)
          .format(target.depthFormat)
          .samples(VK_SAMPLE_COUNT_1_BIT)
          .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
          .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
          .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
          .stencilStoreOp(VK_ATTACHMENT_STORE_OP_STORE)
          .initialLayout(VK_IMAGE_LAYOUT_GENERAL)
          .finalLayout(VK_IMAGE_LAYOUT_GENERAL);
      var color =
          VkAttachmentReference.calloc(1, s)
              .attachment(0)
              .layout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
      var depth =
          VkAttachmentReference.calloc(s)
              .attachment(1)
              .layout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
      var sub =
          VkSubpassDescription.calloc(1, s)
              .pipelineBindPoint(VK_PIPELINE_BIND_POINT_GRAPHICS)
              .colorAttachmentCount(1)
              .pColorAttachments(color)
              .pDepthStencilAttachment(depth);
      check(
          vkCreateRenderPass(
              context.device,
              VkRenderPassCreateInfo.calloc(s)
                  .sType$Default()
                  .pAttachments(attachments)
                  .pSubpasses(sub),
              null,
              out),
          "fog pass");
      renderPass = out.get(0);
      check(
          vkCreateFramebuffer(
              context.device,
              VkFramebufferCreateInfo.calloc(s)
                  .sType$Default()
                  .renderPass(renderPass)
                  .pAttachments(s.longs(target.color.view, target.depth.view))
                  .width(w)
                  .height(h)
                  .layers(1),
              null,
              out),
          "fog framebuffer");
      framebuffer = out.get(0);
      check(vkResetCommandBuffer(cmd, 0), "fog init reset");
      check(
          vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
          "fog init begin");
      target.initialize(cmd, context.family);
      check(vkEndCommandBuffer(cmd), "fog init end");
      check(vkResetFences(context.device, fence), "fog init fence");
      check(
          vkQueueSubmit(
              context.queue,
              VkSubmitInfo.calloc(s)
                  .sType$Default()
                  .pCommandBuffers(s.pointers(cmd.address()))
                  .pSignalSemaphores(s.longs(toGl)),
              fence),
          "fog init submit");
      check(vkWaitForFences(context.device, fence, true, 2_000_000_000L), "fog init wait");
      EXTSemaphore.glWaitSemaphoreEXT(
          glGl, s.mallocInt(0), target.glTextures(s), target.glLayouts(s));
      target.markConsumed();
    }
  }

  private void ensurePipeline(FogProgram program, boolean wantDepth) {
    if (pipeline != 0 && bound == program && depthTest == wantDepth) return;
    if (pipeline != 0) {
      vkDestroyPipeline(context.device, pipeline, null);
      pipeline = 0;
    }
    if (vertModule != 0) {
      vkDestroyShaderModule(context.device, vertModule, null);
      vertModule = 0;
    }
    if (fragModule != 0) {
      vkDestroyShaderModule(context.device, fragModule, null);
      fragModule = 0;
    }
    depthTest = wantDepth;
    bound = program;
    vertModule = module(program.vertex);
    fragModule = module(program.fragment);
    try (MemoryStack s = MemoryStack.stackPush()) {
      var stages = VkPipelineShaderStageCreateInfo.calloc(2, s);
      stages
          .get(0)
          .sType$Default()
          .stage(VK_SHADER_STAGE_VERTEX_BIT)
          .module(vertModule)
          .pName(s.UTF8("main"));
      stages
          .get(1)
          .sType$Default()
          .stage(VK_SHADER_STAGE_FRAGMENT_BIT)
          .module(fragModule)
          .pName(s.UTF8("main"));
      var binding =
          VkVertexInputBindingDescription.calloc(1, s)
              .binding(0)
              .stride(40)
              .inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
      var attrs = VkVertexInputAttributeDescription.calloc(4, s);
      attrs.get(0).location(0).binding(0).format(VK_FORMAT_R32G32B32_SFLOAT).offset(0);
      attrs.get(1).location(1).binding(0).format(VK_FORMAT_R32G32B32A32_SFLOAT).offset(12);
      attrs.get(2).location(2).binding(0).format(VK_FORMAT_R32G32_SFLOAT).offset(28);
      attrs.get(3).location(3).binding(0).format(VK_FORMAT_R32_SFLOAT).offset(36);
      var vi =
          VkPipelineVertexInputStateCreateInfo.calloc(s)
              .sType$Default()
              .pVertexBindingDescriptions(binding)
              .pVertexAttributeDescriptions(attrs);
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
      var depth =
          VkPipelineDepthStencilStateCreateInfo.calloc(s)
              .sType$Default()
              .depthTestEnable(wantDepth)
              .depthWriteEnable(false)
              .depthCompareOp(VK_COMPARE_OP_LESS);
      var blend =
          VkPipelineColorBlendAttachmentState.calloc(1, s)
              .blendEnable(true)
              .srcColorBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA)
              .dstColorBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
              .srcAlphaBlendFactor(VK_BLEND_FACTOR_SRC_ALPHA)
              .dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
              .colorBlendOp(VK_BLEND_OP_ADD)
              .alphaBlendOp(VK_BLEND_OP_ADD)
              .colorWriteMask(15);
      var blending =
          VkPipelineColorBlendStateCreateInfo.calloc(s).sType$Default().pAttachments(blend);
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
              .pDepthStencilState(depth)
              .pColorBlendState(blending)
              .pDynamicState(dyn)
              .layout(pipelineLayout)
              .renderPass(renderPass)
              .subpass(0)
              .basePipelineIndex(-1);
      var out = s.mallocLong(1);
      check(
          vkCreateGraphicsPipelines(context.device, context.pipelineCacheHandle(), ci, null, out),
          "fog pipeline");
      pipeline = out.get(0);
    }
  }

  private long module(byte[] code) {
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
          "fog module");
      return out.get(0);
    } finally {
      MemoryUtil.memFree(bytes);
    }
  }

  private void destroyPass() {
    if (pipeline != 0) {
      vkDestroyPipeline(context.device, pipeline, null);
      pipeline = 0;
    }
    if (vertModule != 0) {
      vkDestroyShaderModule(context.device, vertModule, null);
      vertModule = 0;
    }
    if (fragModule != 0) {
      vkDestroyShaderModule(context.device, fragModule, null);
      fragModule = 0;
    }
    if (framebuffer != 0) {
      vkDestroyFramebuffer(context.device, framebuffer, null);
      framebuffer = 0;
    }
    if (renderPass != 0) {
      vkDestroyRenderPass(context.device, renderPass, null);
      renderPass = 0;
    }
    if (target != null) {
      target.close();
      target = null;
    }
    bound = null;
  }

  private void idle() {
    check(vkDeviceWaitIdle(context.device), "fog idle");
  }

  public void close() {
    if (context.device != null) {
      idle();
      destroyPass();
      if (vertexBuffer != 0) {
        vkDestroyBuffer(context.device, vertexBuffer, null);
        vkFreeMemory(context.device, vertexMemory, null);
      }
      if (valuesBuffer != null) valuesBuffer.close();
      if (sampler != 0) vkDestroySampler(context.device, sampler, null);
      if (set != 0) vkFreeDescriptorSets(context.device, pool, set);
      if (glVk != 0) EXTSemaphore.glDeleteSemaphoresEXT(glVk);
      if (glGl != 0) EXTSemaphore.glDeleteSemaphoresEXT(glGl);
      if (toVk != 0) vkDestroySemaphore(context.device, toVk, null);
      if (toGl != 0) vkDestroySemaphore(context.device, toGl, null);
      ModelInterop.closeHandle(handleVk);
      ModelInterop.closeHandle(handleGl);
      if (fence != 0) vkDestroyFence(context.device, fence, null);
      if (cmd != null) vkFreeCommandBuffers(context.device, context.pool, cmd);
      if (pool != 0) vkDestroyDescriptorPool(context.device, pool, null);
      if (pipelineLayout != 0) vkDestroyPipelineLayout(context.device, pipelineLayout, null);
      if (descLayout != 0) vkDestroyDescriptorSetLayout(context.device, descLayout, null);
    }
    context.close();
  }
}
