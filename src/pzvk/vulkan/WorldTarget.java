// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Vulkan-allocated full-frame color/depth images imported into the render-thread GL context.
 *
 * <p>GL is a synchronized transitional producer for native-only world segments. Vulkan also owns
 * direct tiles/models/composition, the final HUD pass, and the image-to-swapchain blit. No
 * framebuffer readback or host-visible full-frame copy exists on the target path.
 */
final class WorldTarget implements AutoCloseable {
  private static long nextGeneration;
  final VulkanPresenter presenter;
  final Thread owner = Thread.currentThread();
  final long generation = ++nextGeneration;
  final int width, height, depthGlFormat, depthVkFormat, depthAspect;
  final Image color, depth;
  int fbo;
  long toVk, toGl, handleVk, handleGl, initFence;
  int glToVk, glToGl;
  int semaphoreHandleExports;
  VkCommandBuffer initCommand;
  boolean glOwnsColor = true, vulkanDepth, presentSubmitted, closed;
  int trackedFbo = -1, trackedColor = -1;
  long glImports, glExports, modelWrites, compositionWrites, tileWrites;

  WorldTarget(VulkanPresenter presenter, int width, int height, int depthGlFormat) {
    if (width < 1 || height < 1 || width > 8192 || height > 8192)
      throw new IllegalArgumentException("world target size " + width + "x" + height);
    if (!presenter.worldTargetCapable())
      throw new UnsupportedOperationException(
          "present device lacks Win32 external image/semaphore support");
    var caps = GL.getCapabilities();
    if (!caps.GL_EXT_memory_object_win32 || !caps.GL_EXT_semaphore_win32)
      throw new UnsupportedOperationException("GL external image/semaphore support unavailable");
    this.presenter = presenter;
    this.width = width;
    this.height = height;
    this.depthGlFormat = depthGlFormat;
    depthVkFormat =
        switch (depthGlFormat) {
          case GL_DEPTH_COMPONENT16 -> VK_FORMAT_D16_UNORM;
          case GL_DEPTH_COMPONENT24 -> VK_FORMAT_X8_D24_UNORM_PACK32;
          case GL_DEPTH_COMPONENT32F -> VK_FORMAT_D32_SFLOAT;
          case GL_DEPTH24_STENCIL8 -> VK_FORMAT_D24_UNORM_S8_UINT;
          case GL_DEPTH32F_STENCIL8 -> VK_FORMAT_D32_SFLOAT_S8_UINT;
          default ->
              throw new UnsupportedOperationException("world target depth format " + depthGlFormat);
        };
    depthAspect =
        VK_IMAGE_ASPECT_DEPTH_BIT | (hasStencil(depthGlFormat) ? VK_IMAGE_ASPECT_STENCIL_BIT : 0);
    Image madeColor = null, madeDepth = null;
    int oldDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),
        oldRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
    try {
      madeColor =
          new Image(width, height, VK_FORMAT_R8G8B8A8_UNORM, GL_RGBA8, VK_IMAGE_ASPECT_COLOR_BIT);
      madeDepth = new Image(width, height, depthVkFormat, depthGlFormat, depthAspect);
      color = madeColor;
      depth = madeDepth;
      fbo = glGenFramebuffers();
      glBindFramebuffer(GL_FRAMEBUFFER, fbo);
      glFramebufferTexture2D(
          GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color.glTexture, 0);
      glFramebufferTexture2D(
          GL_FRAMEBUFFER,
          hasStencil(depthGlFormat) ? GL_DEPTH_STENCIL_ATTACHMENT : GL_DEPTH_ATTACHMENT,
          GL_TEXTURE_2D,
          depth.glTexture,
          0);
      if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
        throw new UnsupportedOperationException("world target framebuffer incomplete");
      SharedModelTarget.checkGl("world target framebuffer");
      createSync();
      initialize();
    } catch (Throwable e) {
      if (madeColor == null || madeDepth == null) {
        if (madeDepth != null) madeDepth.close();
        if (madeColor != null) madeColor.close();
      } else close();
      throw e;
    } finally {
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, oldDraw);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, oldRead);
    }
  }

  boolean matches(int w, int h, int depthFormat) {
    return !closed && width == w && height == h && depthGlFormat == depthFormat;
  }

  int framebuffer() {
    owner();
    acquireGl();
    return fbo;
  }

  int colorTexture() {
    owner();
    acquireGl();
    return color.glTexture;
  }

  boolean tracksTexture(int texture, int w, int h) {
    return !closed && w == width && h == height && texture != 0 && texture == trackedColor;
  }

  void importFromGl(int source, int sourceDepthFormat) {
    importFromGl(source, sourceDepthFormat, true);
  }

  void importColorFromGl(int source) {
    importFromGl(source, -1, false);
  }

  private void importFromGl(int source, int sourceDepthFormat, boolean importDepth) {
    owner();
    acquireGl();
    int oldRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        oldDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    boolean scissor = glIsEnabled(GL_SCISSOR_TEST), srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
    boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
    int stencilMask = glGetInteger(GL_STENCIL_WRITEMASK);
    try {
      glDisable(GL_SCISSOR_TEST);
      glDisable(GL_FRAMEBUFFER_SRGB);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, source);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
      glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL_COLOR_BUFFER_BIT, GL_NEAREST);
      if (importDepth && sourceDepthFormat == depthGlFormat) {
        int mask = GL_DEPTH_BUFFER_BIT | (hasStencil(depthGlFormat) ? GL_STENCIL_BUFFER_BIT : 0);
        glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, mask, GL_NEAREST);
      } else if (importDepth) {
        glDepthMask(true);
        glStencilMask(~0);
        glClearDepth(1);
        glClearStencil(0);
        glClear(GL_DEPTH_BUFFER_BIT | (hasStencil(depthGlFormat) ? GL_STENCIL_BUFFER_BIT : 0));
      }
      trackedFbo = source;
      trackedColor = colorAttachment(source);
      glImports++;
      SharedModelTarget.checkGl("world target GL import");
    } finally {
      glDepthMask(depthMask);
      glStencilMask(stencilMask);
      if (scissor) glEnable(GL_SCISSOR_TEST);
      if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, oldRead);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, oldDraw);
    }
  }

  void clearDepth() {
    owner();
    acquireGl();
    int oldDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    boolean scissor = glIsEnabled(GL_SCISSOR_TEST), depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
    int stencilMask = glGetInteger(GL_STENCIL_WRITEMASK);
    try {
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
      glDisable(GL_SCISSOR_TEST);
      glDepthMask(true);
      glStencilMask(~0);
      glClearDepth(1);
      glClearStencil(0);
      glClear(GL_DEPTH_BUFFER_BIT | (hasStencil(depthGlFormat) ? GL_STENCIL_BUFFER_BIT : 0));
    } finally {
      glDepthMask(depthMask);
      glStencilMask(stencilMask);
      if (scissor) glEnable(GL_SCISSOR_TEST);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, oldDraw);
    }
  }

  void exportToGl(int destination, int destinationDepthFormat) {
    owner();
    acquireGl();
    int oldRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        oldDraw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    boolean scissor = glIsEnabled(GL_SCISSOR_TEST), srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
    try {
      glDisable(GL_SCISSOR_TEST);
      glDisable(GL_FRAMEBUFFER_SRGB);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, destination);
      int mask = GL_COLOR_BUFFER_BIT;
      if (destinationDepthFormat == depthGlFormat)
        mask |= GL_DEPTH_BUFFER_BIT | (hasStencil(depthGlFormat) ? GL_STENCIL_BUFFER_BIT : 0);
      glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, mask, GL_NEAREST);
      glExports++;
      SharedModelTarget.checkGl("world target GL export");
    } finally {
      if (scissor) glEnable(GL_SCISSOR_TEST);
      if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, oldRead);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, oldDraw);
    }
  }

  void modelWritten() {
    modelWrites++;
  }

  void compositionWritten() {
    compositionWrites++;
  }

  void tileWritten() {
    tileWrites++;
  }

  /** Release color ownership to the present queue. Called only after swapchain acquire succeeds. */
  void releaseToVulkan() {
    releaseToVulkan(false);
  }

  void releaseToVulkan(boolean includeDepth) {
    owner();
    if (!glOwnsColor) throw new IllegalStateException("world color already owned by Vulkan");
    try (MemoryStack s = MemoryStack.stackPush()) {
      EXTSemaphore.glSignalSemaphoreEXT(
          glToVk,
          s.mallocInt(0),
          includeDepth ? s.ints(color.glTexture, depth.glTexture) : s.ints(color.glTexture),
          includeDepth
              ? s.ints(EXTSemaphore.GL_LAYOUT_GENERAL_EXT, EXTSemaphore.GL_LAYOUT_GENERAL_EXT)
              : s.ints(EXTSemaphore.GL_LAYOUT_GENERAL_EXT));
      glFlush();
      glOwnsColor = false;
      vulkanDepth = includeDepth;
      presentSubmitted = false;
    }
  }

  void acquireForPresent(VkCommandBuffer cmd) {
    barrier(
        cmd,
        color.image,
        VK_IMAGE_ASPECT_COLOR_BIT,
        VK_IMAGE_LAYOUT_GENERAL,
        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        VK_QUEUE_FAMILY_EXTERNAL,
        presenter.family(),
        0,
        VK_ACCESS_TRANSFER_READ_BIT);
  }

  void acquireForUi(VkCommandBuffer cmd) {
    barrier(
        cmd,
        color.image,
        VK_IMAGE_ASPECT_COLOR_BIT,
        VK_IMAGE_LAYOUT_GENERAL,
        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        VK_QUEUE_FAMILY_EXTERNAL,
        presenter.family(),
        0,
        VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
  }

  void uiToPresent(VkCommandBuffer cmd) {
    barrier(
        cmd,
        color.image,
        VK_IMAGE_ASPECT_COLOR_BIT,
        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        VK_QUEUE_FAMILY_IGNORED,
        VK_QUEUE_FAMILY_IGNORED,
        VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
        VK_ACCESS_TRANSFER_READ_BIT);
  }

  void releaseAfterPresent(VkCommandBuffer cmd) {
    barrier(
        cmd,
        color.image,
        VK_IMAGE_ASPECT_COLOR_BIT,
        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        VK_IMAGE_LAYOUT_GENERAL,
        presenter.family(),
        VK_QUEUE_FAMILY_EXTERNAL,
        VK_ACCESS_TRANSFER_READ_BIT,
        0);
  }

  void acquireForTiles(VkCommandBuffer cmd) {
    barrier(
        cmd,
        color.image,
        VK_IMAGE_ASPECT_COLOR_BIT,
        VK_IMAGE_LAYOUT_GENERAL,
        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        VK_QUEUE_FAMILY_EXTERNAL,
        presenter.family(),
        0,
        VK_ACCESS_COLOR_ATTACHMENT_READ_BIT | VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT);
    barrier(
        cmd,
        depth.image,
        depthAspect,
        VK_IMAGE_LAYOUT_GENERAL,
        VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
        VK_QUEUE_FAMILY_EXTERNAL,
        presenter.family(),
        0,
        VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_READ_BIT | VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT);
  }

  void releaseAfterTiles(VkCommandBuffer cmd) {
    barrier(
        cmd,
        color.image,
        VK_IMAGE_ASPECT_COLOR_BIT,
        VK_IMAGE_LAYOUT_COLOR_ATTACHMENT_OPTIMAL,
        VK_IMAGE_LAYOUT_GENERAL,
        presenter.family(),
        VK_QUEUE_FAMILY_EXTERNAL,
        VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
        0);
    barrier(
        cmd,
        depth.image,
        depthAspect,
        VK_IMAGE_LAYOUT_DEPTH_STENCIL_ATTACHMENT_OPTIMAL,
        VK_IMAGE_LAYOUT_GENERAL,
        presenter.family(),
        VK_QUEUE_FAMILY_EXTERNAL,
        VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
        0);
  }

  long waitSemaphore() {
    return toVk;
  }

  long signalSemaphore() {
    return toGl;
  }

  void presentSubmitted() {
    presentSubmitted = true;
  }

  void acquireGl() {
    if (glOwnsColor) return;
    try (MemoryStack s = MemoryStack.stackPush()) {
      EXTSemaphore.glWaitSemaphoreEXT(
          glToGl,
          s.mallocInt(0),
          vulkanDepth ? s.ints(color.glTexture, depth.glTexture) : s.ints(color.glTexture),
          vulkanDepth
              ? s.ints(EXTSemaphore.GL_LAYOUT_GENERAL_EXT, EXTSemaphore.GL_LAYOUT_GENERAL_EXT)
              : s.ints(EXTSemaphore.GL_LAYOUT_GENERAL_EXT));
      glOwnsColor = true;
      vulkanDepth = false;
      presentSubmitted = false;
    }
  }

  private void recoverReleasedColor() {
    if (glOwnsColor || presentSubmitted) return;
    try (MemoryStack s = MemoryStack.stackPush()) {
      check(vkResetCommandBuffer(initCommand, 0), "world target recovery reset");
      check(
          vkBeginCommandBuffer(
              initCommand,
              VkCommandBufferBeginInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
          "world target recovery begin");
      if (vulkanDepth) {
        acquireForTiles(initCommand);
        releaseAfterTiles(initCommand);
      } else {
        acquireForPresent(initCommand);
        releaseAfterPresent(initCommand);
      }
      check(vkEndCommandBuffer(initCommand), "world target recovery end");
      check(vkResetFences(presenter.device(), initFence), "world target recovery fence");
      var submit =
          VkSubmitInfo.calloc(s)
              .sType$Default()
              .waitSemaphoreCount(1)
              .pWaitSemaphores(s.longs(toVk))
              .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_ALL_COMMANDS_BIT))
              .pCommandBuffers(s.pointers(initCommand.address()))
              .pSignalSemaphores(s.longs(toGl));
      check(vkQueueSubmit(presenter.queue(), submit, initFence), "world target recovery submit");
      check(
          vkWaitForFences(presenter.device(), initFence, true, 2_000_000_000L),
          "world target recovery wait");
      presentSubmitted = true;
    }
  }

  void recoverVulkanRelease() {
    owner();
    recoverReleasedColor();
    if (!glOwnsColor) acquireGl();
  }

  private void createSync() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var export =
          VkExportSemaphoreCreateInfo.calloc(s)
              .sType$Default()
              .handleTypes(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT);
      check(
          vkCreateSemaphore(
              presenter.device(),
              VkSemaphoreCreateInfo.calloc(s).sType$Default().pNext(export),
              null,
              out),
          "world target semaphore to Vulkan");
      toVk = out.get(0);
      check(
          vkCreateSemaphore(
              presenter.device(),
              VkSemaphoreCreateInfo.calloc(s).sType$Default().pNext(export),
              null,
              out),
          "world target semaphore to GL");
      toGl = out.get(0);
      glToVk = importSemaphore(toVk, true);
      glToGl = importSemaphore(toGl, false);
    }
  }

  private long exportHandle(long semaphore) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocPointer(1);
      check(
          KHRExternalSemaphoreWin32.vkGetSemaphoreWin32HandleKHR(
              presenter.device(),
              VkSemaphoreGetWin32HandleInfoKHR.calloc(s)
                  .sType$Default()
                  .semaphore(semaphore)
                  .handleType(VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_OPAQUE_WIN32_BIT),
              out),
          "world target semaphore handle");
      semaphoreHandleExports++;
      return out.get(0);
    }
  }

  private int importSemaphore(long semaphore, boolean toVulkan) {
    long handle = exportHandle(semaphore);
    int gl = EXTSemaphore.glGenSemaphoresEXT();
    try {
      EXTSemaphoreWin32.glImportSemaphoreWin32HandleEXT(
          gl, EXTSemaphoreWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);
      SharedModelTarget.checkGl("world target semaphore import");
      // EXT_semaphore_win32 does not transfer HANDLE ownership. Keep the exact
      // imported handle alive through the last GL semaphore use; exporting a
      // second duplicate does not preserve the driver-side reference on AMD.
      if (toVulkan) handleVk = handle;
      else handleGl = handle;
      return gl;
    } catch (Throwable e) {
      EXTSemaphore.glDeleteSemaphoresEXT(gl);
      ModelInterop.closeHandle(handle);
      throw e;
    }
  }

  private void initialize() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      if (toGl == 0 || glToGl == 0 || handleGl == 0)
        throw new IllegalStateException(
            "world target GL semaphore/handle missing before init wait");
      var ptr = s.mallocPointer(1);
      var out = s.mallocLong(1);
      check(
          vkAllocateCommandBuffers(
              presenter.device(),
              VkCommandBufferAllocateInfo.calloc(s)
                  .sType$Default()
                  .commandPool(presenter.pool())
                  .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                  .commandBufferCount(1),
              ptr),
          "world target init command");
      initCommand = new VkCommandBuffer(ptr.get(0), presenter.device());
      check(
          vkCreateFence(presenter.device(), VkFenceCreateInfo.calloc(s).sType$Default(), null, out),
          "world target init fence");
      initFence = out.get(0);
      check(
          vkBeginCommandBuffer(initCommand, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
          "world target init begin");
      initBarrier(initCommand, color);
      initBarrier(initCommand, depth);
      check(vkEndCommandBuffer(initCommand), "world target init end");
      check(
          vkQueueSubmit(
              presenter.queue(),
              VkSubmitInfo.calloc(s)
                  .sType$Default()
                  .pCommandBuffers(s.pointers(initCommand.address()))
                  .pSignalSemaphores(s.longs(toGl)),
              initFence),
          "world target init submit");
      check(
          vkWaitForFences(presenter.device(), initFence, true, 2_000_000_000L),
          "world target init wait");
      // Drain GL before the first external wait so AMD does not race an in-flight ModelInterop
      // copy.
      glFinish();
      EXTSemaphore.glWaitSemaphoreEXT(
          glToGl,
          s.mallocInt(0),
          s.ints(color.glTexture, depth.glTexture),
          s.ints(EXTSemaphore.GL_LAYOUT_GENERAL_EXT, EXTSemaphore.GL_LAYOUT_GENERAL_EXT));
      glOwnsColor = true;
    }
  }

  private void initBarrier(VkCommandBuffer cmd, Image image) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var b =
          VkImageMemoryBarrier.calloc(1, s)
              .sType$Default()
              .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
              .newLayout(VK_IMAGE_LAYOUT_GENERAL)
              .srcQueueFamilyIndex(presenter.family())
              .dstQueueFamilyIndex(VK_QUEUE_FAMILY_EXTERNAL)
              .srcAccessMask(0)
              .dstAccessMask(0)
              .image(image.image);
      b.subresourceRange().aspectMask(image.aspect).levelCount(1).layerCount(1);
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
          VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
          0,
          null,
          null,
          b);
    }
  }

  private static void barrier(
      VkCommandBuffer cmd,
      long image,
      int aspect,
      int oldLayout,
      int newLayout,
      int srcFamily,
      int dstFamily,
      int srcAccess,
      int dstAccess) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var b =
          VkImageMemoryBarrier.calloc(1, s)
              .sType$Default()
              .oldLayout(oldLayout)
              .newLayout(newLayout)
              .srcQueueFamilyIndex(srcFamily)
              .dstQueueFamilyIndex(dstFamily)
              .srcAccessMask(srcAccess)
              .dstAccessMask(dstAccess)
              .image(image);
      b.subresourceRange().aspectMask(aspect).levelCount(1).layerCount(1);
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          0,
          null,
          null,
          b);
    }
  }

  private int colorAttachment(int framebuffer) {
    if (framebuffer == 0) return 0;
    int type =
        glGetFramebufferAttachmentParameteri(
            GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
    return type == GL_TEXTURE
        ? glGetFramebufferAttachmentParameteri(
            GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME)
        : -1;
  }

  private static boolean hasStencil(int format) {
    return format == GL_DEPTH24_STENCIL8 || format == GL_DEPTH32F_STENCIL8;
  }

  private void owner() {
    if (Thread.currentThread() != owner)
      throw new IllegalStateException("world target used on a different thread");
  }

  final class Image implements AutoCloseable {
    final int width, height, format, aspect;
    long image, memory, view, handle;
    int glMemory, glTexture;

    Image(int width, int height, int format, int glFormat, int aspect) {
      this.width = width;
      this.height = height;
      this.format = format;
      this.aspect = aspect;
      try (MemoryStack s = MemoryStack.stackPush()) {
        int usage =
            VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                | VK_IMAGE_USAGE_TRANSFER_DST_BIT
                | VK_IMAGE_USAGE_SAMPLED_BIT
                | (aspect == VK_IMAGE_ASPECT_COLOR_BIT
                    ? VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT
                    : VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT);
        var external =
            VkPhysicalDeviceExternalImageFormatInfo.calloc(s)
                .sType$Default()
                .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        var externalProperties = VkExternalImageFormatProperties.calloc(s).sType$Default();
        var properties =
            VkImageFormatProperties2.calloc(s).sType$Default().pNext(externalProperties);
        int supported =
            vkGetPhysicalDeviceImageFormatProperties2(
                presenter.physical(),
                VkPhysicalDeviceImageFormatInfo2.calloc(s)
                    .sType$Default()
                    .format(format)
                    .type(VK_IMAGE_TYPE_2D)
                    .tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(usage)
                    .pNext(external),
                properties);
        if (supported != VK_SUCCESS
            || (externalProperties.externalMemoryProperties().externalMemoryFeatures()
                    & VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT)
                == 0)
          throw new UnsupportedOperationException("world target format not exportable " + format);
        var ext =
            VkExternalMemoryImageCreateInfo.calloc(s)
                .sType$Default()
                .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        var ci =
            VkImageCreateInfo.calloc(s)
                .sType$Default()
                .pNext(ext)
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
        var out = s.mallocLong(1);
        check(vkCreateImage(presenter.device(), ci, null, out), "world target image");
        image = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetImageMemoryRequirements(presenter.device(), image, req);
        var memoryProperties = VkPhysicalDeviceMemoryProperties.calloc(s);
        vkGetPhysicalDeviceMemoryProperties(presenter.physical(), memoryProperties);
        int type = -1;
        for (int i = 0; i < memoryProperties.memoryTypeCount(); i++)
          if ((req.memoryTypeBits() & (1 << i)) != 0
              && (memoryProperties.memoryTypes(i).propertyFlags()
                      & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
                  != 0) {
            type = i;
            break;
          }
        if (type < 0) throw new UnsupportedOperationException("world target device memory");
        var dedicated = VkMemoryDedicatedAllocateInfo.calloc(s).sType$Default().image(image);
        var export =
            VkExportMemoryAllocateInfo.calloc(s)
                .sType$Default()
                .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT)
                .pNext(dedicated.address());
        check(
            vkAllocateMemory(
                presenter.device(),
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .pNext(export)
                    .allocationSize(req.size())
                    .memoryTypeIndex(type),
                null,
                out),
            "world target memory");
        memory = out.get(0);
        check(vkBindImageMemory(presenter.device(), image, memory, 0), "world target bind");
        var vi =
            VkImageViewCreateInfo.calloc(s)
                .sType$Default()
                .image(image)
                .viewType(VK_IMAGE_VIEW_TYPE_2D)
                .format(format);
        vi.subresourceRange().aspectMask(aspect).levelCount(1).layerCount(1);
        check(vkCreateImageView(presenter.device(), vi, null, out), "world target view");
        view = out.get(0);
        var nativeHandle = s.mallocPointer(1);
        check(
            KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(
                presenter.device(),
                VkMemoryGetWin32HandleInfoKHR.calloc(s)
                    .sType$Default()
                    .memory(memory)
                    .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT),
                nativeHandle),
            "world target memory handle");
        handle = nativeHandle.get(0);
        glMemory = EXTMemoryObject.glCreateMemoryObjectsEXT();
        EXTMemoryObject.glMemoryObjectParameteriEXT(
            glMemory, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, 1);
        EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
            glMemory, req.size(), EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT, handle);
        int old = glGetInteger(GL_TEXTURE_BINDING_2D);
        try {
          glTexture = glGenTextures();
          glBindTexture(GL_TEXTURE_2D, glTexture);
          EXTMemoryObject.glTexStorageMem2DEXT(
              GL_TEXTURE_2D, 1, glFormat, width, height, glMemory, 0);
          glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
          glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        } finally {
          glBindTexture(GL_TEXTURE_2D, old);
        }
        SharedModelTarget.checkGl("world target image import");
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      if (glTexture != 0) {
        glDeleteTextures(glTexture);
        glTexture = 0;
      }
      if (glMemory != 0) {
        EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemory);
        glMemory = 0;
      }
      if (view != 0) {
        vkDestroyImageView(presenter.device(), view, null);
        view = 0;
      }
      if (image != 0) {
        vkDestroyImage(presenter.device(), image, null);
        image = 0;
      }
      if (memory != 0) {
        vkFreeMemory(presenter.device(), memory, null);
        memory = 0;
      }
      ModelInterop.closeHandle(handle);
      handle = 0;
    }
  }

  @Override
  public void close() {
    if (closed) return;
    owner();
    closed = true;
    boolean safe = true;
    try {
      recoverReleasedColor();
    } catch (Throwable ignored) {
      safe = false;
    }
    try {
      if (vkDeviceWaitIdle(presenter.device()) != VK_SUCCESS) safe = false;
    } catch (Throwable ignored) {
      safe = false;
    }
    if (!glOwnsColor)
      try {
        acquireGl();
      } catch (Throwable ignored) {
        safe = false;
      }
    // On a lost device/semaphore, leaking this abandoned target is safer than freeing memory still
    // imported by GL.
    if (!safe) return;
    if (fbo != 0) {
      glDeleteFramebuffers(fbo);
      fbo = 0;
    }
    depth.close();
    color.close();
    if (glToVk != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToVk);
    if (glToGl != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToGl);
    if (toVk != 0) vkDestroySemaphore(presenter.device(), toVk, null);
    if (toGl != 0) vkDestroySemaphore(presenter.device(), toGl, null);
    if (initFence != 0) vkDestroyFence(presenter.device(), initFence, null);
    if (initCommand != null)
      vkFreeCommandBuffers(presenter.device(), presenter.pool(), initCommand);
    ModelInterop.closeHandle(handleVk);
    ModelInterop.closeHandle(handleGl);
    glToVk = glToGl = 0;
    toVk = toGl = handleVk = handleGl = initFence = 0;
    initCommand = null;
  }
}
