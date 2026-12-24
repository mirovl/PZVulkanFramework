// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import java.util.*;
import org.lwjgl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Actor-only fork of the existing scene raster. Borrows private Vulkan appearance views; precise
 * CPU actor transforms retain the original viewport. Never changes legacy SceneGpu.
 */
final class ActorSceneRaster implements AutoCloseable {
  private final VkDevice device;
  private final VkPhysicalDevice physical;
  private final long pipelineCache;
  private long descriptorLayout,
      descriptorPool,
      layout,
      renderPass,
      vert,
      frag,
      nativeLayout,
      nativePool,
      instanceLayout,
      instancePool;
  private long[] instanceSets = new long[0];
  private Buffer[] instanceBuffers = new Buffer[0];
  private long[] nativeSets = new long[0];
  private final Map<NativeModelProgram, long[]> nativeModules = new IdentityHashMap<>();
  private final Map<NativeModelProgram, long[]> floatNativeModules = new IdentityHashMap<>();
  private final Map<Key, Long> pipelines = new HashMap<>();
  private final Map<Object, Tex> textures = new IdentityHashMap<>();
  private Buffer vertices, uniforms;
  private long materialLayout, materialPool, materialSet;
  private int uniformStride;
  private long[] views = new long[0], framebuffers = new long[0];
  private Image depthTarget, colorTarget;
  private Buffer readback;
  private ByteBuffer floatDepth, cachedReadback;
  private boolean pixelsDirty;
  private boolean retainedTarget, sampledTarget, d24FloatTarget, externalTarget;
  private SceneFrame externalFrame;
  private long externalCommand;
  private int externalNextDraw;
  private boolean managedTarget;
  private int w, h, depthFormat;
  private SharedModelTarget shared;
  private long textureBytes;
  int destinationX, destinationY, renderX, renderY, renderW, renderH;
  final boolean nativeClip;
  int viewportX, viewportY, viewportW, viewportH;

  void viewport(int x, int y, int w, int h) {
    viewportX = x;
    viewportY = y;
    viewportW = w;
    viewportH = h;
  }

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
      int depthFunc,
      int cull,
      int frontFace,
      SceneFrame.Stencil stencil,
      NativeModelProgram program) {}

  private static Key key(SceneFrame.Draw draw) {
    var s = draw.state();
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
        s.depthFunc(),
        draw.cull(),
        draw.frontFace(),
        WorldStencil.pipeline(draw.stencil()),
        draw.material().nativeProgram);
  }

  ActorSceneRaster(VkDevice d, VkPhysicalDevice p) {
    this(d, p, 0L);
  }

  ActorSceneRaster(VkDevice d, VkPhysicalDevice p, long pipelineCache) {
    device = d;
    physical = p;
    this.pipelineCache = pipelineCache;
    nativeClip = d.getCapabilities().VK_EXT_depth_clip_control;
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
      var ub =
          VkDescriptorSetLayoutBinding.calloc(1, s)
              .binding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC)
              .descriptorCount(1)
              .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
      check(
          vkCreateDescriptorSetLayout(
              device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(ub),
              null,
              out),
          "Scene material layout");
      materialLayout = out.get(0);
      var poolSize =
          VkDescriptorPoolSize.calloc(1, s)
              .type(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC)
              .descriptorCount(1);
      check(
          vkCreateDescriptorPool(
              device,
              VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(1).pPoolSizes(poolSize),
              null,
              out),
          "Scene material pool");
      materialPool = out.get(0);
      check(
          vkAllocateDescriptorSets(
              device,
              VkDescriptorSetAllocateInfo.calloc(s)
                  .sType$Default()
                  .descriptorPool(materialPool)
                  .pSetLayouts(s.longs(materialLayout)),
              out),
          "Scene material set");
      materialSet = out.get(0);
      var nativeBindings = VkDescriptorSetLayoutBinding.calloc(10, s);
      for (int i = 0; i < 10; i++)
        nativeBindings
            .get(i)
            .binding(i)
            .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
            .descriptorCount(1)
            .stageFlags(VK_SHADER_STAGE_FRAGMENT_BIT | VK_SHADER_STAGE_VERTEX_BIT);
      check(
          vkCreateDescriptorSetLayout(
              device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(nativeBindings),
              null,
              out),
          "native sampler layout");
      nativeLayout = out.get(0);
      var ib =
          VkDescriptorSetLayoutBinding.calloc(1, s)
              .binding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
      check(
          vkCreateDescriptorSetLayout(
              device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(ib),
              null,
              out),
          "instance layout");
      instanceLayout = out.get(0);
      check(
          vkCreatePipelineLayout(
              device,
              VkPipelineLayoutCreateInfo.calloc(s)
                  .sType$Default()
                  .pSetLayouts(
                      s.longs(descriptorLayout, materialLayout, nativeLayout, instanceLayout)),
              null,
              out),
          "Scene pipeline layout");
      layout = out.get(0);
      var props = VkPhysicalDeviceProperties.calloc(s);
      vkGetPhysicalDeviceProperties(physical, props);
      long align = props.limits().minUniformBufferOffsetAlignment();
      uniformStride = (int) ((SceneFrame.PARAM_BYTES + align - 1) / align * align);
      if (Integer.toUnsignedLong(props.limits().maxUniformBufferRange()) < SceneFrame.PARAM_BYTES)
        throw new IllegalStateException("Scene uniform range unsupported");
      vert = shader(nativeClip ? "foundation-scene-native.vert.spv" : "foundation-scene.vert.spv");
      frag = shader("scene.frag.spv");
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

  private long module(byte[] raw) {
    ByteBuffer bytes = MemoryUtil.memAlloc(raw.length);
    try (MemoryStack s = MemoryStack.stackPush()) {
      bytes.put(raw).flip();
      var out = s.mallocLong(1);
      check(
          vkCreateShaderModule(
              device, VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(bytes), null, out),
          "native shader module");
      return out.get(0);
    } finally {
      MemoryUtil.memFree(bytes);
    }
  }

  private long shader(String name) {
    ByteBuffer bytes = null;
    try (var in = ActorSceneRaster.class.getResourceAsStream("/pzvk/vulkan/shaders/" + name);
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

  /**
   * The owner supplies one single-sampled RGBA8/D16 pass with color and depth at subpass 0. It
   * retains the pass, framebuffer and sampled images through the submission fence.
   */
  void useExternalD16(long pass, int width, int height) {
    if (pass == 0 || width < 1 || height < 1 || width > 4096 || height > 4096)
      throw new IllegalArgumentException("External D16 chunk target");
    if (!externalTarget || renderPass != pass) {
      releaseTargets();
      externalTarget = true;
      managedTarget = false;
      renderPass = pass;
      depthFormat = VK_FORMAT_D16_UNORM;
    }
    w = width;
    h = height;
    viewport(0, 0, width, height);
  }

  void useShared(SharedModelTarget target) {
    // The framebuffer covers the allocation; viewport/render area follow logical bounds.
    // Reshaping the same images must not destroy compatible pipelines every model draw.
    if (shared == target && renderPass != 0) {
      w = target.width;
      h = target.height;
      return;
    }
    releaseTargets();
    shared = target;
    w = target.width;
    h = target.height;
    depthFormat = target.depthFormat;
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
          .format(depthFormat)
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
          ActorScenePass.create(
              device,
              VkRenderPassCreateInfo.calloc(s)
                  .sType$Default()
                  .pAttachments(attachments)
                  .pSubpasses(sub),
              null,
              out),
          "shared model pass");
      renderPass = out.get(0);
      check(
          vkCreateFramebuffer(
              device,
              VkFramebufferCreateInfo.calloc(s)
                  .sType$Default()
                  .renderPass(renderPass)
                  .pAttachments(s.longs(target.color.view, target.depth.view))
                  .width(target.allocW)
                  .height(target.allocH)
                  .layers(1),
              null,
              out),
          "shared model framebuffer");
      framebuffers = new long[] {out.get(0)};
    }
  }

  void usePrivate(int width, int height) {
    usePrivate(width, height, VK_FORMAT_D32_SFLOAT);
  }

  void usePrivate(int width, int height, int format) {
    usePrivate(width, height, format, false);
  }

  void usePrivateSampled(int width, int height, int format) {
    if (format != VK_FORMAT_D16_UNORM)
      throw new IllegalArgumentException("Body sampled depth requires D16");
    if (renderPass != 0 && !sampledTarget)
      throw new IllegalArgumentException("Sampled private target requires a new raster");
    usePrivate(width, height, format, true);
  }

  void usePrivateD24Float(int width, int height) {
    usePrivate(width, height, VK_FORMAT_D32_SFLOAT_S8_UINT, false, true);
  }

  boolean d24Float() {
    return d24FloatTarget;
  }

  private void usePrivate(int width, int height, int format, boolean sampled) {
    usePrivate(width, height, format, sampled, false);
  }

  private void usePrivate(int width, int height, int format, boolean sampled, boolean floatD24) {
    if (floatD24
        && (sampled || format != VK_FORMAT_D32_SFLOAT_S8_UINT || !WorldD24FloatProfile.enabled()))
      throw new IllegalArgumentException("Float D24 private target policy");
    if (format != VK_FORMAT_D16_UNORM
        && format != VK_FORMAT_D32_SFLOAT
        && format != VK_FORMAT_D32_SFLOAT_S8_UINT
        && format != VK_FORMAT_D24_UNORM_S8_UINT)
      throw new IllegalArgumentException("Actor private depth contract");
    if (retainedTarget
        && w == width
        && h == height
        && depthFormat == format
        && sampledTarget == sampled
        && d24FloatTarget == floatD24) return;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var p = VkFormatProperties.calloc(s);
      vkGetPhysicalDeviceFormatProperties(physical, format, p);
      if ((p.optimalTilingFeatures() & VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT) == 0)
        throw new IllegalArgumentException("Actor private depth unavailable");
    }
    if (sampled)
      try (MemoryStack s = MemoryStack.stackPush()) {
        for (int f : new int[] {VK_FORMAT_R8G8B8A8_UNORM, format}) {
          var p = VkFormatProperties.calloc(s);
          vkGetPhysicalDeviceFormatProperties(physical, f, p);
          int required =
              VK_FORMAT_FEATURE_SAMPLED_IMAGE_BIT
                  | (f == format
                      ? VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT
                      : VK_FORMAT_FEATURE_COLOR_ATTACHMENT_BIT
                          | VK_FORMAT_FEATURE_STORAGE_IMAGE_BIT);
          if ((p.optimalTilingFeatures() & required) != required)
            throw new IllegalArgumentException("Body sampled attachment unavailable " + f);
        }
      }
    releaseTargets();
    retainedTarget = true;
    sampledTarget = sampled;
    d24FloatTarget = floatD24;
    w = width;
    h = height;
    depthFormat = format;
    colorTarget =
        new Image(
            w,
            h,
            VK_FORMAT_R8G8B8A8_UNORM,
            VK_IMAGE_USAGE_STORAGE_BIT
                | VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                | VK_IMAGE_USAGE_TRANSFER_DST_BIT
                | (sampled ? VK_IMAGE_USAGE_SAMPLED_BIT : 0),
            VK_IMAGE_ASPECT_COLOR_BIT);
    depthTarget =
        new Image(
            w,
            h,
            depthFormat,
            VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                | VK_IMAGE_USAGE_TRANSFER_DST_BIT
                | (sampled ? VK_IMAGE_USAGE_SAMPLED_BIT : 0),
            FoundationDepth.aspects(depthFormat));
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
          .format(depthFormat)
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
          ActorScenePass.create(
              device,
              VkRenderPassCreateInfo.calloc(s)
                  .sType$Default()
                  .pAttachments(attachments)
                  .pSubpasses(sub),
              null,
              out),
          "shared model pass");
      renderPass = out.get(0);
      check(
          vkCreateFramebuffer(
              device,
              VkFramebufferCreateInfo.calloc(s)
                  .sType$Default()
                  .renderPass(renderPass)
                  .pAttachments(s.longs(colorTarget.view, depthTarget.view))
                  .width(w)
                  .height(h)
                  .layers(1),
              null,
              out),
          "shared model framebuffer");
      framebuffers = new long[] {out.get(0)};
    }
  }

  long passHandle() {
    return renderPass;
  }

  long framebufferHandle() {
    return framebuffers[0];
  }

  int width() {
    return w;
  }

  int height() {
    return h;
  }

  long colorImage() {
    return colorTarget.image;
  }

  long colorView() {
    return colorTarget.view;
  }

  long depthImage() {
    return depthTarget.image;
  }

  long depthView() {
    return depthTarget.view;
  }

  int depthFormat() {
    return depthFormat;
  }

  /**
   * Both images must already be initialized in GENERAL; the load/store pass preserves other pixels.
   */
  void clearOwnedRegion(VkCommandBuffer cmd, int x, int y, int width, int height) {
    if (!retainedTarget
        || x < 0
        || y < 0
        || width < 1
        || height < 1
        || (long) x + width > w
        || (long) y + height > h) throw new IllegalArgumentException("Owned clear region");
    try (var s = MemoryStack.stackPush()) {
      var begin =
          VkRenderPassBeginInfo.calloc(s)
              .sType$Default()
              .renderPass(renderPass)
              .framebuffer(framebuffers[0]);
      begin.renderArea().offset().set(x, y);
      begin.renderArea().extent().set(width, height);
      vkCmdBeginRenderPass(cmd, begin, VK_SUBPASS_CONTENTS_INLINE);
      var clear = VkClearAttachment.calloc(2, s);
      clear.get(0).aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).colorAttachment(0);
      clear.get(0).clearValue().color().float32(0, 0).float32(1, 0).float32(2, 0).float32(3, 0);
      clear.get(1).aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
      clear.get(1).clearValue().depthStencil().set(1, 0);
      var rect = VkClearRect.calloc(1, s).baseArrayLayer(0).layerCount(1);
      rect.rect().offset().set(x, y);
      rect.rect().extent().set(width, height);
      vkCmdClearAttachments(cmd, clear, rect);
      vkCmdEndRenderPass(cmd);
    }
  }

  void clearOwned(VkCommandBuffer cmd, float[] color) {
    if (!retainedTarget) throw new IllegalStateException("Owned clear contract");
    try (var s = MemoryStack.stackPush()) {
      for (Image im : new Image[] {colorTarget, depthTarget}) {
        int aspect =
            im == colorTarget ? VK_IMAGE_ASPECT_COLOR_BIT : FoundationDepth.aspects(depthFormat);
        var b =
            VkImageMemoryBarrier.calloc(1, s)
                .sType$Default()
                .image(im.image)
                .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
                .newLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
                .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        b.subresourceRange().aspectMask(aspect).levelCount(1).layerCount(1);
        vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            0,
            null,
            null,
            b);
        var range =
            VkImageSubresourceRange.calloc(1, s).aspectMask(aspect).levelCount(1).layerCount(1);
        if (im == colorTarget) {
          var value = VkClearColorValue.calloc(s);
          for (int i = 0; i < 4; i++) value.float32(i, color[i]);
          vkCmdClearColorImage(cmd, im.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, value, range);
        } else
          vkCmdClearDepthStencilImage(
              cmd,
              im.image,
              VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
              VkClearDepthStencilValue.calloc(s).depth(1),
              range);
        b.oldLayout(VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL)
            .newLayout(VK_IMAGE_LAYOUT_GENERAL)
            .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
            .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            0,
            null,
            null,
            b);
      }
    }
  }

  void copyOwnedColor(VkCommandBuffer cmd, FoundationResources.Target target) {
    try (var s = MemoryStack.stackPush()) {
      barrier(
          cmd,
          s,
          colorTarget.image,
          VK_IMAGE_LAYOUT_GENERAL,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
          VK_ACCESS_TRANSFER_READ_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      FoundationResources.imageBarrier(
          cmd,
          s,
          target.color,
          target.ready ? VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL : VK_IMAGE_LAYOUT_UNDEFINED,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          target.ready ? VK_ACCESS_MEMORY_READ_BIT : 0,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      var copy = VkImageCopy.calloc(1, s);
      copy.srcSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      copy.dstSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      copy.extent().set(w, h, 1);
      vkCmdCopyImage(
          cmd,
          colorTarget.image,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          target.color.image,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          copy);
      FoundationResources.imageBarrier(
          cmd,
          s,
          target.color,
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_SHADER_READ_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_VERTEX_SHADER_BIT | VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
      barrier(
          cmd,
          s,
          colorTarget.image,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          VK_IMAGE_LAYOUT_GENERAL,
          VK_ACCESS_TRANSFER_READ_BIT,
          VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT);
    }
  }

  void importDestination(VkCommandBuffer cmd, long buffer, int width, int height) {
    copyDestination(cmd, buffer, width, height, true, false);
  }

  void exportDestination(VkCommandBuffer cmd, long buffer, int width, int height) {
    copyDestination(cmd, buffer, width, height, false, false);
  }

  void importDestination(VkCommandBuffer cmd, long buffer, int width, int height, boolean stencil) {
    copyDestination(cmd, buffer, width, height, true, stencil);
  }

  void exportDestination(VkCommandBuffer cmd, long buffer, int width, int height, boolean stencil) {
    copyDestination(cmd, buffer, width, height, false, stencil);
  }

  private void copyDestination(
      VkCommandBuffer cmd, long buffer, int width, int height, boolean input, boolean stencil) {
    if (stencil && depthFormat != VK_FORMAT_D32_SFLOAT_S8_UINT)
      throw new IllegalArgumentException("Private stencil requires D32S8");
    if (!retainedTarget || width < 1 || height < 1 || width > w || height > h)
      throw new IllegalArgumentException("Private actor target bounds");
    try (MemoryStack s = MemoryStack.stackPush()) {
      Image[] images = {colorTarget, depthTarget};
      for (int i = 0; i < 2; i++) {
        int aspect = i == 0 ? VK_IMAGE_ASPECT_COLOR_BIT : VK_IMAGE_ASPECT_DEPTH_BIT;
        Image im = images[i];
        // Input overwrites exactly the region that is used by the pass and exported.
        var b =
            VkImageMemoryBarrier.calloc(1, s)
                .sType$Default()
                .image(im.image)
                .oldLayout(input ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_GENERAL)
                .newLayout(
                    input
                        ? VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL
                        : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
                .srcAccessMask(input ? 0 : VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT)
                .dstAccessMask(input ? VK_ACCESS_TRANSFER_WRITE_BIT : VK_ACCESS_TRANSFER_READ_BIT)
                .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
        b.subresourceRange()
            .aspectMask(i == 0 ? aspect : FoundationDepth.aspects(depthFormat))
            .levelCount(1)
            .layerCount(1);
        vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            0,
            null,
            null,
            b);
        var region = VkBufferImageCopy.calloc(i == 1 && stencil ? 2 : 1, s);
        region.get(0).bufferOffset((long) i * width * height * 4);
        region.get(0).imageSubresource().aspectMask(aspect).layerCount(1);
        region.get(0).imageOffset().set(destinationX, destinationY, 0);
        region.get(0).imageExtent().set(width, height, 1);
        if (i == 1 && stencil) {
          region.get(1).bufferOffset((long) width * height * 8);
          region.get(1).imageSubresource().aspectMask(VK_IMAGE_ASPECT_STENCIL_BIT).layerCount(1);
          region.get(1).imageOffset().set(destinationX, destinationY, 0);
          region.get(1).imageExtent().set(width, height, 1);
        }
        if (input)
          vkCmdCopyBufferToImage(
              cmd, buffer, im.image, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, region);
        else
          vkCmdCopyImageToBuffer(
              cmd, im.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer, region);
        b.oldLayout(
                input ? VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL)
            .newLayout(VK_IMAGE_LAYOUT_GENERAL)
            .srcAccessMask(input ? VK_ACCESS_TRANSFER_WRITE_BIT : VK_ACCESS_TRANSFER_READ_BIT)
            .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
        vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            0,
            null,
            null,
            b);
      }
    }
  }

  void resize(int width, int height) {
    resize(width, height, false);
  }

  void resizeManaged(int width, int height) {
    resize(width, height, true);
  }

  long managedBuffer() {
    if (!managedTarget) throw new IllegalStateException("Not a managed target");
    return readback.buffer;
  }

  int managedBytes() {
    return (w * h * 6 + 3) & ~3;
  }

  void retainTextures(Set<Object> keys) {
    textures
        .entrySet()
        .removeIf(
            e -> {
              if (e.getKey() != WHITE && !keys.contains(e.getKey())) {
                e.getValue().close();
                return true;
              }
              return false;
            });
  }

  private void resize(int width, int height, boolean managed) {
    if (w == width && h == height && renderPass != 0 && managedTarget == managed && !externalTarget)
      return;
    if ((long) width * height * 8 > 128L * 1024 * 1024)
      throw new UnsupportedOperationException("Chunk cache exceeds 128 MiB transfer budget");
    releaseTargets();
    managedTarget = managed;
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
    readback =
        new Buffer(
            (w * h * 6 + 3) & ~3,
            VK_BUFFER_USAGE_TRANSFER_DST_BIT | (managed ? VK_BUFFER_USAGE_TRANSFER_SRC_BIT : 0),
            !managed);
    if (!managed) {
      floatDepth = MemoryUtil.memAlloc(w * h * 4).order(ByteOrder.nativeOrder());
      cachedReadback = MemoryUtil.memAlloc(w * h * 6).order(ByteOrder.nativeOrder());
    }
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
          ActorScenePass.create(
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

  private void validateExternalFrame(SceneFrame frame) {
    if (frame.width != w
        || frame.height != h
        || frame.draws.isEmpty()
        || frame.draws.size() > 128
        || frame.vertices.remaining() > ActorBatchPacket.MAX_BYTES
        || frame.textures.size() > 127)
      throw new IllegalArgumentException("External D16 frame bounds");
    frame.validate();
    for (var source : frame.textures.values()) {
      if (!(source instanceof ActorSceneImage image)
          || image.atlas == null
          || image.atlas.refs <= 0)
        throw new IllegalArgumentException("External D16 requires pinned resident atlas sources");
      image.valid();
    }
    for (var draw : frame.draws) {
      var material = draw.material();
      if (draw.count() == 0
          || draw.stencil() != null
          || material.instanceData != null
          || material.instanceCount != 1)
        throw new IllegalArgumentException(
            "External D16 requires an uninstanced draw without stencil");
      if (draw.texture() != null && !frame.textures.containsKey(draw.texture()))
        throw new IllegalArgumentException("External D16 missing diffuse source");
      if (material.nativeProgram != null) {
        if (!nativeClip
            || !WorldPrograms.owns(material.nativeProgram)
            || material.nativeTextures == null
            || material.nativeTextures.length != material.nativeProgram.samplers.size())
          throw new IllegalArgumentException("External D16 native material contract");
        for (Object key : material.nativeTextures)
          if (!frame.textures.containsKey(key))
            throw new IllegalArgumentException("External D16 missing native sampler source");
      }
    }
  }

  void prepare(SceneFrame f) {
    if (externalTarget) {
      externalFrame = null;
      externalCommand = 0;
      externalNextDraw = 0;
      validateExternalFrame(f);
      retainTextures(f.textures.keySet());
    }
    if (d24FloatTarget)
      for (var draw : f.draws)
        if (draw.count() > 0 && !WorldD24FloatPrograms.eligible(draw.material().nativeProgram))
          throw new UnsupportedOperationException(
              "Float D24 requires an audited explicit depth program");
    if (vertices == null || vertices.capacity < f.vertices.remaining()) {
      if (vertices != null) vertices.close();
      vertices =
          new Buffer(Math.max(65536, f.vertices.remaining()), VK_BUFFER_USAGE_VERTEX_BUFFER_BIT);
    }
    // CPU producers may supply heap snapshots. Never treat a heap buffer as a native address.
    vertices.mapped.duplicate().clear().put(f.vertices.duplicate());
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
      if (source instanceof ActorSceneImage own) {
        own.valid();
        if (own.body != null && own.body.device.device.address() != device.address())
          throw new IllegalArgumentException("Foreign body Vulkan device");
        if (own.body != null && own.body.raster == this)
          throw new IllegalArgumentException("Body source attachment feedback");
      }
      Tex t = textures.get(e.getKey());
      if (t != null
          && (t.width != source.width()
              || t.height != source.height()
              || (source instanceof ActorSceneImage own
                  && (t.externalView != own.view
                      || t.externalLayout != own.layout
                      || t.revision != own.generation
                      || t.linear != own.linear()
                      || t.repeat != own.repeat()
                      || t.minLinear != own.minLinear
                      || t.mipLinear != own.mipLinear
                      || t.levels != own.levels))
              || (source instanceof SharedModelTarget.Source sharedSource
                  && (t.externalView != sharedSource.image.view
                      || t.linear != source.linear()
                      || t.repeat != source.repeat()
                      || t.minLinear != sharedSource.minLinear
                      || t.mipLinear != sharedSource.mipLinear)))) {
        t.close();
        textures.remove(e.getKey());
        t = null;
      }
      if (t == null) {
        if (textures.size() >= 128)
          throw new IllegalStateException("Tile texture count budget exceeded");
        t = new Tex(source);
        textures.put(e.getKey(), t);
      } else if (source.dynamic() || source.revision() != t.revision) {
        source.read(t.upload.mapped);
        t.revision = source.revision();
        t.dirty = true;
      }
    }
    int bytes = Math.multiplyExact(Math.max(f.draws.size(), 1), uniformStride);
    if (bytes > 16 * 1024 * 1024) throw new IllegalArgumentException("Scene material budget");
    if (uniforms == null || uniforms.capacity < bytes) {
      if (uniforms != null) uniforms.close();
      uniforms = new Buffer(bytes, VK_BUFFER_USAGE_UNIFORM_BUFFER_BIT);
      try (MemoryStack s = MemoryStack.stackPush()) {
        var info =
            VkDescriptorBufferInfo.calloc(1, s)
                .buffer(uniforms.buffer)
                .offset(0)
                .range(SceneFrame.PARAM_BYTES);
        var write =
            VkWriteDescriptorSet.calloc(1, s)
                .sType$Default()
                .dstSet(materialSet)
                .dstBinding(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_UNIFORM_BUFFER_DYNAMIC)
                .pBufferInfo(info);
        vkUpdateDescriptorSets(device, write, null);
      }
    }
    for (int i = 0; i < f.draws.size(); i++) {
      var values = f.draws.get(i).material().values;
      for (int j = 0; j < values.length; j++)
        uniforms.mapped.putFloat(i * uniformStride + j * 4, values[j]);
    }
    if (f.draws.stream().anyMatch(d -> d.material().nativeProgram != null)) prepareNativeSets(f);
    if (f.draws.stream().anyMatch(d -> d.material().instanceData != null)) prepareInstances(f);
    // Validate pipelines before submitting any commands.
    for (var draw : f.draws) if (draw.count() > 0) pipeline(key(draw));
    if (externalTarget) externalFrame = f;
  }

  private void prepareInstances(SceneFrame frame) {
    int count = frame.draws.size();
    if (count > 128) throw new UnsupportedOperationException("instance draw budget");
    try (MemoryStack s = MemoryStack.stackPush()) {
      if (instanceSets.length < count) {
        if (instancePool != 0) vkDestroyDescriptorPool(device, instancePool, null);
        instancePool = 0;
        instanceSets = new long[0];
        for (var b : instanceBuffers) if (b != null) b.close();
        instanceBuffers = new Buffer[0];
        var out = s.mallocLong(1);
        check(
            vkCreateDescriptorPool(
                device,
                VkDescriptorPoolCreateInfo.calloc(s)
                    .sType$Default()
                    .maxSets(count)
                    .pPoolSizes(
                        VkDescriptorPoolSize.calloc(1, s)
                            .type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                            .descriptorCount(count)),
                null,
                out),
            "instance pool");
        instancePool = out.get(0);
        var layouts = s.mallocLong(count);
        for (int i = 0; i < count; i++) layouts.put(i, instanceLayout);
        var sets = s.mallocLong(count);
        check(
            vkAllocateDescriptorSets(
                device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(instancePool)
                    .pSetLayouts(layouts),
                sets),
            "instance sets");
        instanceSets = new long[count];
        sets.get(instanceSets);
        instanceBuffers = new Buffer[count];
      }
      long total = 0;
      for (int i = 0; i < count; i++) {
        var m = frame.draws.get(i).material();
        if (m.instanceData == null) continue;
        int bytes = m.instanceData.remaining();
        total += bytes;
        if (m.nativeProgram == null
            || !m.nativeProgram.instanced
            || m.instanceCount < 1
            || m.instanceCount > 128
            || bytes < 16
            || bytes > 1048576
            || total > 1048576) throw new UnsupportedOperationException("instance data budget");
        Buffer b = instanceBuffers[i];
        if (b == null || b.capacity < bytes) {
          if (b != null) b.close();
          b = instanceBuffers[i] = new Buffer(bytes, VK_BUFFER_USAGE_STORAGE_BUFFER_BIT);
        }
        b.mapped.duplicate().clear().put(m.instanceData.duplicate());
        var info = VkDescriptorBufferInfo.calloc(1, s).buffer(b.buffer).offset(0).range(bytes);
        vkUpdateDescriptorSets(
            device,
            VkWriteDescriptorSet.calloc(1, s)
                .sType$Default()
                .dstSet(instanceSets[i])
                .dstBinding(0)
                .descriptorCount(1)
                .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .pBufferInfo(info),
            null);
      }
    }
  }

  private void prepareNativeSets(SceneFrame frame) {
    if (frame.draws.size() > 128)
      throw new UnsupportedOperationException("native material descriptor budget");
    try (MemoryStack s = MemoryStack.stackPush()) {
      if (nativeSets.length < frame.draws.size()) {
        if (nativePool != 0) vkDestroyDescriptorPool(device, nativePool, null);
        nativePool = 0;
        nativeSets = new long[0];
        var out = s.mallocLong(1);
        check(
            vkCreateDescriptorPool(
                device,
                VkDescriptorPoolCreateInfo.calloc(s)
                    .sType$Default()
                    .maxSets(frame.draws.size())
                    .pPoolSizes(
                        VkDescriptorPoolSize.calloc(1, s)
                            .type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                            .descriptorCount(frame.draws.size() * 10)),
                null,
                out),
            "native sampler pool");
        nativePool = out.get(0);
        var layouts = s.mallocLong(frame.draws.size());
        for (int i = 0; i < frame.draws.size(); i++) layouts.put(i, nativeLayout);
        var sets = s.mallocLong(frame.draws.size());
        check(
            vkAllocateDescriptorSets(
                device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(nativePool)
                    .pSetLayouts(layouts),
                sets),
            "native sampler sets");
        nativeSets = new long[frame.draws.size()];
        sets.get(nativeSets);
      }
      for (int draw = 0; draw < frame.draws.size(); draw++) {
        var material = frame.draws.get(draw).material();
        if (material.nativeProgram == null) continue;
        for (int binding = 0; binding < 10; binding++) {
          Object key =
              binding < material.nativeTextures.length ? material.nativeTextures[binding] : null;
          Tex tex = textures.get(key == null ? WHITE : key);
          if (tex == null) throw new IllegalStateException("Native shader texture missing");
          var info =
              VkDescriptorImageInfo.calloc(1, s)
                  .sampler(tex.sampler)
                  .imageView(tex.externalView != 0 ? tex.externalView : tex.image.view)
                  .imageLayout(
                      tex.externalView != 0
                          ? tex.externalLayout
                          : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
          vkUpdateDescriptorSets(
              device,
              VkWriteDescriptorSet.calloc(1, s)
                  .sType$Default()
                  .dstSet(nativeSets[draw])
                  .dstBinding(binding)
                  .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                  .descriptorCount(1)
                  .pImageInfo(info),
              null);
        }
      }
    }
  }

  /** Record uploads before the chunk owner's clear pass begins. */
  void recordExternalPrepass(VkCommandBuffer cmd, SceneFrame frame) {
    if (!externalTarget || externalFrame != frame || externalCommand != 0)
      throw new IllegalStateException("External D16 frame has no prepared prepass");
    uploadDirtyTextures(cmd);
    externalCommand = cmd.address();
  }

  /** Record ordered draws inside the chunk owner's active render pass. */
  void recordExternalDraws(VkCommandBuffer cmd, SceneFrame frame, int firstDraw, int endDraw) {
    if (!externalTarget
        || externalFrame != frame
        || externalCommand != cmd.address()
        || firstDraw != externalNextDraw
        || endDraw <= firstDraw
        || endDraw > frame.draws.size())
      throw new IllegalStateException("External D16 draw range is not the next prepared range");
    if (viewportX < 0
        || viewportY < 0
        || viewportW < 1
        || viewportH < 1
        || (long) viewportX + viewportW > w
        || (long) viewportY + viewportH > h)
      throw new IllegalArgumentException("External D16 viewport bounds");
    recordPreparedDraws(cmd, frame, firstDraw, endDraw);
    externalNextDraw = endDraw;
    if (endDraw == frame.draws.size()) {
      externalFrame = null;
      externalCommand = 0;
    }
  }

  /** Called after abandoning a recording without submitting it. */
  void discardExternalRecording() {
    if (!externalTarget) throw new IllegalStateException("No external D16 recording");
    externalFrame = null;
    externalCommand = 0;
    externalNextDraw = 0;
    var white = textures.get(WHITE);
    if (white != null) {
      white.initialized = false;
      white.dirty = true;
    }
  }

  private void uploadDirtyTextures(VkCommandBuffer cmd) {
    for (Tex t : textures.values()) if (t.dirty) t.upload(cmd);
  }

  void record(VkCommandBuffer cmd, int index, SceneFrame frame) {
    recordRange(cmd, index, frame, 0, frame.draws.size());
  }

  void recordRange(VkCommandBuffer cmd, int index, SceneFrame frame, int firstDraw, int endDraw) {
    if (externalTarget)
      throw new IllegalStateException("External D16 must record inside the owner's render pass");
    if ((firstDraw != 0 || endDraw != frame.draws.size()) && shared == null && !retainedTarget)
      throw new IllegalArgumentException("Partial model pass requires retained attachments");
    var sampledBodies = Collections.newSetFromMap(new IdentityHashMap<WorldBodyPair, Boolean>());
    for (int i = firstDraw; i < endDraw; i++) {
      var draw = frame.draws.get(i);
      var keys = new ArrayList<Object>();
      keys.add(draw.texture());
      if (draw.material().nativeTextures != null)
        Collections.addAll(keys, draw.material().nativeTextures);
      for (Object key : keys) {
        var source = frame.textures.get(key);
        if (source instanceof ActorSceneImage image && image.body != null) {
          image.valid();
          if (image.body.raster == this)
            throw new IllegalArgumentException("Body source attachment feedback");
          sampledBodies.add(image.body);
        }
      }
    }
    for (var pair : sampledBodies) pair.sampleBarrier(cmd);
    pixelsDirty = true;
    uploadDirtyTextures(cmd);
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
      begin.renderArea().offset().set(renderX, renderY);
      begin.renderArea().extent().set(renderW == 0 ? w : renderW, renderH == 0 ? h : renderH);
      vkCmdBeginRenderPass(cmd, begin, VK_SUBPASS_CONTENTS_INLINE);
    }
    recordPreparedDraws(cmd, frame, firstDraw, endDraw);
    vkCmdEndRenderPass(cmd);
    if (shared != null || retainedTarget) return;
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
      var copy = VkBufferImageCopy.calloc(1, s);
      copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      copy.imageExtent().set(w, h, 1);
      vkCmdCopyImageToBuffer(
          cmd, colorTarget.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, readback.buffer, copy);
      copy.bufferOffset((long) w * h * 4);
      copy.imageSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
      vkCmdCopyImageToBuffer(
          cmd, depthTarget.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, readback.buffer, copy);
      var host =
          VkBufferMemoryBarrier.calloc(1, s)
              .sType$Default()
              .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
              .dstAccessMask(managedTarget ? VK_ACCESS_TRANSFER_READ_BIT : VK_ACCESS_HOST_READ_BIT)
              .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .buffer(readback.buffer)
              .size(VK_WHOLE_SIZE);
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          managedTarget ? VK_PIPELINE_STAGE_TRANSFER_BIT : VK_PIPELINE_STAGE_HOST_BIT,
          0,
          null,
          host,
          null);
    }
  }

  private void recordPreparedDraws(
      VkCommandBuffer cmd, SceneFrame frame, int firstDraw, int endDraw) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var viewport =
          VkViewport.calloc(1, s)
              .x(viewportX)
              .y(viewportY)
              .width(viewportW == 0 ? w : viewportW)
              .height(viewportH == 0 ? h : viewportH)
              .minDepth(0)
              .maxDepth(1);
      vkCmdSetViewport(cmd, 0, viewport);
      var scissor = VkRect2D.calloc(1, s);
      scissor.offset().set(frame.sx, frame.sy);
      scissor.extent().set(frame.sw, frame.sh);
      vkCmdSetScissor(cmd, 0, scissor);
      vkCmdBindVertexBuffers(cmd, 0, s.longs(vertices.buffer), s.longs(0));
    }
    long lastPipeline = 0;
    int drawIndex = firstDraw;
    for (int part = firstDraw; part < endDraw; part++) {
      var draw = frame.draws.get(part);
      try (MemoryStack s = MemoryStack.stackPush()) {
        var st = draw.state();
        long pipeline = pipeline(key(draw));
        if (draw.stencil() != null) {
          WorldStencil.valid(draw.stencil());
          if (!FoundationDepth.stencil(depthFormat))
            throw new IllegalArgumentException("Stencil draw without attachment");
          var faces = new SceneFrame.StencilFace[] {draw.stencil().front(), draw.stencil().back()};
          for (int i = 0; i < 2; i++) {
            int side = i == 0 ? VK_STENCIL_FACE_FRONT_BIT : VK_STENCIL_FACE_BACK_BIT;
            vkCmdSetStencilCompareMask(cmd, side, faces[i].compareMask());
            vkCmdSetStencilWriteMask(cmd, side, faces[i].writeMask());
            vkCmdSetStencilReference(cmd, side, faces[i].ref());
          }
        }
        if (pipeline != lastPipeline) {
          vkCmdBindPipeline(cmd, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
          lastPipeline = pipeline;
        }
        var scissor = VkRect2D.calloc(1, s);
        if (draw.hasScissor()) {
          scissor.offset().set(draw.sx(), draw.sy());
          scissor.extent().set(draw.sw(), draw.sh());
        } else {
          scissor.offset().set(frame.sx, frame.sy);
          scissor.extent().set(frame.sw, frame.sh);
        }
        vkCmdSetScissor(cmd, 0, scissor);
        Tex tex = textures.get(draw.texture() == null ? WHITE : draw.texture());
        vkCmdBindDescriptorSets(
            cmd,
            VK_PIPELINE_BIND_POINT_GRAPHICS,
            layout,
            0,
            s.longs(tex.set, materialSet),
            s.ints(drawIndex * uniformStride));
        if (draw.material().nativeProgram != null)
          vkCmdBindDescriptorSets(
              cmd,
              VK_PIPELINE_BIND_POINT_GRAPHICS,
              layout,
              2,
              s.longs(nativeSets[drawIndex]),
              null);
        if (draw.material().instanceData != null)
          vkCmdBindDescriptorSets(
              cmd,
              VK_PIPELINE_BIND_POINT_GRAPHICS,
              layout,
              3,
              s.longs(instanceSets[drawIndex]),
              null);
        drawIndex++;
        vkCmdDraw(cmd, draw.count(), draw.material().instanceCount, draw.first(), 0);
      }
    }
  }

  private long pipeline(Key k) {
    Long existing = pipelines.get(k);
    if (existing != null) return existing;
    try (MemoryStack s = MemoryStack.stackPush()) {
      if (d24FloatTarget && k.program == null)
        throw new UnsupportedOperationException("Float D24 default depth program");
      var moduleCache = d24FloatTarget ? floatNativeModules : nativeModules;
      long vs = vert, fs = frag;
      if (k.program != null) {
        long[] modules = moduleCache.get(k.program);
        if (modules == null) {
          long v = module(k.program.vertex);
          try {
            modules =
                new long[] {
                  v,
                  module(
                      d24FloatTarget
                          ? WorldD24FloatPrograms.fragment(k.program)
                          : k.program.fragment)
                };
          } catch (Throwable e) {
            vkDestroyShaderModule(device, v, null);
            throw e;
          }
          moduleCache.put(k.program, modules);
        }
        vs = modules[0];
        fs = modules[1];
      }
      var stages = VkPipelineShaderStageCreateInfo.calloc(2, s);
      stages
          .get(0)
          .sType$Default()
          .stage(VK_SHADER_STAGE_VERTEX_BIT)
          .module(vs)
          .pName(s.UTF8("main"));
      stages
          .get(1)
          .sType$Default()
          .stage(VK_SHADER_STAGE_FRAGMENT_BIT)
          .module(fs)
          .pName(s.UTF8("main"));
      var binding =
          VkVertexInputBindingDescription.calloc(1, s)
              .binding(0)
              .stride(SceneFrame.STRIDE)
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
      if (nativeClip)
        viewport.pNext(
            VkPipelineViewportDepthClipControlCreateInfoEXT.calloc(s)
                .sType$Default()
                .negativeOneToOne(k.program == null || WorldPrograms.owns(k.program)));
      var raster =
          VkPipelineRasterizationStateCreateInfo.calloc(s)
              .sType$Default()
              .polygonMode(VK_POLYGON_MODE_FILL)
              .cullMode(k.cull)
              .frontFace(k.frontFace)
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
              .stencilTestEnable(k.stencil != null);
      if (k.stencil != null) {
        stencil(depth.front(), k.stencil.front());
        stencil(depth.back(), k.stencil.back());
      }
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
              .pDynamicStates(
                  k.stencil == null
                      ? s.ints(VK_DYNAMIC_STATE_VIEWPORT, VK_DYNAMIC_STATE_SCISSOR)
                      : s.ints(
                          VK_DYNAMIC_STATE_VIEWPORT,
                          VK_DYNAMIC_STATE_SCISSOR,
                          VK_DYNAMIC_STATE_STENCIL_COMPARE_MASK,
                          VK_DYNAMIC_STATE_STENCIL_WRITE_MASK,
                          VK_DYNAMIC_STATE_STENCIL_REFERENCE));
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
      check(
          vkCreateGraphicsPipelines(device, pipelineCache, ci, null, out),
          "Tile graphics pipeline");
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

  private static int stencilOp(int gl) {
    return switch (gl) {
      case 7680 -> VK_STENCIL_OP_KEEP;
      case 0 -> VK_STENCIL_OP_ZERO;
      case 7681 -> VK_STENCIL_OP_REPLACE;
      case 7682 -> VK_STENCIL_OP_INCREMENT_AND_CLAMP;
      case 7683 -> VK_STENCIL_OP_DECREMENT_AND_CLAMP;
      case 5386 -> VK_STENCIL_OP_INVERT;
      case 34055 -> VK_STENCIL_OP_INCREMENT_AND_WRAP;
      case 34056 -> VK_STENCIL_OP_DECREMENT_AND_WRAP;
      default -> throw new UnsupportedOperationException("stencil op " + gl);
    };
  }

  private static void stencil(VkStencilOpState out, SceneFrame.StencilFace f) {
    out.compareOp(compare(f.func()))
        .reference(f.ref())
        .compareMask(f.compareMask())
        .writeMask(f.writeMask())
        .failOp(stencilOp(f.fail()))
        .depthFailOp(stencilOp(f.depthFail()))
        .passOp(stencilOp(f.pass()));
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
      this(bytes, usage, true);
    }

    Buffer(int bytes, int usage, boolean host) {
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
        memory = allocate(req, host ? HOST : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT);
        check(vkBindBufferMemory(device, buffer, memory, 0), "Tile buffer memory");
        if (host) {
          PointerBuffer ptr = s.mallocPointer(1);
          check(vkMapMemory(device, memory, 0, bytes, 0, ptr), "Tile mapped buffer");
          mapped = MemoryUtil.memByteBuffer(ptr.get(0), bytes);
        }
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
        view = ActorSceneRaster.this.view(image, format, aspect);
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
    long externalView;
    int externalLayout = VK_IMAGE_LAYOUT_GENERAL;
    boolean linear, repeat, minLinear, mipLinear;
    int levels = 1;
    Image image;
    Buffer upload;
    long sampler, set, revision;
    boolean dirty = true, initialized, counted;

    Tex(UiFrame.TextureSource source) {
      width = source.width();
      height = source.height();
      linear = source.linear();
      repeat = source.repeat();
      int bytes = Math.multiplyExact(Math.multiplyExact(width, height), 4);
      if (textureBytes + 2L * bytes > 512L * 1024 * 1024)
        throw new IllegalStateException("Tile texture budget 512 MiB exceeded");
      try (MemoryStack s = MemoryStack.stackPush()) {
        if (source instanceof ActorSceneImage own) {
          externalView = own.view;
          revision = own.generation;
          externalLayout = own.layout;
          dirty = false;
          initialized = true;
        } else if (source instanceof SharedModelTarget.Source sharedSource) {
          externalView = sharedSource.image.view;
          dirty = false;
          initialized = true;
        } else {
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
        }
        int filter = source.linear() ? VK_FILTER_LINEAR : VK_FILTER_NEAREST,
            wrap =
                source.repeat()
                    ? VK_SAMPLER_ADDRESS_MODE_REPEAT
                    : VK_SAMPLER_ADDRESS_MODE_CLAMP_TO_EDGE;
        minLinear = linear;
        if (source instanceof ActorSceneImage own) {
          minLinear = own.minLinear;
          mipLinear = own.mipLinear;
          levels = own.levels;
        }
        if (source instanceof SharedModelTarget.Source sharedSource) {
          minLinear = sharedSource.minLinear;
          mipLinear = sharedSource.mipLinear;
          levels = sharedSource.image.levels;
        }
        // A zero maximum LOD forces MAG even under minification. Keep a positive
        // sub-mip interval for one-level GL_NEAREST/GL_LINEAR sources (Vulkan mapping).
        LongBuffer out = s.mallocLong(1);
        check(
            vkCreateSampler(
                device,
                VkSamplerCreateInfo.calloc(s)
                    .sType$Default()
                    .magFilter(filter)
                    .minFilter(minLinear ? VK_FILTER_LINEAR : VK_FILTER_NEAREST)
                    .mipmapMode(
                        levels > 1 && mipLinear
                            ? VK_SAMPLER_MIPMAP_MODE_LINEAR
                            : VK_SAMPLER_MIPMAP_MODE_NEAREST)
                    .addressModeU(wrap)
                    .addressModeV(wrap)
                    .addressModeW(wrap)
                    .minLod(0)
                    .maxLod(levels == 1 ? .25f : levels - 1),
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
                .imageView(externalView != 0 ? externalView : image.view)
                .imageLayout(
                    externalView != 0 ? externalLayout : VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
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

  ByteBuffer depthPixels() {
    cachePixels();
    for (int p = 0; p < w * h; p++)
      floatDepth.putFloat(p * 4, (cachedReadback.getShort(w * h * 4 + p * 2) & 65535) / 65535f);
    return floatDepth;
  }

  void releaseTargets() {
    retainedTarget = false;
    sampledTarget = false;
    d24FloatTarget = false;
    shared = null;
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
    for (long p : pipelines.values()) vkDestroyPipeline(device, p, null);
    pipelines.clear();
    if (colorTarget != null) {
      colorTarget.close();
      colorTarget = null;
    }
    if (readback != null) {
      readback.close();
      readback = null;
    }
    if (renderPass != 0 && !externalTarget) vkDestroyRenderPass(device, renderPass, null);
    renderPass = 0;
    externalTarget = false;
    externalFrame = null;
    externalCommand = 0;
    externalNextDraw = 0;
  }

  public void close() {
    for (var b : instanceBuffers) if (b != null) b.close();
    instanceBuffers = new Buffer[0];
    if (instancePool != 0) {
      vkDestroyDescriptorPool(device, instancePool, null);
      instancePool = 0;
    }
    if (instanceLayout != 0) {
      vkDestroyDescriptorSetLayout(device, instanceLayout, null);
      instanceLayout = 0;
    }
    for (var modules : nativeModules.values())
      for (long module : modules) vkDestroyShaderModule(device, module, null);
    nativeModules.clear();
    for (var modules : floatNativeModules.values())
      for (long module : modules) vkDestroyShaderModule(device, module, null);
    floatNativeModules.clear();
    if (nativePool != 0) {
      vkDestroyDescriptorPool(device, nativePool, null);
      nativePool = 0;
    }
    if (nativeLayout != 0) {
      vkDestroyDescriptorSetLayout(device, nativeLayout, null);
      nativeLayout = 0;
    }
    if (uniforms != null) {
      uniforms.close();
      uniforms = null;
    }
    if (materialPool != 0) {
      vkDestroyDescriptorPool(device, materialPool, null);
      materialPool = 0;
    }
    if (materialLayout != 0) {
      vkDestroyDescriptorSetLayout(device, materialLayout, null);
      materialLayout = 0;
    }
    releaseTargets();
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
