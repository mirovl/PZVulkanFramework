// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import java.util.*;
import org.lwjgl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Vulkan 1.0 textured Tile rasterizer. Device resources are touched only after the frame fence. */
final class TileGpu implements AutoCloseable {
  private final VkDevice device;
  private final VkPhysicalDevice physical;
  private final int family;
  private long descriptorLayout, descriptorPool, layout, renderPass, vert, frag;
  private final Map<Key, Long> pipelines = new HashMap<>();
  private final Map<Object, Tex> textures = new IdentityHashMap<>();
  private Buffer vertices;
  private long[] views = new long[0], framebuffers = new long[0];
  private Image depthTarget, colorTarget;
  private Buffer readback;
  private ByteBuffer floatDepth, cachedReadback;
  private boolean pixelsDirty;
  private int w, h, depthFormat;
  private long textureBytes;
  private static final Object WHITE = new Object();
  private static final int HOST =
      VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT;

  private record Key(
      boolean blend,
      int src,
      int dst,
      int srcA,
      int dstA,
      int eq,
      int mask,
      boolean depthTest,
      boolean depthWrite,
      int depthFunc) {}

  private static Key key(TileFrame.State s) {
    return new Key(
        s.blend(),
        s.src(),
        s.dst(),
        s.srcA(),
        s.dstA(),
        s.equation(),
        s.colorMask(),
        s.depthTest(),
        s.depthWrite(),
        s.depthFunc());
  }

  TileGpu(VkDevice d, VkPhysicalDevice p, int queueFamily) {
    device = d;
    physical = p;
    family = queueFamily;
    try (MemoryStack s = MemoryStack.stackPush()) {
      LongBuffer out = s.mallocLong(1);
      var binding =
          VkDescriptorSetLayoutBinding.calloc(1, s)
              .binding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(1)
              .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT);
      check(
          vkCreateDescriptorSetLayout(
              device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(binding),
              null,
              out),
          "Tile descriptor layout");
      descriptorLayout = out.get(0);
      var size =
          VkDescriptorPoolSize.calloc(1, s)
              .type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
              .descriptorCount(2048);
      check(
          vkCreateDescriptorPool(
              device,
              VkDescriptorPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                  .maxSets(2048)
                  .pPoolSizes(size),
              null,
              out),
          "Tile descriptor pool");
      descriptorPool = out.get(0);
      var push =
          VkPushConstantRange.calloc(1, s)
              .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT)
              .offset(0)
              .size(80);
      check(
          vkCreatePipelineLayout(
              device,
              VkPipelineLayoutCreateInfo.calloc(s)
                  .sType$Default()
                  .pSetLayouts(s.longs(descriptorLayout, descriptorLayout, descriptorLayout))
                  .pPushConstantRanges(push),
              null,
              out),
          "Tile pipeline layout");
      layout = out.get(0);
      vert = shader("tile.vert.spv");
      frag = shader("tile.frag.spv");
      for (int f : new int[] {VK_FORMAT_D16_UNORM}) {
        var fp = VkFormatProperties.calloc(s);
        vkGetPhysicalDeviceFormatProperties(physical, f, fp);
        if ((fp.optimalTilingFeatures() & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) != 0) {
          depthFormat = f;
          break;
        }
      }
      if (depthFormat == 0) throw new IllegalStateException("No D16 depth attachment format");
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  private long shader(String name) {
    ByteBuffer bytes = null;
    try (var in = TileGpu.class.getResourceAsStream("/pzvk/vulkan/shaders/" + name);
        MemoryStack s = MemoryStack.stackPush()) {
      if (in == null) throw new IllegalStateException("Missing shader " + name);
      byte[] raw = in.readAllBytes();
      bytes = MemoryUtil.memAlloc(raw.length);
      bytes.put(raw).flip();
      LongBuffer out = s.mallocLong(1);
      check(
          vkCreateShaderModule(
              device, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(bytes), null, out),
          "Tile shader");
      return out.get(0);
    } catch (java.io.IOException e) {
      throw new IllegalStateException(e);
    } finally {
      if (bytes != null) MemoryUtil.memFree(bytes);
    }
  }

  void resize(int width, int height) {
    if (w == width && h == height && renderPass != 0) return;
    if ((long) width * height * 8 > 128L * 1024 * 1024)
      throw new UnsupportedOperationException("Chunk cache exceeds 128 MiB transfer budget");
    releaseTargets();
    w = width;
    h = height;
    int format = VK_FORMAT_R8G8B8A8_UNORM;
    colorTarget =
        new Image(
            w,
            h,
            format,
            VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
            VK_IMAGE_ASPECT_COLOR_BIT);
    long[] images = {colorTarget.image};
    readback = new Buffer(w * h * 6, VK_BUFFER_USAGE_TRANSFER_DST_BIT);
    floatDepth = MemoryUtil.memAlloc(w * h * 4).order(ByteOrder.nativeOrder());
    cachedReadback = MemoryUtil.memAlloc(w * h * 6).order(ByteOrder.nativeOrder());
    try (MemoryStack s = MemoryStack.stackPush()) {
      LongBuffer out = s.mallocLong(1);
      var attachments = VkAttachmentDescription.calloc(2, s);
      attachments
          .get(0)
          .format(format)
          .samples(VK_SAMPLE_COUNT_1_BIT)
          .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
          .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
          .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
          .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
          .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
          .finalLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
      attachments
          .get(1)
          .format(depthFormat)
          .samples(VK_SAMPLE_COUNT_1_BIT)
          .loadOp(VK_ATTACHMENT_LOAD_OP_CLEAR)
          .storeOp(VK_ATTACHMENT_STORE_OP_STORE)
          .stencilLoadOp(VK_ATTACHMENT_LOAD_OP_DONT_CARE)
          .stencilStoreOp(VK_ATTACHMENT_STORE_OP_DONT_CARE)
          .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED)
          .finalLayout(VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL);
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
      var dep =
          VkSubpassDependency.calloc(1, s)
              .srcSubpass(VK_SUBPASS_EXTERNAL)
              .dstSubpass(0)
              .srcStageMask(
                  VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                      | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT)
              .dstStageMask(
                  VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
                      | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT)
              .srcAccessMask(0)
              .dstAccessMask(
                  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                      | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
      check(
          RenderPassSync.create(
              device,
              VkRenderPassCreateInfo.calloc(s)
                  .sType$Default()
                  .pAttachments(attachments)
                  .pSubpasses(sub)
                  .pDependencies(dep),
              null,
              out),
          "Tile render pass");
      renderPass = out.get(0);
      depthTarget =
          new Image(
              w,
              h,
              depthFormat,
              VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT | VK_IMAGE_USAGE_TRANSFER_SRC_BIT,
              VK_IMAGE_ASPECT_DEPTH_BIT);
      views = new long[images.length];
      framebuffers = new long[images.length];
      for (int i = 0; i < images.length; i++) {
        views[i] = view(images[i], format, VK_IMAGE_ASPECT_COLOR_BIT);
        check(
            vkCreateFramebuffer(
                device,
                VkFramebufferCreateInfo.calloc(s)
                    .sType$Default()
                    .renderPass(renderPass)
                    .pAttachments(s.longs(views[i], depthTarget.view))
                    .width(w)
                    .height(h)
                    .layers(1),
                null,
                out),
            "Tile framebuffer");
        framebuffers[i] = out.get(0);
      }
    }
  }

  void prepare(TileFrame f) {
    if (vertices == null || vertices.capacity < f.vertices.remaining()) {
      if (vertices != null) vertices.close();
      vertices =
          new Buffer(Math.max(65536, f.vertices.remaining()), VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
    }
    MemoryUtil.memCopy(
        MemoryUtil.memAddress(f.vertices),
        MemoryUtil.memAddress(vertices.mapped),
        f.vertices.remaining());
    if (!textures.containsKey(WHITE))
      textures.put(
          WHITE,
          new Tex(
              new UiFrame.TextureSource() {
                public int width() {
                  return 1;
                }

                public int height() {
                  return 1;
                }

                public boolean linear() {
                  return false;
                }

                public boolean repeat() {
                  return false;
                }

                public boolean dynamic() {
                  return false;
                }

                public void read(ByteBuffer b) {
                  b.putInt(0, 0xffffffff);
                }
              }));
    for (var e : f.textures.entrySet()) {
      var source = e.getValue();
      Tex t = textures.get(e.getKey());
      if (t != null && (t.width != source.width() || t.height != source.height())) {
        t.close();
        textures.remove(e.getKey());
        t = null;
      }
      if (t == null) {
        if (textures.size() >= 2048)
          throw new IllegalStateException("Tile texture count budget exceeded");
        t = new Tex(source);
        textures.put(e.getKey(), t);
      } else if (source.dynamic() || source.revision() != t.revision) {
        source.read(t.upload.mapped);
        t.revision = source.revision();
        t.dirty = true;
      }
    }
    // Validate pipelines before submitting any commands.
    for (var draw : f.draws) if (draw.count() > 0) pipeline(key(draw.state()));
  }

  void record(VkCommandBuffer cmd, int index, TileFrame frame) {
    record(cmd, index, frame, null);
  }

  void record(VkCommandBuffer cmd, int index, TileFrame frame, SharedTileOutput shared) {
    pixelsDirty = shared == null;
    if (shared != null && shared.externalOwned)
      try (MemoryStack s = MemoryStack.stackPush()) {
        var acquire =
            VkBufferMemoryBarrier.calloc(1, s)
                .sType$Default()
                .srcAccessMask(0)
                .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_EXTERNAL)
                .dstQueueFamilyIndex(family)
                .buffer(shared.buffer)
                .size(VK_WHOLE_SIZE);
        vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            0,
            null,
            acquire,
            null);
      }
    for (Tex t : textures.values()) if (t.dirty) t.upload(cmd);
    try (MemoryStack s = MemoryStack.stackPush()) {
      var clear = VkClearValue.calloc(2, s);
      clear.get(0).color().float32(0, 0).float32(1, 0).float32(2, 0).float32(3, 0);
      clear.get(1).depthStencil().set(1, 0);
      var begin =
          VkRenderPassBeginInfo.calloc(s)
              .sType$Default()
              .renderPass(renderPass)
              .framebuffer(framebuffers[index])
              .pClearValues(clear);
      begin.renderArea().extent().set(w, h);
      vkCmdBeginRenderPass(cmd, begin, VK_SUBPASS_CONTENTS_INLINE);
      var viewport = VkViewport.calloc(1, s).x(0).y(0).width(w).height(h).minDepth(0).maxDepth(1);
      vkCmdSetViewport(cmd, 0, viewport);
      var scissor = VkRect2D.calloc(1, s);
      scissor.extent().set(w, h);
      vkCmdSetScissor(cmd, 0, scissor);
      vkCmdBindVertexBuffers(cmd, 0, s.longs(vertices.buffer), s.longs(0));
    }
    long lastPipeline = 0;
    for (var draw : frame.draws) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        var st = draw.state();
        long pipeline = pipeline(key(st));
        if (pipeline != lastPipeline) {
          vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
          lastPipeline = pipeline;
        }
        Tex tex = textures.get(draw.texture() == null ? WHITE : draw.texture());
        Tex depthTex = textures.get(draw.depth() == null ? WHITE : draw.depth());
        vkCmdBindDescriptorSets(
            cmd,
            VK_PIPELINE_BIND_POINT_GRAPHICS,
            layout,
            0,
            s.longs(
                tex.set, depthTex.set, textures.get(draw.mask() == null ? WHITE : draw.mask()).set),
            null);
        ByteBuffer params = s.malloc(80).order(ByteOrder.nativeOrder());
        for (float v : draw.matrix()) params.putFloat(v);
        params
            .putFloat(draw.z())
            .putFloat(draw.from())
            .putFloat(draw.to())
            .putInt(draw.shader() | (draw.state().alphaTest() ? 256 : 0))
            .flip();
        vkCmdPushConstants(
            cmd, layout, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, params);
        vkCmdDraw(cmd, draw.count(), 1, draw.first(), 0);
      }
    }
    vkCmdEndRenderPass(cmd);
    try (MemoryStack s = MemoryStack.stackPush()) {
      var memory =
          VkMemoryBarrier.calloc(1, s)
              .sType$Default()
              .srcAccessMask(
                  VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
                      | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
              .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
              | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
              | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          0,
          memory,
          null,
          null);
      long dst = shared != null ? shared.buffer : readback.buffer;
      var copy = VkBufferImageCopy.calloc(1, s);
      copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      copy.imageExtent().set(w, h, 1);
      vkCmdCopyImageToBuffer(
          cmd, colorTarget.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, copy);
      copy.bufferOffset((long) w * h * 4);
      copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
      vkCmdCopyImageToBuffer(
          cmd, depthTarget.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, dst, copy);
      if (shared == null) {
        var host =
            VkBufferMemoryBarrier.calloc(1, s)
                .sType$Default()
                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .buffer(readback.buffer)
                .size(VK_WHOLE_SIZE);
        vkCmdPipelineBarrier(
            cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, null, host, null);
      } else {
        var release =
            VkBufferMemoryBarrier.calloc(1, s)
                .sType$Default()
                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(0)
                .srcQueueFamilyIndex(family)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_EXTERNAL)
                .buffer(shared.buffer)
                .size(VK_WHOLE_SIZE);
        vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
            0,
            null,
            release,
            null);
      }
    }
  }

  private long pipeline(Key k) {
    Long existing = pipelines.get(k);
    if (existing != null) return existing;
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
              .stride(36)
              .inputRate(VK_VERTEX_INPUT_RATE_VERTEX);
      var attrs = VkVertexInputAttributeDescription.calloc(5, s);
      attrs.get(0).location(0).binding(0).format(VK_FORMAT_R32G32_SFLOAT).offset(0);
      attrs.get(1).location(1).binding(0).format(VK_FORMAT_R32G32_SFLOAT).offset(8);
      attrs.get(2).location(2).binding(0).format(VK_FORMAT_R8G8B8A8_UNORM).offset(16);
      attrs.get(3).location(3).binding(0).format(VK_FORMAT_R32G32_SFLOAT).offset(20);
      attrs.get(4).location(4).binding(0).format(VK_FORMAT_R32G32_SFLOAT).offset(28);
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
              .depthTestEnable(k.depthTest)
              .depthWriteEnable(k.depthWrite)
              .depthCompareOp(compare(k.depthFunc))
              .stencilTestEnable(false);
      var attachment =
          VkPipelineColorBlendAttachmentState.calloc(1, s)
              .blendEnable(k.blend)
              .srcColorBlendFactor(blend(k.src))
              .dstColorBlendFactor(blend(k.dst))
              .srcAlphaBlendFactor(blend(k.srcA))
              .dstAlphaBlendFactor(blend(k.dstA))
              .colorBlendOp(equation(k.eq))
              .alphaBlendOp(equation(k.eq))
              .colorWriteMask(k.mask);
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
      LongBuffer out = s.mallocLong(1);
      check(vkCreateGraphicsPipelines(device, 0, ci, null, out), "Tile graphics pipeline");
      long pipeline = out.get(0);
      pipelines.put(k, pipeline);
      return pipeline;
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
      default -> throw new UnsupportedOperationException("blend " + gl);
    };
  }

  private static int compare(int gl) {
    if (gl < 512 || gl > 519) throw new UnsupportedOperationException("compare " + gl);
    return gl - 512;
  }

  private static int equation(int gl) {
    return switch (gl) {
      case 32774 -> VK_BLEND_OP_ADD;
      case 32778 -> VK_BLEND_OP_SUBTRACT;
      case 32779 -> VK_BLEND_OP_REVERSE_SUBTRACT;
      case 32775 -> VK_BLEND_OP_MIN;
      case 32776 -> VK_BLEND_OP_MAX;
      default -> throw new UnsupportedOperationException("blend equation " + gl);
    };
  }

  private int memoryType(int bits, int flags) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var properties = VkPhysicalDeviceMemoryProperties.calloc(s);
      vkGetPhysicalDeviceMemoryProperties(physical, properties);
      for (int i = 0; i < properties.memoryTypeCount(); i++)
        if ((bits & (1 << i)) != 0 && (properties.memoryTypes(i).propertyFlags() & flags) == flags)
          return i;
      throw new IllegalStateException("No Vulkan memory type " + flags);
    }
  }

  private long allocate(VkMemoryRequirements requirements, int flags) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      LongBuffer out = s.mallocLong(1);
      check(
          vkAllocateMemory(
              device,
              VkMemoryAllocateInfo.calloc(s)
                  .sType$Default()
                  .allocationSize(requirements.size())
                  .memoryTypeIndex(memoryType(requirements.memoryTypeBits(), flags)),
              null,
              out),
          "Tile memory");
      return out.get(0);
    }
  }

  private final class Buffer implements AutoCloseable {
    long buffer, memory;
    final int capacity;
    ByteBuffer mapped;

    Buffer(int bytes, int usage) {
      capacity = bytes;
      try (MemoryStack s = MemoryStack.stackPush()) {
        LongBuffer out = s.mallocLong(1);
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
            "Tile buffer");
        buffer = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetBufferMemoryRequirements(device, buffer, req);
        memory = allocate(req, HOST);
        check(vkBindBufferMemory(device, buffer, memory, 0), "Tile buffer memory");
        PointerBuffer ptr = s.mallocPointer(1);
        check(vkMapMemory(device, memory, 0, bytes, 0, ptr), "Tile mapped buffer");
        mapped = MemoryUtil.memByteBuffer(ptr.get(0), bytes);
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

  private long view(long image, int format, int aspect) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var ci =
          VkImageViewCreateInfo.calloc(s)
              .sType$Default()
              .image(image)
              .viewType(VK_IMAGE_VIEW_TYPE_2D)
              .format(format);
      ci.subresourceRange().aspectMask(aspect).levelCount(1).layerCount(1);
      LongBuffer out = s.mallocLong(1);
      check(vkCreateImageView(device, ci, null, out), "Tile image view");
      return out.get(0);
    }
  }

  private final class Image implements AutoCloseable {
    long image, memory, view;

    Image(int width, int height, int format, int usage, int aspect) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        var ci =
            VkImageCreateInfo.calloc(s)
                .sType$Default()
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format)
                .mipLevels(1)
                .arrayLayers(1)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(usage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        ci.extent().set(width, height, 1);
        LongBuffer out = s.mallocLong(1);
        check(vkCreateImage(device, ci, null, out), "Tile image");
        image = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetImageMemoryRequirements(device, image, req);
        memory = allocate(req, VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        check(vkBindImageMemory(device, image, memory, 0), "Tile image memory");
        view = TileGpu.this.view(image, format, aspect);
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

  private final class Tex implements AutoCloseable {
    final int width, height;
    Image image;
    Buffer upload;
    long sampler, set, revision;
    boolean dirty = true, initialized, counted;

    Tex(UiFrame.TextureSource source) {
      width = source.width();
      height = source.height();
      int bytes = Math.multiplyExact(Math.multiplyExact(width, height), 4);
      if (textureBytes + 2L * bytes > 512L * 1024 * 1024)
        throw new IllegalStateException("Tile texture budget 512 MiB exceeded");
      try (MemoryStack s = MemoryStack.stackPush()) {
        image =
            new Image(
                width,
                height,
                VK_FORMAT_R8G8B8A8_UNORM,
                VK_IMAGE_USAGE_TRANSFER_DST_BIT | VK_IMAGE_USAGE_SAMPLED_BIT,
                VK_IMAGE_ASPECT_COLOR_BIT);
        upload = new Buffer(bytes, VK_BUFFER_USAGE_TRANSFER_SRC_BIT);
        source.read(upload.mapped);
        revision = source.revision();
        int filter = source.linear() ? VK_FILTER_LINEAR : VK_FILTER_NEAREST,
            wrap =
                source.repeat()
                    ? VK_SAMPLER_ADDRESS_MODE_REPEAT
                    : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        LongBuffer out = s.mallocLong(1);
        check(
            vkCreateSampler(
                device,
                VkSamplerCreateInfo.calloc(s)
                    .sType$Default()
                    .magFilter(filter)
                    .minFilter(filter)
                    .mipmapMode(VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(wrap)
                    .addressModeV(wrap)
                    .addressModeW(wrap)
                    .maxLod(0),
                null,
                out),
            "Tile sampler");
        sampler = out.get(0);
        check(
            vkAllocateDescriptorSets(
                device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(descriptorPool)
                    .pSetLayouts(s.longs(descriptorLayout)),
                out),
            "Tile texture descriptor");
        set = out.get(0);
        var info =
            VkDescriptorImageInfo.calloc(1, s)
                .sampler(sampler)
                .imageView(image.view)
                .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        var write =
            VkWriteDescriptorSet.calloc(1, s)
                .sType$Default()
                .dstSet(set)
                .dstBinding(0)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1)
                .pImageInfo(info);
        vkUpdateDescriptorSets(device, write, null);
        textureBytes += 2L * bytes;
        counted = true;
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    void upload(VkCommandBuffer cmd) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        barrier(
            cmd,
            s,
            image.image,
            initialized ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            initialized ? VK_ACCESS_SHADER_READ_BIT : 0,
            VK_ACCESS_TRANSFER_WRITE_BIT,
            initialized ? VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT : VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT);
        var copy = VkBufferImageCopy.calloc(1, s);
        copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
        copy.imageExtent().set(width, height, 1);
        vkCmdCopyBufferToImage(
            cmd, upload.buffer, image.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, copy);
        barrier(
            cmd,
            s,
            image.image,
            VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
            VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
            VK_ACCESS_TRANSFER_WRITE_BIT,
            VK_ACCESS_SHADER_READ_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
        initialized = true;
        dirty = false;
      }
    }

    public void close() {
      if (counted) {
        textureBytes -= 8L * width * height;
        counted = false;
      }
      if (set != 0) {
        vkFreeDescriptorSets(device, descriptorPool, set);
        set = 0;
      }
      if (sampler != 0) {
        vkDestroySampler(device, sampler, null);
        sampler = 0;
      }
      if (upload != null) {
        upload.close();
        upload = null;
      }
      if (image != null) {
        image.close();
        image = null;
      }
    }
  }

  private void barrier(
      VkCommandBuffer cmd,
      MemoryStack s,
      long image,
      int oldLayout,
      int newLayout,
      int srcAccess,
      int dstAccess,
      int srcStage,
      int dstStage) {
    var b =
        VkImageMemoryBarrier.calloc(1, s)
            .sType$Default()
            .image(image)
            .oldLayout(oldLayout)
            .newLayout(newLayout)
            .srcAccessMask(srcAccess)
            .dstAccessMask(dstAccess)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
    b.subresourceRange().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).levelCount(1).layerCount(1);
    vkCmdPipelineBarrier(cmd, srcStage, dstStage, 0, null, null, b);
  }

  private void cachePixels() {
    if (pixelsDirty) {
      MemoryUtil.memCopy(
          MemoryUtil.memAddress(readback.mapped),
          MemoryUtil.memAddress(cachedReadback),
          (long) w * h * 6);
      pixelsDirty = false;
    }
  }

  ByteBuffer colorPixels() {
    cachePixels();
    return cachedReadback.slice(0, w * h * 4).order(ByteOrder.nativeOrder());
  }

  ByteBuffer depth16Pixels() {
    cachePixels();
    return cachedReadback.slice(w * h * 4, w * h * 2).order(ByteOrder.nativeOrder());
  }

  ByteBuffer depthPixels() {
    cachePixels();
    for (int p = 0; p < w * h; p++)
      floatDepth.putFloat(p * 4, (cachedReadback.getShort(w * h * 4 + p * 2) & 65535) / 65535f);
    return floatDepth;
  }

  void releaseTargets() {
    if (cachedReadback != null) {
      MemoryUtil.memFree(cachedReadback);
      cachedReadback = null;
    }
    if (floatDepth != null) {
      MemoryUtil.memFree(floatDepth);
      floatDepth = null;
    }
    for (long f : framebuffers) if (f != 0) vkDestroyFramebuffer(device, f, null);
    framebuffers = new long[0];
    for (long v : views) if (v != 0) vkDestroyImageView(device, v, null);
    views = new long[0];
    if (depthTarget != null) {
      depthTarget.close();
      depthTarget = null;
    }
    if (colorTarget != null) {
      colorTarget.close();
      colorTarget = null;
    }
    if (readback != null) {
      readback.close();
      readback = null;
    }
    if (renderPass != 0) {
      vkDestroyRenderPass(device, renderPass, null);
      renderPass = 0;
    }
  }

  public void close() {
    releaseTargets();
    for (long p : pipelines.values()) vkDestroyPipeline(device, p, null);
    pipelines.clear();
    for (Tex t : textures.values()) t.close();
    textures.clear();
    if (vertices != null) {
      vertices.close();
      vertices = null;
    }
    if (vert != 0) {
      vkDestroyShaderModule(device, vert, null);
      vert = 0;
    }
    if (frag != 0) {
      vkDestroyShaderModule(device, frag, null);
      frag = 0;
    }
    if (layout != 0) {
      vkDestroyPipelineLayout(device, layout, null);
      layout = 0;
    }
    if (descriptorPool != 0) {
      vkDestroyDescriptorPool(device, descriptorPool, null);
      descriptorPool = 0;
    }
    if (descriptorLayout != 0) {
      vkDestroyDescriptorSetLayout(device, descriptorLayout, null);
      descriptorLayout = 0;
    }
  }
}
