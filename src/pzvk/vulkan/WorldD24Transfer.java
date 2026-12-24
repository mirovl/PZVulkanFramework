// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
import static org.lwjgl.vulkan.VK11.VK_FORMAT_FEATURE_TRANSFER_SRC_BIT;
import static pzvk.vulkan.VulkanPresenter.check;

import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/**
 * Integer-only GL packed D24S8 / Vulkan separate-aspect transport. The caller owns command
 * completion, external buffer ownership and lifetime. Color stays in the existing external buffer;
 * only depth/stencil use this SSBO.
 */
final class WorldD24Transfer implements AutoCloseable {
  static final long PAYLOAD_LIMIT = 64L * 1024 * 1024, ALLOCATION_LIMIT = 96L * 1024 * 1024;
  static final int MAX_PIXELS = 4194304;
  private static final String SOURCE =
      """
      #version 450
      layout(local_size_x=64) in;
      layout(set=0,binding=0,std430) buffer Payload { uint words[]; } data;
      layout(push_constant) uniform Params { uint pixels; uint pack; } params;
      void main() {
          uint first=gl_GlobalInvocationID.x*4u;
          if(first>=params.pixels)return;
          // All four source words are read before any write. Different
          // invocations own disjoint groups and one separate S8 word each.
          uint a=data.words[first];
          uint b=first+1u<params.pixels?data.words[first+1u]:0u;
          uint c=first+2u<params.pixels?data.words[first+2u]:0u;
          uint d=first+3u<params.pixels?data.words[first+3u]:0u;
          uint at=params.pixels+(first>>2u);
          if(params.pack==0u) {
              data.words[first]=a>>8u;
              if(first+1u<params.pixels)data.words[first+1u]=b>>8u;
              if(first+2u<params.pixels)data.words[first+2u]=c>>8u;
              if(first+3u<params.pixels)data.words[first+3u]=d>>8u;
              data.words[at]=(a&255u)|((b&255u)<<8u)|((c&255u)<<16u)|((d&255u)<<24u);
          } else {
              uint stencil=data.words[at];
              // Depth-aspect copies leave the unused high byte undefined.
              data.words[first]=((a&0xffffffu)<<8u)|(stencil&255u);
              if(first+1u<params.pixels)data.words[first+1u]=((b&0xffffffu)<<8u)|((stencil>>8u)&255u);
              if(first+2u<params.pixels)data.words[first+2u]=((c&0xffffffu)<<8u)|((stencil>>16u)&255u);
              if(first+3u<params.pixels)data.words[first+3u]=((d&0xffffffu)<<8u)|((stencil>>24u)&255u);
          }
      }
      """;

  final ModelInterop host;
  final int w, h, pixels, allocW, allocH;
  final long capacity, externalCapacity, externalAllocated;
  long buffer,
      memory,
      allocated,
      descriptorLayout,
      descriptorPool,
      descriptorSet,
      pipelineLayout,
      pipeline;
  private boolean closed;

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.retainD24Destination");
  }

  private static boolean bounds(int w, int h) {
    if (w < 1 || h < 1 || w > 8192 || h > 8192 || (long) w * h > MAX_PIXELS) return false;
    return (long) SharedModelTarget.allocationExtent(w) * SharedModelTarget.allocationExtent(h)
        <= MAX_PIXELS;
  }

  /** Hardware query only. No fallback depth format is substituted. */
  static boolean supported(ModelInterop host, int w, int h) {
    if (host == null
        || host.device == null
        || host.physical == null
        || host.queue == null
        || Thread.currentThread() != host.owner
        || !bounds(w, h)
        || host.family < 0) return false;
    try (var stack = MemoryStack.stackPush()) {
      var format = VkFormatProperties.calloc(stack);
      vkGetPhysicalDeviceFormatProperties(host.physical, VK_FORMAT_D24_UNORM_S8_UINT, format);
      int required =
          VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT
              | VK_FORMAT_FEATURE_TRANSFER_SRC_BIT
              | VK_FORMAT_FEATURE_TRANSFER_DST_BIT;
      if ((format.optimalTilingFeatures() & required) != required) return false;
      var image = VkImageFormatProperties.calloc(stack);
      int usage =
          VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
              | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
              | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
      if (vkGetPhysicalDeviceImageFormatProperties(
              host.physical,
              VK_FORMAT_D24_UNORM_S8_UINT,
              VK_IMAGE_TYPE_2D,
              VK_IMAGE_TILING_OPTIMAL,
              usage,
              0,
              image)
          != VK_SUCCESS) return false;
      if (image.maxExtent().width() < SharedModelTarget.allocationExtent(w)
          || image.maxExtent().height() < SharedModelTarget.allocationExtent(h)
          || image.maxExtent().depth() < 1
          || image.maxMipLevels() < 1
          || image.maxArrayLayers() < 1
          || (image.sampleCounts() & VK_SAMPLE_COUNT_1_BIT) == 0) return false;
      var count = stack.ints(0);
      vkGetPhysicalDeviceQueueFamilyProperties(host.physical, count, null);
      if (host.family >= count.get(0)) return false;
      var families = VkQueueFamilyProperties.calloc(count.get(0), stack);
      vkGetPhysicalDeviceQueueFamilyProperties(host.physical, count, families);
      if (families.get(host.family).queueCount() < 1
          || (families.get(host.family).queueFlags() & VK_QUEUE_COMPUTE_BIT) == 0) return false;
      var properties = VkPhysicalDeviceProperties.calloc(stack);
      vkGetPhysicalDeviceProperties(host.physical, properties);
      var limits = properties.limits();
      long bytes = ((long) w * h * 5 + 3) & ~3L;
      return Integer.toUnsignedLong(limits.maxStorageBufferRange()) >= bytes
          && limits.maxComputeWorkGroupInvocations() >= 64
          && limits.maxComputeWorkGroupSize(0) >= 64
          && limits.maxComputeWorkGroupCount(0) >= ((long) w * h + 255) / 256
          && limits.maxPushConstantsSize() >= 8;
    }
  }

  WorldD24Transfer(ModelInterop host, int w, int h, long externalCapacity, long externalAllocated) {
    this.host = host;
    this.w = w;
    this.h = h;
    if (host == null) throw new IllegalArgumentException("D24 transport owner missing");
    owner();
    if (!enabled() || !supported(host, w, h))
      throw new UnsupportedOperationException("Retained D24 transport disabled/unavailable");
    pixels = Math.multiplyExact(w, h);
    allocW = SharedModelTarget.allocationExtent(w);
    allocH = SharedModelTarget.allocationExtent(h);
    capacity = ((long) pixels * 5 + 3) & ~3L;
    this.externalCapacity = externalCapacity;
    this.externalAllocated = externalAllocated;
    if (externalCapacity < (long) pixels * 8
        || externalCapacity > PAYLOAD_LIMIT - capacity
        || externalAllocated < externalCapacity
        || externalAllocated > ALLOCATION_LIMIT)
      throw new UnsupportedOperationException("Combined D24 transport budget");
    long module = 0;
    ByteBuffer code = null;
    try (var stack = MemoryStack.stackPush()) {
      var out = stack.mallocLong(1);
      check(
          vkCreateBuffer(
              host.device,
              VkBufferCreateInfo.calloc(stack)
                  .sType$Default()
                  .size(capacity)
                  .usage(
                      VK_BUFFER_USAGE_STORAGE_BUFFER_BIT
                          | VK_BUFFER_USAGE_TRANSFER_SRC_BIT
                          | VK_BUFFER_USAGE_TRANSFER_DST_BIT)
                  .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
              null,
              out),
          "D24 private buffer");
      buffer = out.get(0);
      var requirements = VkMemoryRequirements.calloc(stack);
      vkGetBufferMemoryRequirements(host.device, buffer, requirements);
      allocated = requirements.size();
      if (allocated < capacity || allocated > ALLOCATION_LIMIT - externalAllocated)
        throw new UnsupportedOperationException("Combined D24 transport allocation budget");
      check(
          vkAllocateMemory(
              host.device,
              VkMemoryAllocateInfo.calloc(stack)
                  .sType$Default()
                  .allocationSize(allocated)
                  .memoryTypeIndex(
                      ChunkImages.memoryType(
                          host,
                          requirements.memoryTypeBits(),
                          VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
                          stack)),
              null,
              out),
          "D24 private memory");
      memory = out.get(0);
      check(vkBindBufferMemory(host.device, buffer, memory, 0), "D24 private bind");
      var binding =
          VkDescriptorSetLayoutBinding.calloc(1, stack)
              .binding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
      check(
          vkCreateDescriptorSetLayout(
              host.device,
              VkDescriptorSetLayoutCreateInfo.calloc(stack).sType$Default().pBindings(binding),
              null,
              out),
          "D24 descriptor layout");
      descriptorLayout = out.get(0);
      check(
          vkCreateDescriptorPool(
              host.device,
              VkDescriptorPoolCreateInfo.calloc(stack)
                  .sType$Default()
                  .maxSets(1)
                  .pPoolSizes(
                      VkDescriptorPoolSize.calloc(1, stack)
                          .type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                          .descriptorCount(1)),
              null,
              out),
          "D24 descriptor pool");
      descriptorPool = out.get(0);
      check(
          vkAllocateDescriptorSets(
              host.device,
              VkDescriptorSetAllocateInfo.calloc(stack)
                  .sType$Default()
                  .descriptorPool(descriptorPool)
                  .pSetLayouts(stack.longs(descriptorLayout)),
              out),
          "D24 descriptor");
      descriptorSet = out.get(0);
      vkUpdateDescriptorSets(
          host.device,
          VkWriteDescriptorSet.calloc(1, stack)
              .sType$Default()
              .dstSet(descriptorSet)
              .dstBinding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .pBufferInfo(
                  VkDescriptorBufferInfo.calloc(1, stack).buffer(buffer).offset(0).range(capacity)),
          null);
      check(
          vkCreatePipelineLayout(
              host.device,
              VkPipelineLayoutCreateInfo.calloc(stack)
                  .sType$Default()
                  .pSetLayouts(stack.longs(descriptorLayout))
                  .pPushConstantRanges(
                      VkPushConstantRange.calloc(1, stack)
                          .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
                          .offset(0)
                          .size(8)),
              null,
              out),
          "D24 pipeline layout");
      pipelineLayout = out.get(0);
      byte[] raw =
          NativeModelProgram.compileStage(
              SOURCE, org.lwjgl.util.shaderc.Shaderc.shaderc_compute_shader);
      code = MemoryUtil.memAlloc(raw.length);
      code.put(raw).flip();
      check(
          vkCreateShaderModule(
              host.device,
              VkShaderModuleCreateInfo.calloc(stack).sType$Default().pCode(code),
              null,
              out),
          "D24 shader module");
      module = out.get(0);
      var create =
          VkComputePipelineCreateInfo.calloc(1, stack).sType$Default().layout(pipelineLayout);
      create
          .stage()
          .sType$Default()
          .stage(VK_SHADER_STAGE_COMPUTE_BIT)
          .module(module)
          .pName(stack.UTF8("main"));
      check(
          vkCreateComputePipelines(host.device, host.pipelineCacheHandle(), create, null, out),
          "D24 compute pipeline");
      pipeline = out.get(0);
    } catch (Throwable error) {
      close();
      throw error;
    } finally {
      if (module != 0) vkDestroyShaderModule(host.device, module, null);
      if (code != null) MemoryUtil.memFree(code);
    }
  }

  private void owner() {
    if (Thread.currentThread() != host.owner)
      throw new IllegalStateException("D24 transport render owner changed");
  }

  private static final class RasterOwner {
    static final Field DEVICE = deviceField();

    private static Field deviceField() {
      try {
        var field = ActorSceneRaster.class.getDeclaredField("device");
        field.setAccessible(true);
        return field;
      } catch (ReflectiveOperationException error) {
        throw new IllegalStateException("D24 raster owner API changed", error);
      }
    }
  }

  private void valid(VkCommandBuffer command, ActorSceneRaster raster, long externalBuffer) {
    owner();
    if (closed
        || buffer == 0
        || pipeline == 0
        || command == null
        || command.getDevice().address() != host.device.address()
        || raster == null
        || raster.depthFormat() != VK_FORMAT_D24_UNORM_S8_UINT
        || raster.width() != allocW
        || raster.height() != allocH
        || externalBuffer == 0
        || externalBuffer == buffer)
      throw new IllegalArgumentException("D24 destination/command/buffer contract");
    try {
      if (((VkDevice) RasterOwner.DEVICE.get(raster)).address() != host.device.address()
          || raster.colorImage() == 0
          || raster.depthImage() == 0)
        throw new IllegalArgumentException("Foreign/retired D24 destination");
    } catch (IllegalAccessException error) {
      throw new IllegalStateException("D24 raster owner access", error);
    }
  }

  private static void memory(
      VkCommandBuffer command, MemoryStack stack, int src, int dst, int before, int after) {
    var memory =
        VkMemoryBarrier.calloc(1, stack).sType$Default().srcAccessMask(before).dstAccessMask(after);
    vkCmdPipelineBarrier(command, src, dst, 0, memory, null, null);
  }

  private void compute(VkCommandBuffer command, boolean pack, MemoryStack stack) {
    memory(
        command,
        stack,
        VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_ACCESS_TRANSFER_WRITE_BIT,
        VK_ACCESS_SHADER_READ_BIT | VK_ACCESS_SHADER_WRITE_BIT);
    vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_COMPUTE, pipeline);
    vkCmdBindDescriptorSets(
        command,
        VK_PIPELINE_BIND_POINT_COMPUTE,
        pipelineLayout,
        0,
        stack.longs(descriptorSet),
        null);
    vkCmdPushConstants(
        command, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, stack.ints(pixels, pack ? 1 : 0));
    vkCmdDispatch(command, (pixels + 255) / 256, 1, 1);
    memory(
        command,
        stack,
        VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
        VK_PIPELINE_STAGE_TRANSFER_BIT,
        VK_ACCESS_SHADER_WRITE_BIT,
        VK_ACCESS_TRANSFER_READ_BIT);
  }

  private void images(
      VkCommandBuffer command,
      ActorSceneRaster raster,
      MemoryStack stack,
      boolean input,
      boolean restore) {
    int transfer =
        input ? VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL : VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    int access = input ? VK_ACCESS_TRANSFER_WRITE_BIT : VK_ACCESS_TRANSFER_READ_BIT;
    var barriers = VkImageMemoryBarrier.calloc(2, stack);
    for (int i = 0; i < 2; i++) {
      var barrier =
          barriers
              .get(i)
              .sType$Default()
              .image(i == 0 ? raster.colorImage() : raster.depthImage())
              .oldLayout(
                  restore ? transfer : input ? VK_IMAGE_LAYOUT_UNDEFINED : VK_IMAGE_LAYOUT_GENERAL)
              .newLayout(restore ? VK_IMAGE_LAYOUT_GENERAL : transfer)
              .srcAccessMask(
                  restore
                      ? access
                      : input ? 0 : VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
              .dstAccessMask(
                  restore ? VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT : access)
              .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
      barrier
          .subresourceRange()
          .aspectMask(
              i == 0
                  ? VK_IMAGE_ASPECT_COLOR_BIT
                  : VK_IMAGE_ASPECT_DEPTH_BIT | VK_IMAGE_ASPECT_STENCIL_BIT)
          .baseMipLevel(0)
          .levelCount(1)
          .baseArrayLayer(0)
          .layerCount(1);
    }
    vkCmdPipelineBarrier(
        command,
        restore ? VK_PIPELINE_STAGE_TRANSFER_BIT : VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
        restore ? VK_PIPELINE_STAGE_ALL_COMMANDS_BIT : VK_PIPELINE_STAGE_TRANSFER_BIT,
        0,
        null,
        null,
        barriers);
  }

  private VkBufferImageCopy.Buffer region(MemoryStack stack, long offset, int aspect) {
    var copy = VkBufferImageCopy.calloc(1, stack).bufferOffset(offset);
    copy.imageSubresource().aspectMask(aspect).mipLevel(0).baseArrayLayer(0).layerCount(1);
    copy.imageOffset().set(0, 0, 0);
    copy.imageExtent().set(w, h, 1);
    return copy;
  }

  private VkBufferImageCopy.Buffer depthRegions(MemoryStack stack) {
    var copies = VkBufferImageCopy.calloc(2, stack);
    for (int i = 0; i < 2; i++) {
      var copy = copies.get(i).bufferOffset(i == 0 ? 0 : (long) pixels * 4);
      copy.imageSubresource()
          .aspectMask(i == 0 ? VK_IMAGE_ASPECT_DEPTH_BIT : VK_IMAGE_ASPECT_STENCIL_BIT)
          .mipLevel(0)
          .baseArrayLayer(0)
          .layerCount(1);
      copy.imageOffset().set(0, 0, 0);
      copy.imageExtent().set(w, h, 1);
    }
    return copies;
  }

  void importDestination(VkCommandBuffer command, ActorSceneRaster raster, long externalBuffer) {
    valid(command, raster, externalBuffer);
    try (var stack = MemoryStack.stackPush()) {
      memory(
          command,
          stack,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
          VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
      images(command, raster, stack, true, false);
      vkCmdCopyBufferToImage(
          command,
          externalBuffer,
          raster.colorImage(),
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          region(stack, 0, VK_IMAGE_ASPECT_COLOR_BIT));
      vkCmdCopyBuffer(
          command,
          externalBuffer,
          buffer,
          VkBufferCopy.calloc(1, stack)
              .srcOffset((long) pixels * 4)
              .dstOffset(0)
              .size((long) pixels * 4));
      compute(command, false, stack);
      vkCmdCopyBufferToImage(
          command,
          buffer,
          raster.depthImage(),
          VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
          depthRegions(stack));
      images(command, raster, stack, true, true);
    }
  }

  void exportDestination(VkCommandBuffer command, ActorSceneRaster raster, long externalBuffer) {
    valid(command, raster, externalBuffer);
    try (var stack = MemoryStack.stackPush()) {
      memory(
          command,
          stack,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
          VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
      images(command, raster, stack, false, false);
      vkCmdCopyImageToBuffer(
          command,
          raster.colorImage(),
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          externalBuffer,
          region(stack, 0, VK_IMAGE_ASPECT_COLOR_BIT));
      vkCmdCopyImageToBuffer(
          command,
          raster.depthImage(),
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          buffer,
          depthRegions(stack));
      compute(command, true, stack);
      vkCmdCopyBuffer(
          command,
          buffer,
          externalBuffer,
          VkBufferCopy.calloc(1, stack)
              .srcOffset(0)
              .dstOffset((long) pixels * 4)
              .size((long) pixels * 4));
      images(command, raster, stack, false, true);
    }
  }

  /** Caller has already proven that every command using this helper completed. */
  public void close() {
    owner();
    if (closed) return;
    if (pipeline != 0) vkDestroyPipeline(host.device, pipeline, null);
    if (pipelineLayout != 0) vkDestroyPipelineLayout(host.device, pipelineLayout, null);
    if (descriptorPool != 0) vkDestroyDescriptorPool(host.device, descriptorPool, null);
    if (descriptorLayout != 0) vkDestroyDescriptorSetLayout(host.device, descriptorLayout, null);
    if (buffer != 0) vkDestroyBuffer(host.device, buffer, null);
    if (memory != 0) vkFreeMemory(host.device, memory, null);
    pipeline =
        pipelineLayout = descriptorPool = descriptorLayout = descriptorSet = buffer = memory = 0;
    allocated = 0;
    closed = true;
  }
}
