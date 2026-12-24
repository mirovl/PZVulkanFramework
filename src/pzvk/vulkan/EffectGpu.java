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
import java.util.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/**
 * Color+depth GPU ping-pong chain with world attachments and one-frame history. Render thread owns
 * every Vulkan/GL resource.
 */
public final class EffectGpu implements AutoCloseable {
  private final ModelInterop context;
  private final ResourceRegistry resources;
  private long descriptorLayout, pipelineLayout;

  private record Pipeline(List<byte[]> code, List<Long> handles) {}

  private final Map<String, Pipeline> pipelines = new HashMap<>();
  private Slot[] slots = new Slot[0];
  private int width, height, next;
  public long frames, busy;
  private volatile boolean historyReady;
  private boolean historySeeded;
  private SharedEffectBuffer history;

  public EffectGpu() {
    this(new ResourceRegistry());
  }

  public EffectGpu(ResourceRegistry resources) {
    this.resources = resources;
    context = ModelInterop.acquireShared();
    try (MemoryStack s = MemoryStack.stackPush()) {
      var count = s.ints(0);
      vkGetPhysicalDeviceQueueFamilyProperties(context.physical, count, null);
      var families = VkQueueFamilyProperties.calloc(count.get(0), s);
      vkGetPhysicalDeviceQueueFamilyProperties(context.physical, count, families);
      if ((families.get(context.family).queueFlags() & VK_QUEUE_COMPUTE_BIT) == 0)
        throw new UnsupportedOperationException("Selected queue cannot run effects");
      var props = VkPhysicalDeviceProperties.calloc(s);
      vkGetPhysicalDeviceProperties(context.physical, props);
      if (Integer.toUnsignedLong(props.limits().maxPerStageDescriptorStorageBuffers()) < 6
          || Integer.toUnsignedLong(props.limits().maxDescriptorSetStorageBuffers()) < 6
          || Integer.toUnsignedLong(props.limits().maxStorageBufferRange())
              < ResourceRegistry.DATA_BUDGET + 2048
          || Integer.toUnsignedLong(props.limits().maxPushConstantsSize()) < 96)
        throw new UnsupportedOperationException("Managed resource limits unsupported");
      var out = s.mallocLong(1);
      var bindings = VkDescriptorSetLayoutBinding.calloc(6, s);
      for (int i = 0; i < 6; i++)
        bindings
            .get(i)
            .binding(i)
            .descriptorCount(1)
            .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
            .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT);
      check(
          vkCreateDescriptorSetLayout(
              context.device,
              VkDescriptorSetLayoutCreateInfo.calloc(s).sType$Default().pBindings(bindings),
              null,
              out),
          "effect descriptor layout");
      descriptorLayout = out.get(0);
      var push =
          VkPushConstantRange.calloc(1, s)
              .stageFlags(VK_SHADER_STAGE_COMPUTE_BIT)
              .offset(0)
              .size(96);
      check(
          vkCreatePipelineLayout(
              context.device,
              VkPipelineLayoutCreateInfo.calloc(s)
                  .sType$Default()
                  .pSetLayouts(s.longs(descriptorLayout))
                  .pPushConstantRanges(push),
              null,
              out),
          "effect pipeline layout");
      pipelineLayout = out.get(0);
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  public boolean historyReady() {
    return historyReady;
  }

  public boolean draw(
      List<EffectRegistry.Pass> requested,
      int destination,
      int x,
      int y,
      int w,
      int h,
      float time,
      EffectRegistry registry) {
    if (requested.isEmpty()) return false;
    if (w < 1 || h < 1 || w > 4096 || h > 4096 || (long) w * h > 4096L * 2160)
      throw new UnsupportedOperationException("Effects support up to 4096 x 2160 pixels");
    int bw = sizeBucket(w), bh = sizeBucket(h);
    if (slots.length == 0 || bw > width || bh > height) {
      idle();
      for (var slot : slots) slot.close();
      slots = new Slot[0];
      if (history != null) {
        history.close();
        history = null;
      }
      width = bw;
      height = bh;
      historyReady = false;
      historySeeded = false;
      List<Slot> made = new ArrayList<>();
      try {
        history = new SharedEffectBuffer(context, (long) bw * bh * 4);
        releaseHistoryToExternal();
        for (int i = 0; i < 2; i++) made.add(new Slot(bw, bh));
        slots = made.toArray(Slot[]::new);
      } catch (Throwable e) {
        for (var slot : made) slot.close();
        if (history != null) {
          history.close();
          history = null;
        }
        width = height = 0;
        throw e;
      }
    }
    Set<String> keys = new HashSet<>();
    for (var p : requested) keys.add(p.key());
    boolean stale =
        pipelines.entrySet().stream()
            .anyMatch(
                e ->
                    !keys.contains(e.getKey())
                        || requested.stream()
                            .anyMatch(
                                p ->
                                    p.key().equals(e.getKey())
                                        && !sameCode(p.spirv(), e.getValue().code)));
    if (stale) {
      idle();
      pipelines
          .entrySet()
          .removeIf(
              e -> {
                boolean remove =
                    !keys.contains(e.getKey())
                        || requested.stream()
                            .anyMatch(
                                p ->
                                    p.key().equals(e.getKey())
                                        && !sameCode(p.spirv(), e.getValue().code));
                if (remove) {
                  for (long handle : e.getValue().handles)
                    vkDestroyPipeline(context.device, handle, null);
                }
                return remove;
              });
    }
    List<EffectRegistry.Pass> active = new ArrayList<>();
    for (var p : requested)
      try {
        if (!pipelines.containsKey(p.key())) pipelines.put(p.key(), pipeline(p.spirv()));
        active.add(p);
      } catch (RuntimeException e) {
        registry.fail(p.key(), "Vulkan pipeline: " + e.getMessage());
      }
    if (active.isEmpty()) return false;
    Slot slot = null;
    for (int i = 0; i < slots.length; i++) {
      var s = slots[Math.floorMod(next++, slots.length)];
      int ready = vkGetFenceStatus(context.device, s.fence);
      if (ready == VK_SUCCESS) {
        slot = s;
        break;
      }
      if (ready != VK_NOT_READY) check(ready, "effect slot poll");
    }
    if (slot == null) {
      busy++;
      return false;
    }
    slot.draw(active, destination, x, y, time, w, h);
    frames++;
    historyReady = true;
    return true;
  }

  /** Round up so small size jitter does not rebuild shared effect slots every frame. */
  static int sizeBucket(int v) {
    v = Math.max(1, v);
    int step = v <= 256 ? 64 : v <= 512 ? 128 : v <= 1024 ? 256 : 512;
    return ((v + step - 1) / step) * step;
  }

  private void releaseHistoryToExternal() {
    try (MemoryStack s = MemoryStack.stackPush()) {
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
          "history release commands");
      var cmd = new VkCommandBuffer(ptr.get(0), context.device);
      var out = s.mallocLong(1);
      check(
          vkCreateFence(context.device, VkFenceCreateInfo.calloc(s).sType$Default(), null, out),
          "history release fence");
      long fence = out.get(0);
      try {
        check(
            vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
            "history release begin");
        var b =
            VkBufferMemoryBarrier.calloc(1, s)
                .sType$Default()
                .buffer(history.buffer)
                .offset(0)
                .size(VK_WHOLE_SIZE)
                .srcQueueFamilyIndex(context.family)
                .dstQueueFamilyIndex(VK_QUEUE_FAMILY_EXTERNAL)
                .srcAccessMask(0)
                .dstAccessMask(0);
        vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            0,
            null,
            b,
            null);
        check(vkEndCommandBuffer(cmd), "history release end");
        check(
            vkQueueSubmit(
                context.queue,
                VkSubmitInfo.calloc(s).sType$Default().pCommandBuffers(s.pointers(cmd.address())),
                fence),
            "history release submit");
        check(vkWaitForFences(context.device, fence, true, 2_000_000_000L), "history release wait");
      } finally {
        vkDestroyFence(context.device, fence, null);
        vkFreeCommandBuffers(context.device, context.pool, cmd);
      }
    }
  }

  private static boolean sameCode(List<byte[]> a, List<byte[]> b) {
    if (a.size() != b.size()) return false;
    for (int i = 0; i < a.size(); i++) if (!Arrays.equals(a.get(i), b.get(i))) return false;
    return true;
  }

  private Pipeline pipeline(List<byte[]> codes) {
    List<Long> handles = new ArrayList<>(codes.size());
    try {
      for (byte[] code : codes) handles.add(pipeline(code));
      return new Pipeline(List.copyOf(codes), List.copyOf(handles));
    } catch (RuntimeException e) {
      for (long handle : handles) vkDestroyPipeline(context.device, handle, null);
      throw e;
    }
  }

  private long pipeline(byte[] code) {
    ByteBuffer b = MemoryUtil.memAlloc(code.length);
    long module = 0;
    try (MemoryStack s = MemoryStack.stackPush()) {
      b.put(code).flip();
      var out = s.mallocLong(1);
      check(
          vkCreateShaderModule(
              context.device,
              VkShaderModuleCreateInfo.calloc(s).sType$Default().pCode(b),
              null,
              out),
          "effect shader module");
      module = out.get(0);
      var info = VkComputePipelineCreateInfo.calloc(1, s).sType$Default().layout(pipelineLayout);
      info.stage()
          .sType$Default()
          .stage(VK_SHADER_STAGE_COMPUTE_BIT)
          .module(module)
          .pName(s.UTF8("main"));
      check(
          vkCreateComputePipelines(context.device, context.pipelineCacheHandle(), info, null, out),
          "effect compute pipeline");
      return out.get(0);
    } finally {
      if (module != 0) vkDestroyShaderModule(context.device, module, null);
      MemoryUtil.memFree(b);
    }
  }

  private void idle() {
    check(vkDeviceWaitIdle(context.device), "effect idle");
  }

  private final class Slot implements AutoCloseable {
    final ResourceGpu resourceGpu = new ResourceGpu(context);
    final int w, h;
    SharedEffectBuffer[] buffers = new SharedEffectBuffer[2];
    SharedEffectBuffer worldColor, worldDepth;
    int fbo, texture;
    long[] sets = new long[2];
    VkCommandBuffer cmd;
    long fence, toVk, toGl, pool, handleToVk, handleToGl;
    int glToVk, glToGl;

    Slot(int w, int h) {
      this.w = w;
      this.h = h;
      int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
          draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
      try (MemoryStack s = MemoryStack.stackPush()) {
        for (int i = 0; i < 2; i++) buffers[i] = new SharedEffectBuffer(context, (long) w * h * 4);
        worldColor = new SharedEffectBuffer(context, (long) w * h * 4);
        worldDepth = new SharedEffectBuffer(context, (long) w * h * 4);
        int oldTexture = glGetInteger(GL_TEXTURE_BINDING_2D),
            oldUnpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
        try {
          texture = glGenTextures();
          glBindTexture(GL_TEXTURE_2D, texture);
          glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
          glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
          glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
          glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        } finally {
          glBindTexture(GL_TEXTURE_2D, oldTexture);
          glBindBuffer(GL_PIXEL_UNPACK_BUFFER, oldUnpack);
        }
        fbo = glGenFramebuffers();
        glBindFramebuffer(GL_FRAMEBUFFER, fbo);
        glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, texture, 0);
        if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
          throw new IllegalStateException("Effect framebuffer incomplete");
        var sizes =
            VkDescriptorPoolSize.calloc(1, s)
                .type(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
                .descriptorCount(12);
        var out = s.mallocLong(1);
        check(
            vkCreateDescriptorPool(
                context.device,
                VkDescriptorPoolCreateInfo.calloc(s).sType$Default().maxSets(2).pPoolSizes(sizes),
                null,
                out),
            "effect descriptor pool");
        pool = out.get(0);
        var handles = s.mallocLong(2);
        check(
            vkAllocateDescriptorSets(
                context.device,
                VkDescriptorSetAllocateInfo.calloc(s)
                    .sType$Default()
                    .descriptorPool(pool)
                    .pSetLayouts(s.longs(descriptorLayout, descriptorLayout)),
                handles),
            "effect descriptors");
        sets[0] = handles.get(0);
        sets[1] = handles.get(1);
        for (int i = 0; i < 2; i++) {
          var writes = VkWriteDescriptorSet.calloc(5, s);
          var input =
              VkDescriptorBufferInfo.calloc(1, s)
                  .buffer(buffers[i].buffer)
                  .offset(0)
                  .range(buffers[i].size);
          var output =
              VkDescriptorBufferInfo.calloc(1, s)
                  .buffer(buffers[1 - i].buffer)
                  .offset(0)
                  .range(buffers[1 - i].size);
          var world =
              VkDescriptorBufferInfo.calloc(1, s)
                  .buffer(worldColor.buffer)
                  .offset(0)
                  .range(worldColor.size);
          var depth =
              VkDescriptorBufferInfo.calloc(1, s)
                  .buffer(worldDepth.buffer)
                  .offset(0)
                  .range(worldDepth.size);
          var hist =
              VkDescriptorBufferInfo.calloc(1, s)
                  .buffer(history.buffer)
                  .offset(0)
                  .range(history.size);
          writes
              .get(0)
              .sType$Default()
              .dstSet(sets[i])
              .dstBinding(0)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .pBufferInfo(input);
          writes
              .get(1)
              .sType$Default()
              .dstSet(sets[i])
              .dstBinding(1)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .pBufferInfo(output);
          writes
              .get(2)
              .sType$Default()
              .dstSet(sets[i])
              .dstBinding(3)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .pBufferInfo(world);
          writes
              .get(3)
              .sType$Default()
              .dstSet(sets[i])
              .dstBinding(4)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .pBufferInfo(depth);
          writes
              .get(4)
              .sType$Default()
              .dstSet(sets[i])
              .dstBinding(5)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .pBufferInfo(hist);
          vkUpdateDescriptorSets(context.device, writes, null);
        }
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
            "effect commands");
        cmd = new VkCommandBuffer(ptr.get(0), context.device);
        check(
            vkCreateFence(
                context.device,
                VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
                null,
                out),
            "effect fence");
        fence = out.get(0);
        toVk = context.semaphore();
        toGl = context.semaphore();
        glToVk = context.importSemaphore(toVk);
        handleToVk = context.exportedHandles.remove(context.exportedHandles.size() - 1);
        glToGl = context.importSemaphore(toGl);
        handleToGl = context.exportedHandles.remove(context.exportedHandles.size() - 1);
        check(
            vkBeginCommandBuffer(cmd, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
            "effect initialize begin");
        barrier(true, false);
        check(vkEndCommandBuffer(cmd), "effect initialize end");
        check(vkResetFences(context.device, fence), "effect initialize reset");
        check(
            vkQueueSubmit(
                context.queue,
                VkSubmitInfo.calloc(s)
                    .sType$Default()
                    .pCommandBuffers(s.pointers(cmd.address()))
                    .pSignalSemaphores(s.longs(toGl)),
                fence),
            "effect initialize submit");
        check(
            vkWaitForFences(context.device, fence, true, 2_000_000_000L), "effect initialize wait");
        waitGl();
      } catch (Throwable e) {
        close();
        throw e;
      } finally {
        glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
        glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
      }
    }

    void barrier(boolean init, boolean acquire) {
      try (MemoryStack s = MemoryStack.stackPush()) {
        // Shared history is owned across slots; only transfer it during real draws, not slot init.
        SharedEffectBuffer[] all =
            init
                ? new SharedEffectBuffer[] {buffers[0], buffers[1], worldColor, worldDepth}
                : new SharedEffectBuffer[] {
                  buffers[0], buffers[1], worldColor, worldDepth, history
                };
        var b = VkBufferMemoryBarrier.calloc(all.length, s);
        for (int i = 0; i < all.length; i++) {
          b.get(i)
              .sType$Default()
              .buffer(all[i].buffer)
              .offset(0)
              .size(VK_WHOLE_SIZE)
              .srcQueueFamilyIndex(acquire ? VK_QUEUE_FAMILY_EXTERNAL : context.family)
              .dstQueueFamilyIndex(acquire ? context.family : VK_QUEUE_FAMILY_EXTERNAL)
              .srcAccessMask(
                  init || acquire
                      ? 0
                      : VK_ACCESS_SHADER_READ_BIT
                          | VK_ACCESS_SHADER_WRITE_BIT
                          | VK_ACCESS_TRANSFER_WRITE_BIT
                          | VK_ACCESS_TRANSFER_READ_BIT)
              .dstAccessMask(
                  acquire
                      ? VK_ACCESS_SHADER_READ_BIT
                          | VK_ACCESS_SHADER_WRITE_BIT
                          | VK_ACCESS_TRANSFER_WRITE_BIT
                          | VK_ACCESS_TRANSFER_READ_BIT
                      : 0);
        }
        vkCmdPipelineBarrier(
            cmd,
            init ? VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT : VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
            0,
            null,
            b,
            null);
      }
    }

    void waitGl() {
      try (MemoryStack s = MemoryStack.stackPush()) {
        EXTSemaphore.glWaitSemaphoreEXT(
            glToGl,
            s.ints(
                buffers[0].glBuffer,
                buffers[1].glBuffer,
                worldColor.glBuffer,
                worldDepth.glBuffer,
                history.glBuffer),
            s.mallocInt(0),
            s.mallocInt(0));
      }
    }

    void draw(
        List<EffectRegistry.Pass> passes, int target, int x, int y, float time, int lw, int lh) {
      resourceGpu.prepare(resources.snapshot(), passes);
      try (MemoryStack s = MemoryStack.stackPush()) {
        var info =
            VkDescriptorBufferInfo.calloc(1, s)
                .buffer(resourceGpu.buffer())
                .offset(0)
                .range(resourceGpu.size());
        var writes = VkWriteDescriptorSet.calloc(2, s);
        for (int i = 0; i < 2; i++)
          writes
              .get(i)
              .sType$Default()
              .dstSet(sets[i])
              .dstBinding(2)
              .descriptorType(VK_DESCRIPTOR_TYPE_STORAGE_BUFFER)
              .descriptorCount(1)
              .pBufferInfo(info);
        vkUpdateDescriptorSets(context.device, writes, null);
      }
      transferColor(true, target, 0, x, y, lw, lh);
      transferDepth(target, x, y, lw, lh);
      try (MemoryStack s = MemoryStack.stackPush()) {
        EXTSemaphore.glSignalSemaphoreEXT(
            glToVk,
            s.ints(
                buffers[0].glBuffer,
                buffers[1].glBuffer,
                worldColor.glBuffer,
                worldDepth.glBuffer,
                history.glBuffer),
            s.mallocInt(0),
            s.mallocInt(0));
        glFlush();
        check(vkResetCommandBuffer(cmd, 0), "effect reset");
        check(
            vkBeginCommandBuffer(
                cmd,
                VkCommandBufferBeginInfo.calloc(s)
                    .sType$Default()
                    .flags(VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT)),
            "effect begin");
        barrier(false, true);
        resourceGpu.record(cmd);
        vkCmdCopyBuffer(
            cmd,
            buffers[0].buffer,
            worldColor.buffer,
            VkBufferCopy.calloc(1, s).size(worldColor.size));
        var afterWorld =
            VkMemoryBarrier.calloc(1, s)
                .sType$Default()
                .srcAccessMask(VK_ACCESS_TRANSFER_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_SHADER_READ_BIT);
        vkCmdPipelineBarrier(
            cmd,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
            0,
            afterWorld,
            null,
            null);
        ByteBuffer push = s.calloc(96).order(ByteOrder.nativeOrder());
        push.putFloat(0, lw)
            .putFloat(4, lh)
            .putFloat(8, time)
            .putFloat(12, historySeeded ? 1f : 0f);
        int input = 0;
        for (var p : passes) {
          for (int stage = 0; stage < p.spirv().size(); stage++) {
            for (int j = 0; j < 4; j++) push.putInt(80 + j * 4, resourceGpu.index(p.bindings()[j]));
            for (int i = 0; i < 16; i++) push.putFloat(16 + i * 4, p.values()[i]);
            vkCmdBindPipeline(
                cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipelines.get(p.key()).handles.get(stage));
            vkCmdBindDescriptorSets(
                cmd, VK_PIPELINE_BIND_POINT_COMPUTE, pipelineLayout, 0, s.longs(sets[input]), null);
            vkCmdPushConstants(cmd, pipelineLayout, VK_SHADER_STAGE_COMPUTE_BIT, 0, push);
            vkCmdDispatch(cmd, (lw + 7) / 8, (lh + 7) / 8, 1);
            var memory =
                VkMemoryBarrier.calloc(1, s)
                    .sType$Default()
                    .srcAccessMask(VK_ACCESS_SHADER_WRITE_BIT | VK_ACCESS_SHADER_READ_BIT)
                    .dstAccessMask(
                        VK_ACCESS_SHADER_READ_BIT
                            | VK_ACCESS_SHADER_WRITE_BIT
                            | VK_ACCESS_TRANSFER_READ_BIT);
            vkCmdPipelineBarrier(
                cmd,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
                VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT | VK_PIPELINE_STAGE_TRANSFER_BIT,
                0,
                memory,
                null,
                null);
            input = 1 - input;
          }
        }
        vkCmdCopyBuffer(
            cmd,
            buffers[input].buffer,
            history.buffer,
            VkBufferCopy.calloc(1, s).size(history.size));
        barrier(false, false);
        check(vkEndCommandBuffer(cmd), "effect end");
        check(vkResetFences(context.device, fence), "effect reset fence");
        check(
            vkQueueSubmit(
                context.queue,
                VkSubmitInfo.calloc(s)
                    .sType$Default()
                    .waitSemaphoreCount(1)
                    .pWaitSemaphores(s.longs(toVk))
                    .pWaitDstStageMask(s.ints(VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT))
                    .pCommandBuffers(s.pointers(cmd.address()))
                    .pSignalSemaphores(s.longs(toGl)),
                fence),
            "effect submit");
        waitGl();
        transferColor(false, target, input, x, y, lw, lh);
        blit(fbo, target, 0, 0, lw, lh, x, y, x + lw, y + lh);
        SharedModelTarget.checkGl("effect composition");
        EffectGpu.this.historySeeded = true;
      }
    }

    void transferColor(boolean capture, int target, int index, int x, int y, int lw, int lh) {
      int binding = capture ? GL_PIXEL_PACK_BUFFER : GL_PIXEL_UNPACK_BUFFER;
      int
          oldBuffer =
              glGetInteger(capture ? GL_PIXEL_PACK_BUFFER_BINDING : GL_PIXEL_UNPACK_BUFFER_BINDING),
          oldRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
          oldTexture = glGetInteger(GL_TEXTURE_BINDING_2D);
      int[] names =
          capture
              ? new int[] {
                GL_PACK_ALIGNMENT,
                GL_PACK_ROW_LENGTH,
                GL_PACK_SKIP_PIXELS,
                GL_PACK_SKIP_ROWS,
                GL_PACK_SWAP_BYTES
              }
              : new int[] {
                GL_UNPACK_ALIGNMENT,
                GL_UNPACK_ROW_LENGTH,
                GL_UNPACK_SKIP_PIXELS,
                GL_UNPACK_SKIP_ROWS,
                GL_UNPACK_SWAP_BYTES
              };
      int[] values = new int[names.length];
      for (int i = 0; i < names.length; i++) values[i] = glGetInteger(names[i]);
      try {
        for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 4 : 0);
        glBindBuffer(binding, buffers[index].glBuffer);
        if (capture) {
          glBindFramebuffer(GL_READ_FRAMEBUFFER, target);
          glReadPixels(x, y, lw, lh, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
        } else {
          glBindTexture(GL_TEXTURE_2D, texture);
          glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, lw, lh, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
        }
      } finally {
        glBindBuffer(binding, oldBuffer);
        for (int i = 0; i < names.length; i++) glPixelStorei(names[i], values[i]);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, oldRead);
        glBindTexture(GL_TEXTURE_2D, oldTexture);
      }
    }

    void transferDepth(int target, int x, int y, int lw, int lh) {
      int oldBuffer = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING),
          oldRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
      int[] names =
          new int[] {
            GL_PACK_ALIGNMENT,
            GL_PACK_ROW_LENGTH,
            GL_PACK_SKIP_PIXELS,
            GL_PACK_SKIP_ROWS,
            GL_PACK_SWAP_BYTES
          };
      int[] values = new int[names.length];
      for (int i = 0; i < names.length; i++) values[i] = glGetInteger(names[i]);
      try {
        for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 4 : 0);
        glBindBuffer(GL_PIXEL_PACK_BUFFER, worldDepth.glBuffer);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, target);
        glReadPixels(x, y, lw, lh, GL_DEPTH_COMPONENT, GL_FLOAT, 0L);
      } finally {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, oldBuffer);
        for (int i = 0; i < names.length; i++) glPixelStorei(names[i], values[i]);
        glBindFramebuffer(GL_READ_FRAMEBUFFER, oldRead);
      }
    }

    public void close() {
      resourceGpu.close();
      if (fbo != 0) glDeleteFramebuffers(fbo);
      if (texture != 0) glDeleteTextures(texture);
      if (pool != 0) vkDestroyDescriptorPool(context.device, pool, null);
      for (var i : buffers) if (i != null) i.close();
      if (worldColor != null) worldColor.close();
      if (worldDepth != null) worldDepth.close();
      if (glToVk != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToVk);
      if (glToGl != 0) EXTSemaphore.glDeleteSemaphoresEXT(glToGl);
      if (toVk != 0) vkDestroySemaphore(context.device, toVk, null);
      if (toGl != 0) vkDestroySemaphore(context.device, toGl, null);
      ModelInterop.closeHandle(handleToVk);
      ModelInterop.closeHandle(handleToGl);
      if (fence != 0) vkDestroyFence(context.device, fence, null);
      if (cmd != null) vkFreeCommandBuffers(context.device, context.pool, cmd);
    }
  }

  static void blit(
      int source, int target, int x0, int y0, int x1, int y1, int a0, int b0, int a1, int b1) {
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    boolean scissors = glIsEnabled(GL_SCISSOR_TEST), srgb = glIsEnabled(GL_FRAMEBUFFER_SRGB);
    try {
      glDisable(GL_SCISSOR_TEST);
      glDisable(GL_FRAMEBUFFER_SRGB);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, source);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, target);
      glBlitFramebuffer(x0, y0, x1, y1, a0, b0, a1, b1, GL_COLOR_BUFFER_BIT, GL_NEAREST);
    } finally {
      if (scissors) glEnable(GL_SCISSOR_TEST);
      if (srgb) glEnable(GL_FRAMEBUFFER_SRGB);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
    }
  }

  public void close() {
    if (context.device != null) {
      idle();
      for (var slot : slots) slot.close();
      slots = new Slot[0];
      if (history != null) {
        history.close();
        history = null;
      }
      for (var p : pipelines.values())
        for (long handle : p.handles) vkDestroyPipeline(context.device, handle, null);
      pipelines.clear();
      if (pipelineLayout != 0) vkDestroyPipelineLayout(context.device, pipelineLayout, null);
      if (descriptorLayout != 0)
        vkDestroyDescriptorSetLayout(context.device, descriptorLayout, null);
    }
    context.close();
    historyReady = false;
    historySeeded = false;
  }
}
