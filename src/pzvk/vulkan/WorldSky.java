// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.FoundationFrame.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;
import zombie.core.opengl.*;
import zombie.core.textures.*;

/**
 * Procedural reflection producer: Vulkan image retained for vehicles. Legacy export is outbound
 * only.
 */
public final class WorldSky {
  static int active;
  static ActorSceneRaster raster;
  static VkCommandBuffer command;
  static long fence;
  static ItemAtlasExport export;
  static long draws, hits;
  static final Map<Integer, FoundationResources.Target> targets = new LinkedHashMap<>();
  static boolean committed, failed;

  public static void begin(int fbo) {
    ActorBatchSession.boundary("sky target");
    active = OwnedVboScene.enabled() ? fbo : 0;
  }

  public static void end() {
    active = 0;
  }

  static ActorSceneImage image(TextureID texture, NativeModelTexture shape) {
    if (texture == null || texture.getID() != shape.id()) return null;
    var target = targets.get(shape.id());
    if (target == null || !target.ready) return null;
    if (shape.width() != target.color.w || shape.height() != target.color.h || shape.levels() != 1)
      throw new IllegalArgumentException("Sky reflection source shape");
    hits++;
    return new ActorSceneImage(
        target, shape.magLinear(), shape.repeat(), shape.minLinear(), shape.mipLinear(), 1);
  }

  static boolean draw(ByteBuffer vertices, ShaderProgram shader) throws Exception {
    if (failed) throw new IllegalStateException("Sky owner faulted");
    if (active == 0 || glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != active)
      throw new IllegalArgumentException("Sky destination scope");
    var program = WorldPrograms.get(shader.getShaderID(), true);
    if (!program.samplers.isEmpty())
      throw new IllegalArgumentException("Sky unexpected source samplers");
    try (var s = MemoryStack.stackPush()) {
      var vp = s.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, vp);
      int w = vp.get(2), h = vp.get(3);
      boolean stencil = false;
      if (glIsEnabled(GL_STENCIL_TEST) && glGetInteger(GL_STENCIL_BITS) > 0)
        for (int[] f :
            new int[][] {
              {
                GL_STENCIL_FUNC,
                GL_STENCIL_WRITEMASK,
                GL_STENCIL_FAIL,
                GL_STENCIL_PASS_DEPTH_FAIL,
                GL_STENCIL_PASS_DEPTH_PASS
              },
              {
                GL_STENCIL_BACK_FUNC,
                GL_STENCIL_BACK_WRITEMASK,
                GL_STENCIL_BACK_FAIL,
                GL_STENCIL_BACK_PASS_DEPTH_FAIL,
                GL_STENCIL_BACK_PASS_DEPTH_PASS
              }
            })
          stencil |=
              glGetInteger(f[0]) != GL_ALWAYS
                  || (glGetInteger(f[1]) != 0
                      && (glGetInteger(f[2]) != GL_KEEP
                          || glGetInteger(f[3]) != GL_KEEP
                          || glGetInteger(f[4]) != GL_KEEP));
      if (vp.get(0) != 0
          || vp.get(1) != 0
          || w != 512
          || h != 512
          || glIsEnabled(GL_DEPTH_TEST)
          || stencil
          || glGetInteger(GL_SAMPLES) > 1)
        throw new IllegalArgumentException(
            "Sky raster contract viewport="
                + vp.get(0)
                + ","
                + vp.get(1)
                + ","
                + w
                + ","
                + h
                + " depth="
                + glIsEnabled(GL_DEPTH_TEST)
                + "/"
                + glGetInteger(GL_DEPTH_FUNC)
                + "/"
                + glGetBoolean(GL_DEPTH_WRITEMASK)
                + " stencil="
                + glIsEnabled(GL_STENCIL_TEST)
                + "/"
                + glGetInteger(GL_STENCIL_BITS)
                + "/"
                + glGetInteger(GL_STENCIL_FUNC)
                + "/"
                + glGetInteger(GL_STENCIL_WRITEMASK)
                + "/"
                + glGetInteger(GL_STENCIL_PASS_DEPTH_PASS));
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        glGetIntegerv(GL_SCISSOR_BOX, vp);
        if (vp.get(0) > 0
            || vp.get(1) > 0
            || vp.get(0) + vp.get(2) < w
            || vp.get(1) + vp.get(3) < h) throw new IllegalArgumentException("Sky partial scissor");
      }
      int texture =
          glGetFramebufferAttachmentParameteri(
              GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
      if (glGetFramebufferAttachmentParameteri(
                  GL_DRAW_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE)
              != GL_TEXTURE
          || texture <= 0) throw new IllegalArgumentException("Sky color attachment");
      var material = new SceneFrame.Material();
      program.capture(shader.getShaderID(), material, false);
      material.nativeTextures = new Object[0];
      LiveActorMaterials.start();
      var d = LiveActorMaterials.gpu;
      var host = LiveActorMaterials.host;
      if (!d.nativeClipDepth) throw new IllegalArgumentException("Sky native clip unavailable");
      ActorBatchSession.boundary("sky revision");
      var target = targets.get(texture);
      if (target == null) {
        if (targets.size() >= 2) throw new IllegalArgumentException("Sky target count");
        var ref = new Ref(Kind.TARGET, "world-sky-" + texture, 1);
        var ticket =
            LiveActorMaterials.queue.submit(
                new FoundationFrame(List.of(new Target(ref, w, h, true)), List.of()));
        if (ticket == null) throw new IllegalArgumentException("Sky allocation queue");
        d.pump();
        d.awaitIdle();
        if (ticket.status != FoundationQueue.Status.COMPLETE)
          throw new IllegalStateException("Sky allocation failed: " + ticket.error);
        target = (FoundationResources.Target) d.resources.get(ref.key());
        targets.put(texture, target);
      }
      if (raster == null) {
        raster = new ActorSceneRaster(d.device, d.physical, host.pipelineCacheHandle());
        raster.usePrivate(w, h);
        var out = s.mallocLong(1);
        check(
            vkCreateFence(
                d.device,
                VkFenceCreateInfo.calloc(s).sType$Default().flags(VK_FENCE_CREATE_SIGNALED_BIT),
                null,
                out),
            "sky fence");
        fence = out.get(0);
        var ptr = s.mallocPointer(1);
        check(
            vkAllocateCommandBuffers(
                d.device,
                VkCommandBufferAllocateInfo.calloc(s)
                    .sType$Default()
                    .commandPool(host.pool)
                    .level(VK_COMMAND_BUFFER_LEVEL_PRIMARY)
                    .commandBufferCount(1),
                ptr),
            "sky command");
        command = new VkCommandBuffer(ptr.get(0), d.device);
        export = new ItemAtlasExport(host, 4L * 1024 * 1024);
        export.initializeCycle();
      }
      check(vkWaitForFences(d.device, fence, true, 2_000_000_000L), "sky previous producer");
      try (var frame = new SceneFrame(w, h, vertices)) {
        var mask = s.malloc(4);
        glGetBooleanv(GL_COLOR_WRITEMASK, mask);
        for (int i = 0; i < 4; i++)
          if (mask.get(i) == 0) throw new IllegalArgumentException("Sky color mask");
        int equation = glGetInteger(GL_BLEND_EQUATION_RGB);
        if (equation != glGetInteger(GL_BLEND_EQUATION_ALPHA))
          throw new IllegalArgumentException("Sky blend equation");
        frame.draws.add(
            new SceneFrame.Draw(
                0,
                vertices.remaining() / 64,
                null,
                new TileFrame.State(
                    glIsEnabled(GL_BLEND),
                    glGetInteger(GL_BLEND_SRC_RGB),
                    glGetInteger(GL_BLEND_DST_RGB),
                    glGetInteger(GL_BLEND_SRC_ALPHA),
                    glGetInteger(GL_BLEND_DST_ALPHA),
                    equation,
                    15,
                    false,
                    false,
                    GL_ALWAYS),
                material,
                glIsEnabled(GL_CULL_FACE)
                    ? glGetInteger(GL_CULL_FACE_MODE) == GL_FRONT
                        ? 1
                        : glGetInteger(GL_CULL_FACE_MODE) == GL_BACK ? 2 : 3
                    : 0,
                glGetInteger(GL_FRONT_FACE) == GL_CCW ? 1 : 0));
        raster.viewport(0, 0, w, h);
        raster.prepare(frame);
        var color = s.mallocFloat(4);
        glGetFloatv(GL_COLOR_CLEAR_VALUE, color);
        float[] clear = new float[4];
        color.get(clear);
        check(vkResetCommandBuffer(command, 0), "sky reset");
        check(
            vkBeginCommandBuffer(command, VkCommandBufferBeginInfo.calloc(s).sType$Default()),
            "sky begin");
        raster.clearOwned(command, clear);
        raster.record(command, 0, frame);
        raster.copyOwnedColor(command, target);
        check(vkEndCommandBuffer(command), "sky end");
        check(vkResetFences(d.device, fence), "sky reset fence");
        committed = true;
        check(
            vkQueueSubmit(
                d.queue,
                VkSubmitInfo.calloc(s)
                    .sType$Default()
                    .pCommandBuffers(s.pointers(command.address())),
                fence),
            "sky submit");
        check(vkWaitForFences(d.device, fence, true, 2_000_000_000L), "sky result");
        target.ready = true;
        target.contentVersion++;
        export.exportColor(target, texture);
        draws++;
        committed = false;
        return true;
      }
    }
  }

  static String stats() {
    return "skyDraws="
        + draws
        + " reflectionHits="
        + hits
        + " skyTargets="
        + targets.size()
        + " skyFailed="
        + failed;
  }

  static void close() {
    if (LiveActorMaterials.host == null) return;
    var host = LiveActorMaterials.host;
    if (fence != 0) check(vkWaitForFences(host.device, fence, true, 2_000_000_000L), "sky close");
    if (export != null) {
      export.await();
      export.close();
      export = null;
    }
    if (raster != null) {
      raster.close();
      raster = null;
    }
    if (command != null) {
      vkFreeCommandBuffers(host.device, host.pool, command);
      command = null;
    }
    if (fence != 0) {
      vkDestroyFence(host.device, fence, null);
      fence = 0;
    }
    targets.clear();
    active = 0;
  }
}
