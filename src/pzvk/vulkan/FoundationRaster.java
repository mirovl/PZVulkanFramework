// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.FoundationDevice.check;
import static pzvk.vulkan.FoundationFrame.*;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Persistent geometry + per-frame CPU material snapshots, existing scene shader ABI. */
final class FoundationRaster implements AutoCloseable {
  final FoundationDevice d;
  long textureLayout,
      texturePool,
      materialLayout,
      materialPool,
      layout,
      renderPass,
      vert,
      frag,
      copyFrag,
      compositeFrag;
  int depthFormat;
  boolean sampledDepth;
  long loadPass;
  FoundationSpriteRaster sprites;
  final Map<State, Long> pipelines = new HashMap<>();

  FoundationRaster(FoundationDevice d) {
    this.d = d;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      for (int f :
          d.requestedDepthFormat == 0
              ? new int[] {VK_FORMAT_D32_SFLOAT_S8_UINT, VK_FORMAT_D24_UNORM_S8_UINT}
              : new int[] {d.requestedDepthFormat}) {
        var p = VkFormatProperties.calloc(s);
        vkGetPhysicalDeviceFormatProperties(d.physical, f, p);
        if ((p.optimalTilingFeatures() & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) != 0) {
          depthFormat = f;
          break;
        }
      }
      if (depthFormat == 0) throw new IllegalStateException("Depth/stencil attachment unavailable");
      var features = VkFormatProperties.calloc(s);
      vkGetPhysicalDeviceFormatProperties(d.physical, depthFormat, features);
      sampledDepth =
          !FoundationDepth.stencil(depthFormat)
              && (features.optimalTilingFeatures() & VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT) != 0;
      var b =
          VkDescriptorSetLayoutBinding.calloc(1, s)
              .binding(0)
              .descriptorCount(1)
              .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
      check(
          vkCreateDescriptorSetLayout(
              d.device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b),
              null,
              out),
          "texture layout");
      textureLayout = out.get(0);
      b.descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC)
          .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
      check(
          vkCreateDescriptorSetLayout(
              d.device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(b),
              null,
              out),
          "material layout");
      materialLayout = out.get(0);
      var size =
          VkDescriptorPoolSize.calloc(1, s)
              .type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(1024);
      check(
          vkCreateDescriptorPool(
              d.device,
              VkDescriptorPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                  .maxSets(1024)
                  .pPoolSizes(size),
              null,
              out),
          "texture pool");
      texturePool = out.get(0);
      size.type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC).descriptorCount(2);
      check(
          vkCreateDescriptorPool(
              d.device,
              VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(2).pPoolSizes(size),
              null,
              out),
          "material pool");
      materialPool = out.get(0);
      check(
          vkCreatePipelineLayout(
              d.device,
              VkPipelineLayoutCreateInfo.calloc(s)
                  .sType$Default()
                  .pSetLayouts(s.longs(textureLayout, materialLayout, textureLayout)),
              null,
              out),
          "pipeline layout");
      layout = out.get(0);
      var a = VkAttachmentDescription.calloc(2, s);
      a.get(0)
          .format(VK_FORMAT_R8G8B8A8_UNORM)
          .samples(VK_SAMPLE_COUNT_1_BIT)
          .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
          .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
          .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
          .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
          .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
          .finalLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
      a.get(1)
          .format(depthFormat)
          .samples(VK_SAMPLE_COUNT_1_BIT)
          .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
          .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
          .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
          .stencilStoreOp(VK_ATTACHMENT_STORE_OP_STORE)
          .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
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
      // Covers previous-frame reads before overwriting a retained target, and later texture
      // consumers.
      var deps = VkSubpassDependency.calloc(2, s);
      int attachStages =
          VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
              | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
              | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
      int attachAccess =
          VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
      deps.get(0)
          .srcSubpass(VK_SUBPASS_EXTERNAL)
          .dstSubpass(0)
          .srcStageMask(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT)
          .dstStageMask(attachStages)
          .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
          .dstAccessMask(
              attachAccess
                  | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                  | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT);
      deps.get(1)
          .srcSubpass(0)
          .dstSubpass(VK_SUBPASS_EXTERNAL)
          .srcStageMask(attachStages)
          .dstStageMask(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT)
          .srcAccessMask(attachAccess)
          .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
      check(
          vkCreateRenderPass(
              d.device,
              VkRenderPassCreateInfo.calloc(s)
                  .sType$Default()
                  .pAttachments(a)
                  .pSubpasses(sub)
                  .pDependencies(deps),
              null,
              out),
          "private render pass");
      renderPass = out.get(0);
      a.get(0)
          .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
          .initialLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
      a.get(1)
          .loadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
          .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_LOAD)
          .initialLayout(VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL);
      deps.get(0)
          .dstAccessMask(
              attachAccess
                  | VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
                  | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT);
      check(
          vkCreateRenderPass(
              d.device,
              VkRenderPassCreateInfo.calloc(s)
                  .sType$Default()
                  .pAttachments(a)
                  .pSubpasses(sub)
                  .pDependencies(deps),
              null,
              out),
          "load pass");
      loadPass = out.get(0);
      vert =
          shader(
              d.nativeClipDepth ? "foundation-scene-native.vert.spv" : "foundation-scene.vert.spv");
      frag = shader("scene.frag.spv");
      copyFrag = shader("foundation-copy.frag.spv");
      compositeFrag = shader("foundation-composite.frag.spv");
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  long shader(String name) {
    ByteBuffer data = null;
    try (var in = FoundationRaster.class.getResourceAsStream("/pzvk/vulkan/shaders/" + name);
        MemoryStack s = MemoryStack.stackPush()) {
      if (in == null) throw new IllegalStateException("Missing reused shader " + name);
      byte[] bytes = in.readAllBytes();
      data = MemoryUtil.memAlloc(bytes.length);
      data.put(bytes).flip();
      var out = s.mallocLong(1);
      check(
          vkCreateShaderModule(
              d.device, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(data), null, out),
          "shader module");
      return out.get(0);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    } finally {
      if (data != null) MemoryUtil.memFree(data);
    }
  }

  long imageSet(long view, long sampler) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      check(
          vkAllocateDescriptorSets(
              d.device,
              VkDescriptorSetAllocateInfo.calloc(s)
                  .sType$Default()
                  .descriptorPool(texturePool)
                  .pSetLayouts(s.longs(textureLayout)),
              out),
          "image set");
      long set = out.get(0);
      var info =
          VkDescriptorImageInfo.calloc(1, s)
              .imageView(view)
              .sampler(sampler)
              .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
      vkUpdateDescriptorSets(
          d.device,
          VkWriteDescriptorSet.calloc(1, s)
              .sType$Default()
              .dstSet(set)
              .dstBinding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(1)
              .pImageInfo(info),
          null);
      return set;
    }
  }

  long materialSet(FoundationResources.Buffer buffer) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      check(
          vkAllocateDescriptorSets(
              d.device,
              VkDescriptorSetAllocateInfo.calloc(s)
                  .sType$Default()
                  .descriptorPool(materialPool)
                  .pSetLayouts(s.longs(materialLayout)),
              out),
          "material set");
      long set = out.get(0);
      var info =
          VkDescriptorBufferInfo.calloc(1, s)
              .buffer(buffer.buffer)
              .offset(0)
              .range(PARAM_FLOATS * 4);
      vkUpdateDescriptorSets(
          d.device,
          VkWriteDescriptorSet.calloc(1, s)
              .sType$Default()
              .dstSet(set)
              .dstBinding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC)
              .descriptorCount(1)
              .pBufferInfo(info),
          null);
      return set;
    }
  }

  long pipeline(State state) {
    Long existing = pipelines.get(state);
    if (existing != null) return existing;
    if (!FoundationDepth.stencil(depthFormat) && state.stencil() != Stencil.OFF)
      throw new IllegalArgumentException("Depth-only target has no stencil");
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
          .module(
              state.composite() != Composite.NONE
                  ? compositeFrag
                  : state.copyTexture() ? copyFrag : frag)
          .pName(s.UTF8("main"));
      var binding =
          VkVertexInputBindingDescription.calloc(1, s)
              .binding(0)
              .stride(STRIDE)
              .inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
      var attrs = VkVertexInputAttributeDescription.calloc(5, s);
      int[]
          formats =
              {
                VK_FORMAT_R32G32B32_SFLOAT,
                VK_FORMAT_R32G32B32_SFLOAT,
                VK_FORMAT_R32G32_SFLOAT,
                VK_FORMAT_R32G32B32A32_SFLOAT,
                VK_FORMAT_R32G32B32A32_SFLOAT
              },
          offsets = {0, 12, 24, 32, 48};
      for (int i = 0; i < 5; i++)
        attrs.get(i).location(i).binding(0).format(formats[i]).offset(offsets[i]);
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
      if (d.nativeClipDepth)
        viewport.pNext(
            VkPipelineViewportDepthClipControlCreateInfoEXT.calloc(s)
                .sType$Default()
                .negativeOneToOne(true));
      // Positive Vulkan viewport has the opposite front-face convention to the native GL viewport.
      int cull =
          switch (state.cull()) {
            case NONE -> VK_CULL_MODE_NONE;
            case FRONT -> VK_CULL_MODE_FRONT_BIT;
            case BACK -> VK_CULL_MODE_BACK_BIT;
          };
      var raster =
          VkPipelineRasterizationStateCreateInfo.calloc(s)
              .sType$Default()
              .polygonMode(VK_POLYGON_MODE_FILL)
              .cullMode(cull)
              .frontFace(VK_FRONT_FACE_CLOCKWISE)
              .lineWidth(1);
      var multi =
          VkPipelineMultisampleStateCreateInfo.calloc(s)
              .sType$Default()
              .rasterizationSamples(VK_SAMPLE_COUNT_1_BIT);
      var depth =
          VkPipelineDepthStencilStateCreateInfo.calloc(s)
              .sType$Default()
              .depthTestEnable(state.depthTest())
              .depthWriteEnable(state.depthWrite())
              .depthCompareOp(
                  state.strictDepth() ? VK_COMPARE_OP_LESS : VK_COMPARE_OP_LESS_OR_EQUAL)
              .stencilTestEnable(state.stencil() != Stencil.OFF);
      for (VkStencilOpState face : new VkStencilOpState[] {depth.front(), depth.back()})
        face.compareOp(
                state.stencil() == Stencil.TEST_ONE ? VK_COMPARE_OP_EQUAL : VK_COMPARE_OP_ALWAYS)
            .reference(1)
            .compareMask(255)
            .writeMask(state.stencil() == Stencil.WRITE_ONE ? 255 : 0)
            .failOp(VK_STENCIL_OP_KEEP)
            .depthFailOp(VK_STENCIL_OP_KEEP)
            .passOp(
                state.stencil() == Stencil.WRITE_ONE ? VK_STENCIL_OP_REPLACE : VK_STENCIL_OP_KEEP);
      var attachment =
          VkPipelineColorBlendAttachmentState.calloc(1, s)
              .blendEnable(state.blend())
              .srcColorBlendFactor(
                  state.straightAlpha() ? VK_BLEND_FACTOR_SRC_ALPHA : VK_BLEND_FACTOR_ONE)
              .dstColorBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
              .srcAlphaBlendFactor(
                  state.straightAlpha() ? VK_BLEND_FACTOR_SRC_ALPHA : VK_BLEND_FACTOR_ONE)
              .dstAlphaBlendFactor(VK_BLEND_FACTOR_ONE_MINUS_SRC_ALPHA)
              .colorBlendOp(VK_BLEND_OP_ADD)
              .alphaBlendOp(VK_BLEND_OP_ADD)
              .colorWriteMask(15);
      if (state.composite() != Composite.NONE)
        attachment
            .srcColorBlendFactor(
                state.composite().overlay() ? VK_BLEND_FACTOR_DST_COLOR : VK_BLEND_FACTOR_SRC_ALPHA)
            .srcAlphaBlendFactor(
                state.composite().overlay() ? VK_BLEND_FACTOR_DST_ALPHA : VK_BLEND_FACTOR_ONE);
      if (state.composite() == Composite.ADD_HOLE)
        attachment.dstColorBlendFactor(VK_BLEND_FACTOR_ZERO);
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
              .layout(layout)
              .renderPass(renderPass)
              .subpass(0)
              .basePipelineIndex(-1);
      var out = s.mallocLong(1);
      check(vkCreateGraphicsPipelines(d.device, 0, ci, null, out), "model pipeline");
      long result = out.get(0);
      pipelines.put(state, result);
      return result;
    }
  }

  int record(
      FoundationDevice.Slot slot,
      Pass pass,
      Map<String, FoundationResources.Resource> resources,
      int index) {
    var target = (FoundationResources.Target) resources.get(pass.target().key());
    var cmd = slot.cmd;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var clear = VkClearValue.calloc(2, s);
      clear.get(0).color().float32(0, 0).float32(1, 0).float32(2, 0).float32(3, 0);
      clear.get(1).depthStencil().set(1, 0);
      var begin =
          VkRenderPassBeginInfo.calloc(s)
              .sType$Default()
              .renderPass(pass.load() ? loadPass : renderPass)
              .framebuffer(target.framebuffer)
              .pClearValues(clear);
      begin.renderArea().extent().set(target.color.w, target.color.h);
      vkCmdBeginRenderPass(cmd, begin, VK_SUBPASS_CONTENTS_INLINE);
      var v = pass.viewport();
      vkCmdSetViewport(
          cmd,
          0,
          VkViewport.calloc(1, s)
              .x(v == null ? 0 : v.x())
              .y(v == null ? 0 : v.y())
              .width(v == null ? target.color.w : v.width())
              .height(v == null ? target.color.h : v.height())
              .minDepth(0)
              .maxDepth(1));
      var scissor = VkRect2D.calloc(1, s);
      scissor.extent().set(target.color.w, target.color.h);
      vkCmdSetScissor(cmd, 0, scissor);
    }
    for (Draw draw : pass.draws())
      try (MemoryStack s = MemoryStack.stackPush()) {
        var mesh = (FoundationResources.Mesh) resources.get(draw.mesh().key());
        var image = (FoundationResources.Sampled) resources.get(draw.image().key());
        draw.material().copyTo(slot.uniform.mapped, index * d.uniformStride);
        vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline(draw.state()));
        vkCmdBindVertexBuffers(cmd, 0, s.longs(mesh.vertices.buffer), s.longs(0));
        var mask =
            draw.mask() == null
                ? image
                : (FoundationResources.Sampled) resources.get(draw.mask().key());
        vkCmdBindDescriptorSets(
            cmd,
            VK_PIPELINE_BIND_POINT_GRAPHICS,
            layout,
            0,
            s.longs(image.set, slot.materialSet, mask.set),
            s.ints(index * d.uniformStride));
        index++;
        vkCmdDraw(cmd, draw.count(), 1, draw.first(), 0);
      }
    vkCmdEndRenderPass(cmd);
    return index;
  }

  void prepareSprite() {
    if (!sampledDepth) throw new IllegalArgumentException("Sampled depth unavailable");
    if (sprites == null) sprites = new FoundationSpriteRaster(this);
  }

  public void close() {
    if (sprites != null) {
      sprites.close();
      sprites = null;
    }
    if (loadPass != 0) {
      vkDestroyRenderPass(d.device, loadPass, null);
      loadPass = 0;
    }
    for (long p : pipelines.values()) vkDestroyPipeline(d.device, p, null);
    pipelines.clear();
    if (vert != 0) {
      vkDestroyShaderModule(d.device, vert, null);
      vert = 0;
    }
    if (frag != 0) {
      vkDestroyShaderModule(d.device, frag, null);
      frag = 0;
    }
    if (copyFrag != 0) {
      vkDestroyShaderModule(d.device, copyFrag, null);
      copyFrag = 0;
    }
    if (compositeFrag != 0) {
      vkDestroyShaderModule(d.device, compositeFrag, null);
      compositeFrag = 0;
    }
    if (renderPass != 0) {
      vkDestroyRenderPass(d.device, renderPass, null);
      renderPass = 0;
    }
    if (layout != 0) {
      vkDestroyPipelineLayout(d.device, layout, null);
      layout = 0;
    }
    if (texturePool != 0) {
      vkDestroyDescriptorPool(d.device, texturePool, null);
      texturePool = 0;
    }
    if (materialPool != 0) {
      vkDestroyDescriptorPool(d.device, materialPool, null);
      materialPool = 0;
    }
    if (textureLayout != 0) {
      vkDestroyDescriptorSetLayout(d.device, textureLayout, null);
      textureLayout = 0;
    }
    if (materialLayout != 0) {
      vkDestroyDescriptorSetLayout(d.device, materialLayout, null);
      materialLayout = 0;
    }
  }
}
