// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;

import java.nio.LongBuffer;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Explicit external dependencies include automatic attachment transitions and readback/pixel-style
 * copies.
 */
public final class RenderPassSync {
  public static int create(
      VkDevice device,
      VkRenderPassCreateInfo info,
      VkAllocationCallbacks allocator,
      LongBuffer result) {
    if (info.subpassCount() != 1)
      throw new IllegalArgumentException("Expected single legacy scene/tile subpass");
    try (var stack = MemoryStack.stackPush()) {
      int stages =
          VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT
              | VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT
              | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT;
      int access =
          VK_ACCESS_COLOR_ATTACHMENT_READ_BIT
              | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT
              | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT
              | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT;
      var deps = VkSubpassDependency.calloc(2, stack);
      deps.get(0)
          .srcSubpass(VK_SUBPASS_EXTERNAL)
          .dstSubpass(0)
          .srcStageMask(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT)
          .dstStageMask(stages)
          .srcAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
          .dstAccessMask(access);
      deps.get(1)
          .srcSubpass(0)
          .dstSubpass(VK_SUBPASS_EXTERNAL)
          .srcStageMask(stages)
          .dstStageMask(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT)
          .srcAccessMask(access)
          .dstAccessMask(VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT);
      return vkCreateRenderPass(device, info.pDependencies(deps), allocator, result);
    }
  }

  private RenderPassSync() {}
}
