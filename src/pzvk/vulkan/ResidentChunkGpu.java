// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;

import java.lang.reflect.*;
import java.nio.*;
import java.util.*;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.vulkan.*;

/**
 * Vulkan-resident recording around the byte-identical original ChunkGpu. Its shader loader,
 * preparation, pipeline arithmetic and old exported record remain the original implementation. No
 * output buffer or GL owner is used.
 */
final class ResidentChunkGpu implements AutoCloseable {
  private static final Field DEVICE = field(ChunkGpu.class, "device"),
      LAYOUT = field(ChunkGpu.class, "layout"),
      VERTICES = field(ChunkGpu.class, "vertices"),
      PIPELINES = field(ChunkGpu.class, "pipelines");
  private static final Method KEY = method("key", TileFrame.State.class);
  private static final Class<?> BUFFER = VERTICES.getType();
  private static final Field BUFFER_HANDLE = field(BUFFER, "buffer"),
      BUFFER_CAPACITY = field(BUFFER, "capacity");
  private static final Method PIPELINE = method("pipeline", KEY.getReturnType());
  final ChunkGpu original;
  private final VkDevice device;
  private final Map<TileFrame.State, Long> preparedPipelines = new HashMap<>();
  private long layout, vertices;
  private int w, h;
  private TileFrame preparedFrame;

  ResidentChunkGpu(ModelInterop context, ChunkAssets assets) {
    original = new ChunkGpu(context, assets);
    device = (VkDevice) get(DEVICE, original);
  }

  private static Field field(Class<?> type, String name) {
    try {
      var value = type.getDeclaredField(name);
      value.setAccessible(true);
      return value;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Resident chunk field " + name, e);
    }
  }

  private static Method method(String name, Class<?>... types) {
    try {
      var value = ChunkGpu.class.getDeclaredMethod(name, types);
      value.setAccessible(true);
      return value;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Resident chunk method " + name, e);
    }
  }

  private static Object get(Field field, Object owner) {
    try {
      return field.get(owner);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException("Resident chunk field access", e);
    }
  }

  private static Object call(Method method, Object owner, Object... arguments) {
    try {
      return method.invoke(owner, arguments);
    } catch (ReflectiveOperationException e) {
      Throwable cause = e instanceof InvocationTargetException ? e.getCause() : e;
      if (cause instanceof RuntimeException failure) throw failure;
      throw new IllegalStateException("Resident chunk original method", cause);
    }
  }

  void resize(int w, int h) {
    original.resize(w, h);
    this.w = w;
    this.h = h;
  }

  long renderPass() {
    return original.renderPass;
  }

  int vertexCapacity() {
    Object buffer = get(VERTICES, original);
    return buffer == null ? 0 : ((Number) get(BUFFER_CAPACITY, buffer)).intValue();
  }

  long vertexBuffer() {
    Object buffer = get(VERTICES, original);
    return buffer == null ? 0 : ((Number) get(BUFFER_HANDLE, buffer)).longValue();
  }

  void prepare(TileFrame frame) {
    original.prepare(frame);
    layout = ((Number) get(LAYOUT, original)).longValue();
    vertices = vertexBuffer();
    preparedPipelines.clear();
    @SuppressWarnings("unchecked")
    var pipelines = (Map<Object, Long>) get(PIPELINES, original);
    for (var draw : frame.draws)
      if (!preparedPipelines.containsKey(draw.state())) {
        Object key = call(KEY, null, draw.state());
        Long pipeline = pipelines.get(key);
        if (pipeline == null) pipeline = ((Number) call(PIPELINE, original, key)).longValue();
        preparedPipelines.put(draw.state(), pipeline);
      }
    preparedFrame = frame;
  }

  /** Position of a contiguous model range in the original tile draw stream. */
  record ModelSpan(int tileOffset, int firstModel, int endModel) {}

  void record(VkCommandBuffer command, TileFrame frame) {
    recordMixed(command, frame, null, null, List.of());
  }

  void recordMixed(
      VkCommandBuffer command,
      TileFrame frame,
      ActorSceneRaster models,
      SceneFrame scene,
      List<ModelSpan> spans) {
    var target = original.target;
    var lease = original.lease;
    if (target == null || lease == null || frame != preparedFrame || vertices == 0)
      throw new IllegalStateException("Resident chunk resources not pinned/prepared");
    if (models != null) {
      if (scene == null || scene.width != w || scene.height != h || spans.isEmpty())
        throw new IllegalArgumentException("Mixed chunk model target differs or is empty");
      int previousTile = 0, nextModel = 0;
      for (var span : spans) {
        if (span.tileOffset < previousTile
            || span.tileOffset > frame.draws.size()
            || span.firstModel != nextModel
            || span.endModel <= span.firstModel
            || span.endModel > scene.draws.size())
          throw new IllegalArgumentException("Mixed chunk draw ranges are out of order");
        previousTile = span.tileOffset;
        nextModel = span.endModel;
      }
      if (nextModel != scene.draws.size())
        throw new IllegalArgumentException("Mixed chunk model range is incomplete");
    } else if (scene != null || !spans.isEmpty())
      throw new IllegalArgumentException("Missing mixed chunk model recorder");

    original.assets.recordWhite(command);
    if (models != null) models.recordExternalPrepass(command, scene);
    try (var stack = MemoryStack.stackPush()) {
      var clear = VkClearValue.calloc(2, stack);
      clear.get(0).color().float32(0, 0).float32(1, 0).float32(2, 0).float32(3, 0);
      clear.get(1).depthStencil().set(1, 0);
      var begin =
          VkRenderPassBeginInfo.calloc(stack)
              .sType$Default()
              .renderPass(original.renderPass)
              .framebuffer(target.framebuffer)
              .pClearValues(clear);
      begin.renderArea().extent().set(w, h);
      vkCmdBeginRenderPass(command, begin, VK_SUBPASS_CONTENTS_INLINE);
    }
    int firstTile = 0;
    for (var span : spans) {
      recordTiles(command, frame, lease, firstTile, span.tileOffset);
      models.recordExternalDraws(command, scene, span.firstModel, span.endModel);
      firstTile = span.tileOffset;
    }
    recordTiles(command, frame, lease, firstTile, frame.draws.size());
    vkCmdEndRenderPass(command);
    if (target.color.levels > 1) {
      try (var stack = MemoryStack.stackPush()) {
        var barrier =
            VkMemoryBarrier.calloc(1, stack)
                .sType$Default()
                .srcAccessMask(VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT)
                .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
        vkCmdPipelineBarrier(
            command,
            VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
            VK_PIPELINE_STAGE_TRANSFER_BIT,
            0,
            barrier,
            null,
            null);
      }
      ChunkSceneMip.finish(command, target.color);
    } else
      target.color.barrier(
          command,
          VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
          VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
          VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT,
          VK_ACCESS_SHADER_READ_BIT,
          VK_PIPELINE_STAGE_COLOR_ATTACHMENT_OUTPUT_BIT,
          VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
    target.depth.barrier(
        command,
        VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
        VK_IMAGE_LAYOUT_SHADER_READ_ONLY_OPTIMAL,
        VK_ACCESS_DEPTH_STENCIL_ATTACHMENT_WRITE_BIT,
        VK_ACCESS_SHADER_READ_BIT,
        VK_PIPELINE_STAGE_EARLY_FRAGMENT_TESTS_BIT | VK_PIPELINE_STAGE_LATE_FRAGMENT_TESTS_BIT,
        VK_PIPELINE_STAGE_FRAGMENT_SHADER_BIT);
    preparedFrame = null;
  }

  private void recordTiles(
      VkCommandBuffer command, TileFrame frame, ChunkAssets.Lease lease, int first, int end) {
    if (first == end) return;
    try (var stack = MemoryStack.stackPush()) {
      vkCmdSetViewport(
          command,
          0,
          VkViewport.calloc(1, stack).x(0).y(0).width(w).height(h).minDepth(0).maxDepth(1));
      var scissor = VkRect2D.calloc(1, stack);
      scissor.extent().set(w, h);
      vkCmdSetScissor(command, 0, scissor);
      vkCmdBindVertexBuffers(command, 0, stack.longs(vertices), stack.longs(0));
    }
    long bound = 0;
    for (int i = first; i < end; i++)
      try (var stack = MemoryStack.stackPush()) {
        var draw = frame.draws.get(i);
        Long pipeline = preparedPipelines.get(draw.state());
        if (pipeline == null)
          throw new IllegalStateException("Resident chunk pipeline changed after preparation");
        if (pipeline != bound) {
          vkCmdBindPipeline(command, VK_PIPELINE_BIND_POINT_GRAPHICS, pipeline);
          bound = pipeline;
        }
        vkCmdBindDescriptorSets(
            command,
            VK_PIPELINE_BIND_POINT_GRAPHICS,
            layout,
            0,
            stack.longs(
                lease.descriptor(draw.texture()),
                lease.descriptor(draw.depth()),
                lease.descriptor(draw.mask())),
            null);
        var push = stack.malloc(80).order(ByteOrder.nativeOrder());
        for (float value : draw.matrix()) push.putFloat(value);
        push.putFloat(draw.z())
            .putFloat(draw.from())
            .putFloat(draw.to())
            .putInt(draw.shader() | (draw.state().alphaTest() ? 256 : 0))
            .flip();
        vkCmdPushConstants(
            command, layout, VK_SHADER_STAGE_VERTEX_BIT | VK_SHADER_STAGE_FRAGMENT_BIT, 0, push);
        vkCmdDraw(command, draw.count(), 1, draw.first(), 0);
      }
  }

  public void close() {
    preparedFrame = null;
    preparedPipelines.clear();
    original.close();
  }
}
