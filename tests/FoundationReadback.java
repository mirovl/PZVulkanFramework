// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.FoundationDevice.check;

import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/** Read packed color, depth and stencil after the render fence. */
final class FoundationReadback {
  static byte[] packed(FoundationDevice d, FoundationFrame.Ref ref) {
    FoundationGpuTest.requirePackedDepthStencil(d.raster.depthFormat);
    d.owner();
    var resource = d.resources.get(ref.key());
    if (!(resource instanceof FoundationResources.Target target)
        || !target.ref().equals(ref)
        || !target.ready) throw new IllegalArgumentException("Unreadable target " + ref);
    d.awaitIdle();
    int n = Math.multiplyExact(target.color.w, target.color.h), size = Math.multiplyExact(n, 9);
    var buffer = new FoundationResources.Buffer(d, size, VK_BUFFER_USAGE_TRANSFER_DST_BIT, true);
    VkCommandBuffer cmd = null;
    long fence = 0;
    var completion = new GpuCompletion();
    try (MemoryStack s = MemoryStack.stackPush()) {
      var p = s.mallocPointer(1);
      check(
          vkAllocateCommandBuffers(
              d.device,
              VkCommandBufferAllocateInfo.calloc(s)
                  .sType$Default()
                  .commandPool(d.pool)
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              p),
          "readback commands");
      cmd = new VkCommandBuffer(p.get(0), d.device);
      var out = s.mallocLong(1);
      check(
          vkCreateFence(d.device, VkFenceCreateInfo.calloc(s).sType$Default(), null, out),
          "readback fence");
      fence = out.get(0);
      check(
          vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
          "readback begin");
      FoundationResources.imageBarrier(
          cmd,
          s,
          target.color,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT,
          VK_ACCESS_TRANSFER_READ_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT);
      var c = VkBufferImageCopy.calloc(1, s);
      c.imageSubresource().aspectMask(VK_IMAGE_ASPECT_COLOR_BIT).layerCount(1);
      c.imageExtent().set(target.color.w, target.color.h, 1);
      vkCmdCopyImageToBuffer(
          cmd, target.color.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer.buffer, c);

      depthBarrier(cmd, s, target, true);
      c.bufferOffset(n * 4L);
      c.imageSubresource().aspectMask(VK_IMAGE_ASPECT_DEPTH_BIT);
      vkCmdCopyImageToBuffer(
          cmd, target.depth.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer.buffer, c);

      c.bufferOffset(n * 8L);
      c.imageSubresource().aspectMask(VK_IMAGE_ASPECT_STENCIL_BIT);
      vkCmdCopyImageToBuffer(
          cmd, target.depth.image, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, buffer.buffer, c);
      depthBarrier(cmd, s, target, false);
      FoundationResources.imageBarrier(
          cmd,
          s,
          target.color,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          VK_ACCESS_TRANSFER_READ_BIT,
          VK_ACCESS_SHADER_READ_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
      var host =
          VkBufferMemoryBarrier.calloc(1, s)
              .sType$Default()
              .buffer(buffer.buffer)
              .size(VK_WHOLE_SIZE)
              .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
              .dstAccessMask(VK_ACCESS_HOST_READ_BIT)
              .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
              .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
      vkCmdPipelineBarrier(
          cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_HOST_BIT, 0, null, host, null);
      check(vkEndCommandBuffer(cmd), "readback end");
      completion.submitted(); // On a submit error, retain until device-idle proves safety too.
      check(
          vkQueueSubmit(
              d.queue,
              VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(cmd.address())),
              fence),
          "readback submit");
      int result = vkWaitForFences(d.device, fence, true, 5_000_000_000L);
      completion.observed(result);
      check(result, "readback wait");
      byte[] bytes = new byte[size];
      buffer.mapped.get(0, bytes);
      return bytes;
    } finally {
      VkCommandBuffer ownedCommand = cmd;
      long ownedFence = fence;
      Runnable release =
          () -> {
            if (ownedCommand != null) vkFreeCommandBuffers(d.device, d.pool, ownedCommand);
            if (ownedFence != 0) vkDestroyFence(d.device, ownedFence, null);
            buffer.close();
          };
      if (completion.mayRelease()) release.run();
      else d.afterIdle(release);
    }
  }

  private static void depthBarrier(
      VkCommandBuffer cmd, MemoryStack s, FoundationResources.Target t, boolean toCopy) {
    int layout = VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
        transfer = VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL;
    var b =
        VkImageMemoryBarrier.calloc(1, s)
            .sType$Default()
            .image(t.depth.image)
            .oldLayout(toCopy ? layout : transfer)
            .newLayout(toCopy ? transfer : layout)
            .srcAccessMask(
                toCopy ? VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT : VK_ACCESS_TRANSFER_READ_BIT)
            .dstAccessMask(
                toCopy
                    ? VK_ACCESS_TRANSFER_READ_BIT
                    : VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
                        | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT)
            .srcQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_IGNORED);
    b.subresourceRange()
        .aspectMask(FoundationDepth.aspects(t.d.raster.depthFormat))
        .levelCount(1)
        .layerCount(1);
    int stages =
        VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
    vkCmdPipelineBarrier(
        cmd,
        toCopy ? stages : VK_PIPELINE_STAGE_TRANSFER_BIT,
        toCopy ? VK_PIPELINE_STAGE_TRANSFER_BIT : stages,
        0,
        null,
        null,
        b);
  }
}
