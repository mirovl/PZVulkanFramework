// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.io.IOException;
import java.nio.*;
import java.util.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Presenter-device chunk compositor. SharedTileOutput is imported as Vulkan memory, copied once
 * into sampled RGBA8/D16 images, then blended/depth-tested directly into WorldTarget.
 */
final class WorldTileRenderer implements AutoCloseable {
  private static final int HOST =
      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;
  private final VulkanPresenter presenter;
  private final VkDevice device;
  private final VkPhysicalDevice physical;
  private final int family;
  private final Thread owner = Thread.currentThread();
  private final IdentityHashMap<SharedTileOutput, Imported> imports = new IdentityHashMap<>();
  private final Map<PipelineKey, Long> pipelines = new HashMap<>();
  private long descriptorLayout,
      descriptorPool,
      pipelineLayout,
      renderPass,
      framebuffer,
      vert,
      frag,
      fence;
  private int passDepthFormat;
  private long targetGeneration;
  private VkCommandBuffer command;
  private Buffer vertices;

  private record PipelineKey(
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

  private record Sampling(boolean minLinear, boolean magLinear, boolean mipLinear) {}

  WorldTileRenderer(VulkanPresenter presenter) {
    this.presenter = presenter;
    device = presenter.device();
    physical = presenter.physical();
    family = presenter.family();
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var ptr = s.mallocPointer(1);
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
          .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
          .descriptorCount(1)
          .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
      check(
          vkCreateDescriptorSetLayout(
              device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings),
              null,
              out),
          "world tile descriptor layout");
      descriptorLayout = out.get(0);
      var size =
          VkDescriptorPoolSize.calloc(1, s)
              .type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(256);
      check(
          vkCreateDescriptorPool(
              device,
              VkDescriptorPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                  .maxSets(128)
                  .pPoolSizes(size),
              null,
              out),
          "world tile descriptor pool");
      descriptorPool = out.get(0);
      var push =
          VkPushConstantRange.calloc(1, s)
              .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT)
              .offset(0)
              .size(16);
      check(
          vkCreatePipelineLayout(
              device,
              VkPipelineLayoutCreateInfo.calloc(s)
                  .sType$Default()
                  .pSetLayouts(s.longs(descriptorLayout))
                  .pPushConstantRanges(push),
              null,
              out),
          "world tile pipeline layout");
      pipelineLayout = out.get(0);
      vert = shader("world_tile.vert.spv");
      frag = shader("world_tile.frag.spv");
      check(
          vkAllocateCommandBuffers(
              device,
              VkCommandBufferAllocateInfo.calloc(s)
                  .sType$Default()
                  .commandPool(presenter.pool())
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              ptr),
          "world tile command");
      command = new VkCommandBuffer(ptr.get(0), device);
      check(
          vkCreateFence(
              device,
              VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
              null,
              out),
          "world tile fence");
      fence = out.get(0);
      vertices = new Buffer(6 * 20, VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  void draw(WorldTarget target, SharedTileOutput shared, WorldTileDraw draw) {
    owner();
    if (target.presenter != presenter)
      throw new IllegalArgumentException("world tile presenter mismatch");
    check(vkWaitForFences(device, fence, true, 2_000_000_000L), "wait world tile fence");
    bindTarget(target);
    Imported source = imported(shared);
    draw.writeVertices(vertices.mapped);
    boolean uploadedNow = !source.uploaded, submitted = false;
    try (MemoryStack s = MemoryStack.stackPush()) {
      check(vkResetCommandBuffer(command, 0), "world tile reset");
      check(
          vkBeginCommandBuffer(
              command,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "world tile begin");
      if (uploadedNow) source.upload(command);
      target.acquireForTiles(command);
      var begin =
          VkRenderPassBeginInfo.calloc(s)
              .sType$Default()
              .renderPass(renderPass)
              .framebuffer(framebuffer);
      begin.renderArea().extent().set(target.width, target.height);
      vkCmdBeginRenderPass(command, begin, VK_SUBPASS_CONTENTS_INLINE);
      var viewport =
          VkViewport.calloc(1, s)
              .x(0)
              .y(0)
              .width(target.width)
              .height(target.height)
              .minDepth(0)
              .maxDepth(1);
      vkCmdSetViewport(command, 0, viewport);
      int sy = target.height - draw.scissorY() - draw.scissorH();
      var scissor = VkRect2D.calloc(1, s);
      scissor.offset().set(draw.scissorX(), Math.max(0, sy));
      scissor.extent().set(draw.scissorW(), draw.scissorH());
      vkCmdSetScissor(command, 0, scissor);
      vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline(draw.state()));
      vkCmdBindVertexBuffers(command, 0, s.longs(vertices.buffer), s.longs(0));
      long set = source.set(new Sampling(draw.minLinear(), draw.magLinear(), draw.mipLinear()));
      vkCmdBindDescriptorSets(
          command, VK_PIPELINE_BIND_POINT_GRAPHICS, pipelineLayout, 0, s.longs(set), null);
      ByteBuffer params = s.malloc(16).order(ByteOrder.nativeOrder());
      params
          .putFloat(target.width)
          .putFloat(target.height)
          .putFloat(draw.chunkDepth())
          .putFloat(0)
          .flip();
      vkCmdPushConstants(
          command,
          pipelineLayout,
          VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT,
          0,
          params);
      vkCmdDraw(command, 6, 1, 0, 0);
      vkCmdEndRenderPass(command);
      target.releaseAfterTiles(command);
      check(vkEndCommandBuffer(command), "world tile end");
      check(vkResetFences(device, fence), "world tile reset fence");
      target.releaseToVulkan(true);
      var submit =
          VkSubmitInfo.calloc(s)
              .sType$Default()
              .waitSemaphoreCount(1)
              .pWaitSemaphores(s.longs(target.waitSemaphore()))
              .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
              .pCommandBuffers(s.pointers(command.address()))
              .pSignalSemaphores(s.longs(target.signalSemaphore()));
      check(vkQueueSubmit(presenter.queue(), submit, fence), "world tile submit");
      submitted = true;
      target.presentSubmitted();
      source.uploaded = true;
      target.tileWritten();
      target.acquireGl();
    } catch (Throwable e) {
      if (!submitted)
        try {
          target.recoverVulkanRelease();
        } catch (Throwable recovery) {
          e.addSuppressed(recovery);
        }
      throw e;
    }
  }

  private Imported imported(SharedTileOutput shared) {
    if (shared == null
        || !shared.vulkanAlive
        || shared.buffer == 0
        || shared.memory == 0
        || shared.handle == 0)
      throw new UnsupportedOperationException("shared tile result unavailable");
    Imported old = imports.get(shared);
    if (old != null) return old;
    Imported made = new Imported(shared);
    imports.put(shared, made);
    shared.attachDirectConsumer(made);
    return made;
  }

  private void bindTarget(WorldTarget target) {
    if (targetGeneration == target.generation && framebuffer != 0) return;
    if (framebuffer != 0) {
      vkDestroyFramebuffer(device, framebuffer, null);
      framebuffer = 0;
    }
    if (renderPass == 0 || passDepthFormat != target.depthVkFormat) {
      for (long pipeline : pipelines.values()) vkDestroyPipeline(device, pipeline, null);
      pipelines.clear();
      if (renderPass != 0) vkDestroyRenderPass(device, renderPass, null);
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
            .initialLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL)
            .finalLayout(VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL);
        attachments
            .get(1)
            .format(target.depthVkFormat)
            .samples(VK_SAMPLE_COUNT_1_BIT)
            .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
            .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
            .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
            .stencilStoreOp(VK_ATTACHMENT_STORE_OP_STORE)
            .initialLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL)
            .finalLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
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
                device,
                VkRenderPassCreateInfo.calloc(s)
                    .sType$Default()
                    .pAttachments(attachments)
                    .pSubpasses(sub),
                null,
                out),
            "world tile render pass");
        renderPass = out.get(0);
        passDepthFormat = target.depthVkFormat;
      }
    }
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      check(
          vkCreateFramebuffer(
              device,
              VkFramebufferCreateInfo.calloc(s)
                  .sType$Default()
                  .renderPass(renderPass)
                  .pAttachments(s.longs(target.color.view, target.depth.view))
                  .width(target.width)
                  .height(target.height)
                  .layers(1),
              null,
              out),
          "world tile framebuffer");
      framebuffer = out.get(0);
      targetGeneration = target.generation;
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

  private final class Imported implements AutoCloseable {
    final SharedTileOutput shared;
    long buffer, memory, depthSampler;
    Image color, depth;
    boolean uploaded, closed;
    final Map<Sampling, Descriptor> descriptors = new HashMap<>();

    Imported(SharedTileOutput shared) {
      this.shared = shared;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        var external =
            VkExternalMemoryBufferCreateInfo.calloc(s)
                .sType$Default()
                .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        check(
            vkCreateBuffer(
                device,
                VkBufferCreateInfo.calloc(s)
                    .sType$Default()
                    .pNext(external)
                    .size(shared.size)
                    .usage(VK_BUFFER_USAGE_TRANSFER_SRC_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
                null,
                out),
            "world tile import buffer");
        buffer = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetBufferMemoryRequirements(device, buffer, req);
        var hp = VkMemoryWin32HandlePropertiesKHR.calloc(s).sType$Default();
        check(
            KHRExternalMemoryWin32.vkGetMemoryWin32HandlePropertiesKHR(
                device, VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT, shared.handle, hp),
            "world tile handle properties");
        int type = memoryType(req.memoryTypeBits() & hp.memoryTypeBits(), 0);
        var dedicated = VkMemoryDedicatedAllocateInfo.calloc(s).sType$Default().buffer(buffer);
        var imported =
            VkImportMemoryWin32HandleInfoKHR.calloc(s)
                .sType$Default()
                .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT)
                .handle(shared.handle)
                .pNext(dedicated.address());
        check(
            vkAllocateMemory(
                device,
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .pNext(imported.address())
                    .allocationSize(shared.allocationSize)
                    .memoryTypeIndex(type),
                null,
                out),
            "world tile import memory");
        memory = out.get(0);
        check(vkBindBufferMemory(device, buffer, memory, 0), "world tile import bind");
        int levels = 1 + (31 - Integer.numberOfLeadingZeros(Math.max(shared.w, shared.h)));
        color =
            new Image(
                shared.w,
                shared.h,
                levels,
                VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_USAGE_TRANSFER_DST_BIT
                    | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                    | VK_IMAGE_USAGE_SAMPLED_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT);
        depth =
            new Image(
                shared.w,
                shared.h,
                1,
                VK_FORMAT_D16_UNORM,
                VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                VK_IMAGE_ASPECT_DEPTH_BIT);
        depthSampler = sampler(false, false, false, 1);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    void upload(VkCommandBuffer cmd) {
      bufferBarrier(cmd, buffer, VK_QUEUE_FAMILY_EXTERNAL, family, 0, VK_ACCESS_TRANSFER_READ_BIT);
      imageBarrier(
          cmd,
          color.image,
          VK_IMAGE_ASPECT_COLOR_BIT,
          0,
          color.levels,
          VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          0,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      imageBarrier(
          cmd,
          depth.image,
          VK_IMAGE_ASPECT_DEPTH_BIT,
          0,
          1,
          VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          0,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      try (MemoryStack s = MemoryStack.stackPush()) {
        var copy = VkBufferImageCopy.calloc(1, s);
        copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        copy.imageExtent().set(shared.w, shared.h, 1);
        vkCmdCopyBufferToImage(
            cmd, buffer, color.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        copy.bufferOffset((long) shared.w * shared.h * 4);
        copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
        vkCmdCopyBufferToImage(
            cmd, buffer, depth.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        int sw = shared.w, sh = shared.h;
        for (int level = 1; level < color.levels; level++) {
          imageBarrier(
              cmd,
              color.image,
              VK_IMAGE_ASPECT_COLOR_BIT,
              level - 1,
              1,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
              VK_ACCESS_TRANSFER_WRITE_BIT,
              VK_ACCESS_TRANSFER_READ_BIT,
              VK_PIPELINE_STAGE_TRANSFER_BIT,
              VK_PIPELINE_STAGE_TRANSFER_BIT);
          int dw = Math.max(1, sw / 2), dh = Math.max(1, sh / 2);
          var blit = VkImageBlit.calloc(1, s);
          blit.srcSubresource()
              .aspectMask(VK_IMAGE_ASPECT_COLOR_BIT)
              .mipLevel(level - 1)
              .layerCount(1);
          blit.srcOffsets(1).set(sw, sh, 1);
          blit.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).mipLevel(level).layerCount(1);
          blit.dstOffsets(1).set(dw, dh, 1);
          vkCmdBlitImage(
              cmd,
              color.image,
              VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
              color.image,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              blit,
              VK_FILTER_LINEAR);
          sw = dw;
          sh = dh;
        }
      }
      if (color.levels > 1)
        imageBarrier(
            cmd,
            color.image,
            VK_IMAGE_ASPECT_COLOR_BIT,
            0,
            color.levels - 1,
            VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            VK_ACCESS_TRANSFER_READ_BIT,
            VK_ACCESS_SHADER_READ_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
      imageBarrier(
          cmd,
          color.image,
          VK_IMAGE_ASPECT_COLOR_BIT,
          color.levels - 1,
          1,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_SHADER_READ_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
      imageBarrier(
          cmd,
          depth.image,
          VK_IMAGE_ASPECT_DEPTH_BIT,
          0,
          1,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_SHADER_READ_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
      bufferBarrier(cmd, buffer, family, VK_QUEUE_FAMILY_EXTERNAL, VK_ACCESS_TRANSFER_READ_BIT, 0);
    }

    long set(Sampling sampling) {
      Descriptor found = descriptors.get(sampling);
      if (found != null) return found.set;
      Descriptor made = new Descriptor(sampling);
      descriptors.put(sampling, made);
      return made.set;
    }

    final class Descriptor implements AutoCloseable {
      long sampler, set;

      Descriptor(Sampling sampling) {
        try (MemoryStack s = MemoryStack.stackPush()) {
          sampler =
              sampler(sampling.minLinear, sampling.magLinear, sampling.mipLinear, color.levels);
          var out = s.mallocLong(1);
          check(
              vkAllocateDescriptorSets(
                  device,
                  VkDescriptorSetAllocateInfo.calloc(s)
                      .sType$Default()
                      .descriptorPool(descriptorPool)
                      .pSetLayouts(s.longs(descriptorLayout)),
                  out),
              "world tile descriptor");
          set = out.get(0);
          var info = VkDescriptorImageInfo.calloc(2, s);
          info.get(0)
              .sampler(sampler)
              .imageView(color.view)
              .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
          info.get(1)
              .sampler(depthSampler)
              .imageView(depth.view)
              .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
          var writes = VkWriteDescriptorSet.calloc(2, s);
          writes
              .get(0)
              .sType$Default()
              .dstSet(set)
              .dstBinding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(1)
              .pImageInfo(VkDescriptorImageInfo.create(info.get(0).address(), 1));
          writes
              .get(1)
              .sType$Default()
              .dstSet(set)
              .dstBinding(1)
              .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(1)
              .pImageInfo(VkDescriptorImageInfo.create(info.get(1).address(), 1));
          vkUpdateDescriptorSets(device, writes, null);
        } catch (Throwable e) {
          close();
          throw e;
        }
      }

      public void close() {
        if (set != 0)
          try (MemoryStack s = MemoryStack.stackPush()) {
            vkFreeDescriptorSets(device, descriptorPool, s.longs(set));
            set = 0;
          }
        if (sampler != 0) {
          vkDestroySampler(device, sampler, null);
          sampler = 0;
        }
      }
    }

    public void close() {
      if (closed) return;
      closed = true;
      imports.remove(shared);
      if (shared.directConsumer == this) shared.directConsumer = null;
      if (fence != 0)
        check(
            vkWaitForFences(device, fence, true, 2_000_000_000L), "wait world tile import release");
      for (Descriptor descriptor : descriptors.values()) descriptor.close();
      descriptors.clear();
      if (depthSampler != 0) {
        vkDestroySampler(device, depthSampler, null);
        depthSampler = 0;
      }
      if (depth != null) {
        depth.close();
        depth = null;
      }
      if (color != null) {
        color.close();
        color = null;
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

  private long sampler(boolean minLinear, boolean magLinear, boolean mipLinear, int levels) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      check(
          vkCreateSampler(
              device,
              VkSamplerCreateInfo.calloc(s)
                  .sType$Default()
                  .minFilter(minLinear ? VK_FILTER_LINEAR : VK_FILTER_NEAREST)
                  .magFilter(magLinear ? VK_FILTER_LINEAR : VK_FILTER_NEAREST)
                  .mipmapMode(
                      mipLinear ? VK_SAMPLER_MIPMAP_MODE_LINEAR : VK_SAMPLER_MIPMAP_MODE_NEAREST)
                  .addressModeU(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                  .addressModeV(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                  .addressModeW(VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE)
                  .minLod(0)
                  .maxLod(levels - 1),
              null,
              out),
          "world tile sampler");
      return out.get(0);
    }
  }

  private final class Image implements AutoCloseable {
    final int levels;
    long image, memory, view;

    Image(int w, int h, int levels, int format, int usage, int aspect) {
      this.levels = levels;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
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
        check(vkCreateImage(device, ci, null, out), "world tile image");
        image = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetImageMemoryRequirements(device, image, req);
        check(
            vkAllocateMemory(
                device,
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .allocationSize(req.size())
                    .memoryTypeIndex(
                        memoryType(req.memoryTypeBits(), VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)),
                null,
                out),
            "world tile image memory");
        memory = out.get(0);
        check(vkBindImageMemory(device, image, memory, 0), "world tile image bind");
        var vi =
            VkImageViewCreateInfo.calloc(s)
                .sType$Default()
                .image(image)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(format);
        vi.subresourceRange().aspectMask(aspect).levelCount(levels).layerCount(1);
        check(vkCreateImageView(device, vi, null, out), "world tile image view");
        view = out.get(0);
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      if (view != 0) {
        vkDestroyImageView(device, view, null);
        view = 0;
      }
      if (image != 0) {
        vkDestroyImage(device, image, null);
        image = 0;
      }
      if (memory != 0) {
        vkFreeMemory(device, memory, null);
        memory = 0;
      }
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
    try (var in = WorldTileRenderer.class.getResourceAsStream("/pzvk/vulkan/shaders/" + name);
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

  private void owner() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("world tile renderer thread changed");
  }

  public void close() {
    owner();
    if (device == null) return;
    if (fence != 0)
      try {
        vkWaitForFences(device, fence, true, 2_000_000_000L);
      } catch (Throwable ignored) {
      }
    for (Imported imported : new ArrayList<>(imports.values())) imported.close();
    imports.clear();
    if (framebuffer != 0) vkDestroyFramebuffer(device, framebuffer, null);
    for (long pipeline : pipelines.values()) vkDestroyPipeline(device, pipeline, null);
    pipelines.clear();
    if (renderPass != 0) vkDestroyRenderPass(device, renderPass, null);
    if (vertices != null) {
      vertices.close();
      vertices = null;
    }
    if (vert != 0) vkDestroyShaderModule(device, vert, null);
    if (frag != 0) vkDestroyShaderModule(device, frag, null);
    if (fence != 0) vkDestroyFence(device, fence, null);
    if (command != null) vkFreeCommandBuffers(device, presenter.pool(), command);
    if (pipelineLayout != 0) vkDestroyPipelineLayout(device, pipelineLayout, null);
    if (descriptorPool != 0) vkDestroyDescriptorPool(device, descriptorPool, null);
    if (descriptorLayout != 0) vkDestroyDescriptorSetLayout(device, descriptorLayout, null);
    framebuffer =
        renderPass = vert = frag = fence = pipelineLayout = descriptorPool = descriptorLayout = 0;
    command = null;
  }
}
