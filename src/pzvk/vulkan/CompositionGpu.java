// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * GPU-only source texture -> installed screen equations -> color output. No framebuffer round trip.
 */
final class CompositionGpu implements AutoCloseable {
  final ModelInterop context = ModelInterop.acquireShared();
  CompositionRaster raster;
  Fsr fsr;
  int rw, rh;
  long layout, pipelineLayout, pool;
  Slot[] slots = new Slot[0];
  int next, w, h, tw, th;
  long frames, busy;
  private final java.util.Map<CompositionProgram, Long> pipelines =
      new java.util.IdentityHashMap<>();

  CompositionGpu() {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var out = s.mallocLong(1);
      var bindings = VkDescriptorSetLayoutBinding.calloc(3, s);
      for (int i = 0; i < 3; i++)
        bindings
            .get(i)
            .binding(i)
            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
            .descriptorCount(1)
            .stageFlags(VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT);
      bindings.get(0).descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER);
      check(
          vkCreateDescriptorSetLayout(
              context.device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings),
              null,
              out),
          "composition descriptors");
      layout = out.get(0);
      check(
          vkCreatePipelineLayout(
              context.device,
              VkPipelineLayoutCreateInfo.calloc(s).sType$Default().pSetLayouts(s.longs(layout)),
              null,
              out),
          "composition layout");
      pipelineLayout = out.get(0);
      var sizes = VkDescriptorPoolSize.calloc(2, s);
      sizes.get(0).type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER).descriptorCount(4);
      sizes.get(1).type(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER).descriptorCount(2);
      check(
          vkCreateDescriptorPool(
              context.device,
              VkDescriptorPoolCreateInfo.calloc(s)
                  .sType$Default()
                  .flags(VK_DESCRIPTOR_POOL_CREATE_FREE_DESCRIPTOR_SET_BIT)
                  .maxSets(2)
                  .pPoolSizes(sizes),
              null,
              out),
          "composition pool");
      pool = out.get(0);
      raster = new CompositionRaster(context);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  boolean draw(
      CompositionProgram program,
      ByteBuffer values,
      int texture,
      int target,
      int x,
      int y,
      int width,
      int height,
      int sourceW,
      int sourceH) {
    return draw(
        program, values, texture, target, x, y, width, height, sourceW, sourceH, width, height, 1,
        1, 0);
  }

  boolean prepareFsr() {
    if (fsr == null) fsr = new Fsr(context);
    return true;
  }

  boolean draw(
      CompositionProgram program,
      ByteBuffer values,
      int texture,
      int target,
      int x,
      int y,
      int width,
      int height,
      int sourceW,
      int sourceH,
      int renderW,
      int renderH,
      float scaleX,
      float scaleY,
      float sharpness) {
    if (renderW < 1 || renderH < 1 || renderW > width || renderH > height)
      throw new IllegalArgumentException("FSR render dimensions");
    boolean upscale = renderW != width || renderH != height;
    if (upscale) prepareFsr();
    values
        .putFloat(1072, renderW)
        .putFloat(1076, renderH)
        .putFloat(1080, scaleX)
        .putFloat(1084, scaleY);
    if (width < 1
        || height < 1
        || width > 4096
        || height > 4096
        || (long) width * height > 4096L * 2160
        || sourceW < 1
        || sourceH < 1
        || sourceW > 8192
        || sourceH > 8192
        || (long) sourceW * sourceH > 16_777_216)
      throw new UnsupportedOperationException("composition size budget");
    // Exact sizes: glGetTexImage packs the source texture tightly; oversized Vulkan images would
    // mis-upload.
    if (w != width
        || h != height
        || tw != sourceW
        || th != sourceH
        || rw != renderW
        || rh != renderH) {
      idle();
      for (var slot : slots) slot.close();
      slots = new Slot[0];
      w = width;
      h = height;
      tw = sourceW;
      th = sourceH;
      rw = renderW;
      rh = renderH;
      java.util.List<Slot> made = new java.util.ArrayList<>();
      try {
        for (int i = 0; i < 2; i++) made.add(new Slot());
        slots = made.toArray(Slot[]::new);
      } catch (Throwable e) {
        for (var slot : made) slot.close();
        w = h = tw = th = 0;
        throw e;
      }
    }
    long pipeline = pipelines.computeIfAbsent(program, this::pipeline);
    for (int i = 0; i < slots.length; i++) {
      var slot = slots[Math.floorMod(next++, slots.length)];
      int status = vkGetFenceStatus(context.device, slot.fence);
      if (status == VK_NOT_READY) continue;
      check(status, "composition fence");
      slot.draw(pipeline, values, texture, target, x, y, width, height, sharpness);
      frames++;
      return true;
    }
    busy++;
    return false;
  }

  long pipeline(CompositionProgram program) {
    return raster.pipeline(program, pipelineLayout);
  }

  final class Slot implements AutoCloseable {
    Fsr.Target upscale;
    CompositionSource sampled;
    CompositionRaster.Target attachment;
    SharedEffectBuffer[] buffers = new SharedEffectBuffer[2];
    HostBuffer valuesBuffer;
    long set, fence, toVk, toGl, handleVk, handleGl;
    int glVk, glGl, texture, fbo, captureFbo;
    VkCommandBuffer cmd;

    Slot() {
      int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
          draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),
          tex = glGetInteger(GL_TEXTURE_BINDING_2D),
          unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
      try (MemoryStack s = MemoryStack.stackPush()) {
        boolean reduced = rw != w || rh != h;
        int inputW = reduced ? rw : tw, inputH = reduced ? rh : th;
        buffers[0] = new SharedEffectBuffer(context, (long) inputW * inputH * 4);
        buffers[1] = new SharedEffectBuffer(context, (long) w * h * 4);
        valuesBuffer = new HostBuffer(context, 1216);
        attachment = raster.new Target(rw, rh);
        if (reduced) {
          upscale = fsr.new Target(w, h, attachment.view, buffers[1].buffer, buffers[1].size);
          captureFbo = glGenFramebuffers();
        }
        sampled = new CompositionSource(context, inputW, inputH);
        texture = glGenTextures();
        glBindTexture(GL_TEXTURE_2D, texture);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        fbo = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
          throw new IllegalStateException("composition FBO");
        var out = s.mallocLong(1);
        check(
            vkAllocateDescriptorSets(
                context.device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(pool)
                    .pSetLayouts(s.longs(layout)),
                out),
            "composition set");
        set = out.get(0);
        var writes = VkWriteDescriptorSet.calloc(2, s);
        for (int i = 1; i < 3; i++)
          writes
              .get(i - 1)
              .sType$Default()
              .dstSet(set)
              .dstBinding(i)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .pBufferInfo(
                  VkDescriptorBufferInfo.calloc(1, s)
                      .buffer(i < 2 ? buffers[i].buffer : valuesBuffer.buffer)
                      .offset(0)
                      .range(i < 2 ? buffers[i].size : valuesBuffer.size));
        vkUpdateDescriptorSets(context.device, writes, null);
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
            "composition commands");
        cmd = new VkCommandBuffer(ptr.get(0), context.device);
        check(
            vkCreateFence(
                context.device,
                VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
                null,
                out),
            "composition fence");
        fence = out.get(0);
        toVk = context.semaphore();
        toGl = context.semaphore();
        glVk = context.importSemaphore(toVk);
        handleVk = context.exportedHandles.remove(context.exportedHandles.size() - 1);
        glGl = context.importSemaphore(toGl);
        handleGl = context.exportedHandles.remove(context.exportedHandles.size() - 1);
        check(
            vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
            "composition init");
        barrier(true, false);
        check(vkEndCommandBuffer(cmd), "composition init end");
        check(vkResetFences(context.device, fence), "composition init reset");
        check(
            vkQueueSubmit(
                context.queue,
                VkSubmitInfo.calloc(s)
                    .sType$Default()
                    .pCommandBuffers(s.pointers(cmd.address()))
                    .pSignalSemaphores(s.longs(toGl)),
                fence),
            "composition init submit");
        check(
            vkWaitForFences(context.device, fence, true, 2_000_000_000L), "composition init wait");
        waitGl();
      } catch (Throwable e) {
        close();
        throw e;
      } finally {
        glBindTexture(GL_TEXTURE_2D, tex);
        glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
      }
    }

    void barrier(boolean init, boolean acquire) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        var barriers = VkBufferMemoryBarrier.calloc(2, s);
        for (int i = 0; i < 2; i++)
          barriers
              .get(i)
              .sType$Default()
              .buffer(buffers[i].buffer)
              .offset(0)
              .size(VK_WHOLE_SIZE)
              .srcQueueFamilyIndex(acquire ? VK_QUEUE_FAMILY_EXTERNAL : context.family)
              .dstQueueFamilyIndex(acquire ? context.family : VK_QUEUE_FAMILY_EXTERNAL)
              .srcAccessMask(
                  init || acquire ? 0 : VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT)
              .dstAccessMask(acquire ? VK_ACCESS_MEMORY_READ_BIT | VK_ACCESS_MEMORY_WRITE_BIT : 0);
        vkCmdPipelineBarrier(
            cmd,
            init ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            0,
            null,
            barriers,
            null);
      }
    }

    void waitGl() {
      try (MemoryStack s = MemoryStack.stackPush()) {
        EXTSemaphore.glWaitSemaphoreEXT(
            glGl, s.ints(buffers[0].glBuffer, buffers[1].glBuffer), s.mallocInt(0), s.mallocInt(0));
      }
    }

    void draw(
        long pipeline,
        ByteBuffer values,
        int source,
        int target,
        int x,
        int y,
        int lw,
        int lh,
        float sharpness) {
      valuesBuffer.write(values);
      transfer(true, source, lw, lh);
      try (MemoryStack s = MemoryStack.stackPush()) {
        var imageInfo =
            VkDescriptorImageInfo.calloc(1, s)
                .sampler(sampled.sampler(values.getFloat(1064) != 0, (int) values.getFloat(1068)))
                .imageView(sampled.view)
                .imageLayout(VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL);
        vkUpdateDescriptorSets(
            context.device,
            VkWriteDescriptorSet.calloc(1, s)
                .sType$Default()
                .dstSet(set)
                .dstBinding(0)
                .descriptorType(VK_DESCRIPTOR_TYPE_COMBINED_IMAGE_SAMPLER)
                .descriptorCount(1)
                .pImageInfo(imageInfo),
            null);
        EXTSemaphore.glSignalSemaphoreEXT(
            glVk, s.ints(buffers[0].glBuffer, buffers[1].glBuffer), s.mallocInt(0), s.mallocInt(0));
        glFlush();
        check(vkResetCommandBuffer(cmd, 0), "composition reset");
        check(
            vkBeginCommandBuffer(
                cmd,
                VkCommandBufferBeginInfo.calloc(s)
                    .sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
            "composition begin");
        barrier(false, true);
        sampled.upload(cmd, buffers[0].buffer);
        attachment.draw(
            cmd, pipeline, pipelineLayout, set, upscale == null ? buffers[1].buffer : 0);
        if (upscale != null) upscale.dispatch(cmd, attachment.image, rw, rh, sharpness);
        barrier(false, false);
        check(vkEndCommandBuffer(cmd), "composition end");
        check(vkResetFences(context.device, fence), "composition reset fence");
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
            "composition submit");
        waitGl();
        transfer(false, texture, lw, lh);
        EffectGpu.blit(fbo, target, 0, 0, lw, lh, x, y, x + lw, y + lh);
        SharedModelTarget.checkGl("world composition");
      }
    }

    void transfer(boolean capture, int tex, int lw, int lh) {
      int binding = capture ? GL_PIXEL_PACK_BUFFER : GL_PIXEL_UNPACK_BUFFER;
      int
          oldBuffer =
              glGetInteger(capture ? GL_PIXEL_PACK_BUFFER_BINDING : GL_PIXEL_UNPACK_BUFFER_BINDING),
          oldTex = glGetInteger(GL_TEXTURE_BINDING_2D);
      glPushClientAttrib(GL_CLIENT_PIXEL_STORE_BIT);
      try {
        glPixelStorei(capture ? GL_PACK_ALIGNMENT : GL_UNPACK_ALIGNMENT, 4);
        glPixelStorei(capture ? GL_PACK_ROW_LENGTH : GL_UNPACK_ROW_LENGTH, 0);
        glPixelStorei(capture ? GL_PACK_SKIP_PIXELS : GL_UNPACK_SKIP_PIXELS, 0);
        glPixelStorei(capture ? GL_PACK_SKIP_ROWS : GL_UNPACK_SKIP_ROWS, 0);
        glPixelStorei(capture ? GL_PACK_SWAP_BYTES : GL_UNPACK_SWAP_BYTES, 0);
        glBindBuffer(binding, buffers[capture ? 0 : 1].glBuffer);
        glBindTexture(GL_TEXTURE_2D, tex);
        if (capture && captureFbo != 0) {
          // Copy only live reduced pixels, never the unused native/POT texture padding.
          int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
              readBuffer = glGetInteger(GL_READ_BUFFER);
          try {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, captureFbo);
            glFramebufferTexture2D(
                GL_READ_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, tex, 0);
            glReadBuffer(GL_COLOR_ATTACHMENT0);
            if (glCheckFramebufferStatus(GL_READ_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
              throw new UnsupportedOperationException("FSR source framebuffer");
            glReadPixels(0, 0, rw, rh, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
          } finally {
            glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
            glReadBuffer(readBuffer);
          }
        } else if (capture) glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
        else glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, lw, lh, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
      } finally {
        glBindTexture(GL_TEXTURE_2D, oldTex);
        glPopClientAttrib();
        glBindBuffer(binding, oldBuffer);
      }
    }

    public void close() {
      if (upscale != null) {
        upscale.close();
        upscale = null;
      }
      if (sampled != null) {
        sampled.close();
        sampled = null;
      }
      if (attachment != null) {
        attachment.close();
        attachment = null;
      }
      if (fbo != 0) glDeleteFramebuffers(fbo);
      if (captureFbo != 0) glDeleteFramebuffers(captureFbo);
      if (texture != 0) glDeleteTextures(texture);
      if (set != 0) vkFreeDescriptorSets(context.device, pool, set);
      for (var b : buffers) if (b != null) b.close();
      if (valuesBuffer != null) valuesBuffer.close();
      if (glVk != 0) EXTSemaphore.glDeleteSemaphoresEXT(glVk);
      if (glGl != 0) EXTSemaphore.glDeleteSemaphoresEXT(glGl);
      if (toVk != 0) vkDestroySemaphore(context.device, toVk, null);
      if (toGl != 0) vkDestroySemaphore(context.device, toGl, null);
      ModelInterop.closeHandle(handleVk);
      ModelInterop.closeHandle(handleGl);
      if (fence != 0) vkDestroyFence(context.device, fence, null);
      if (cmd != null) vkFreeCommandBuffers(context.device, context.pool, cmd);
    }
  }

  // Vulkan's fence does not prove GL finished its last unpack from the shared buffer.
  // Drain both owners only on allocation changes/teardown, never in the steady frame path.
  void idle() {
    glFinish();
    check(vkDeviceWaitIdle(context.device), "composition idle");
  }

  public void close() {
    if (context.device != null) {
      idle();
      for (var slot : slots) slot.close();
      slots = new Slot[0];
      if (fsr != null) {
        fsr.close();
        fsr = null;
      }
      for (long p : pipelines.values()) vkDestroyPipeline(context.device, p, null);
      pipelines.clear();
      if (raster != null) {
        raster.close();
        raster = null;
      }
      if (pool != 0) vkDestroyDescriptorPool(context.device, pool, null);
      if (pipelineLayout != 0) vkDestroyPipelineLayout(context.device, pipelineLayout, null);
      if (layout != 0) vkDestroyDescriptorSetLayout(context.device, layout, null);
    }
    context.close();
  }
}
