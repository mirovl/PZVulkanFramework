// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Slot-local Vulkan resources. prepare/close run only after the owning slot's fence. */
final class ResourceGpu implements AutoCloseable {
  private static final int HEADER_BYTES = 65 * 16;
  private final ModelInterop context;
  private final Map<String, SceneGpu> scenes = new HashMap<>();
  private final Map<String, SceneFrame> pending = new LinkedHashMap<>();
  private final Map<String, Integer> indices = new HashMap<>(), offsets = new HashMap<>();
  private long revision = -1;
  private Set<String> requested = Set.of();
  private Buffer heap, upload;
  private int bytes;
  private boolean dirty;

  ResourceGpu(ModelInterop context) {
    this.context = context;
  }

  long buffer() {
    return heap.buffer;
  }

  long size() {
    return bytes;
  }

  int index(String handle) {
    return indices.getOrDefault(handle, 0);
  }

  void prepare(ResourceRegistry.Snapshot snapshot, List<EffectRegistry.Pass> passes) {
    Set<String> used = new HashSet<>();
    for (var p : passes)
      for (String handle : p.bindings())
        if (handle != null && snapshot.resources().containsKey(handle)) used.add(handle);
    if (revision == snapshot.revision() && requested.equals(used) && heap != null) return;
    clearPending();
    indices.clear();
    offsets.clear();
    bytes = HEADER_BYTES;
    for (var r : snapshot.resources().values())
      if (used.contains(r.handle())) {
        indices.put(r.handle(), indices.size() + 1);
        offsets.put(r.handle(), bytes);
        bytes += (int) ((r.bytes() + 3) & ~3L);
      }
    if (heap == null || heap.bytes != bytes) {
      if (heap != null) heap.close();
      heap = null;
      if (upload != null) upload.close();
      upload = null;
      heap = new Buffer(bytes, false);
      upload = new Buffer(bytes, true);
    }
    MemoryUtil.memSet(MemoryUtil.memAddress(upload.mapped), 0, bytes);
    scenes
        .entrySet()
        .removeIf(
            e -> {
              if (!used.contains(e.getKey())) {
                e.getValue().close();
                return true;
              }
              return false;
            });
    for (var r : snapshot.resources().values())
      if (used.contains(r.handle())) {
        int at = indices.get(r.handle()) * 16, offset = offsets.get(r.handle());
        int kind = r.kind().equals("texture") ? 1 : r.kind().equals("target") ? 2 : 3;
        upload
            .mapped
            .putInt(at, offset / 4)
            .putInt(at + 4, r.width())
            .putInt(at + 8, r.height())
            .putInt(at + 12, kind);
        if (kind == 1) {
          for (int i = 0; i < r.pixels().length; i++)
            upload.mapped.putInt(offset + i * 4, r.pixels()[i]);
        } else if (kind == 3) {
          for (int i = 0; i < r.data().length; i++)
            upload.mapped.putFloat(offset + i * 4, r.data()[i]);
        } else {
          SceneGpu scene = scenes.get(r.handle());
          if (scene == null) {
            scene = new SceneGpu(context.device, context.physical);
            scenes.put(r.handle(), scene);
          }
          scene.resizeManaged(r.width(), r.height());
          SceneFrame frame = frame(r, snapshot.resources());
          pending.put(r.handle(), frame);
          scene.retainTextures(frame.textures.keySet());
          scene.prepare(frame);
        }
      }
    revision = snapshot.revision();
    requested = Set.copyOf(used);
    dirty = true;
  }

  private SceneFrame frame(
      ResourceRegistry.Resource target, Map<String, ResourceRegistry.Resource> resources) {
    int count = 0;
    for (var draw : target.draws()) count += resources.get(draw.mesh()).data().length / 8;
    if (count > 131070)
      throw new IllegalArgumentException("Updated mesh exceeds target vertex budget");
    SceneFrame frame = new SceneFrame(target.width(), target.height(), Math.max(1, count));
    try {
      int first = 0;
      for (var draw : target.draws()) {
        var mesh = resources.get(draw.mesh());
        var mat = resources.get(draw.material());
        float[] v = mesh.data();
        for (int i = 0; i < v.length; i += 8)
          frame.vertex(v[i], v[i + 1], v[i + 2], v[i + 3], v[i + 4], v[i + 5], v[i + 6], v[i + 7]);
        var material =
            new SceneFrame.Material()
                .unlit()
                .tint(mat.tint()[0], mat.tint()[1], mat.tint()[2], mat.tint()[3]);
        System.arraycopy(target.projection(), 0, material.values, 0, 16);
        System.arraycopy(draw.transform(), 0, material.values, 16, 16);
        ResourceRegistry.Resource texture =
            mat.texture() == null ? null : resources.get(mat.texture());
        if (texture != null)
          frame.textures.put(
              texture,
              new UiFrame.TextureSource() {
                public int width() {
                  return texture.width();
                }

                public int height() {
                  return texture.height();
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

                public long revision() {
                  return texture.revision();
                }

                public void read(ByteBuffer out) {
                  for (int i = 0; i < texture.pixels().length; i++)
                    out.putInt(i * 4, texture.pixels()[i]);
                }
              });
        var state =
            new TileFrame.State(
                mat.blend(),
                770,
                771,
                1,
                771,
                32774,
                15,
                mat.depthTest(),
                mat.depthWrite(),
                515,
                false);
        int n = v.length / 8;
        frame.draws.add(
            new SceneFrame.Draw(
                first, n, texture, state, material, 0, VK_FRONT_FACE_COUNTER_CLOCKWISE));
        first += n;
      }
      frame.vertices.flip();
      frame.validate();
      return frame;
    } catch (Throwable e) {
      frame.close();
      throw e;
    }
  }

  void record(VkCommandBuffer cmd) {
    if (!dirty) return;
    try (MemoryStack s = MemoryStack.stackPush()) {
      var host =
          VkMemoryBarrier.calloc(1, s)
              .sType$Default()
              .srcAccessMask(VK_ACCESS_HOST_WRITE_BIT)
              .dstAccessMask(VK_ACCESS_TRANSFER_READ_BIT);
      vkCmdPipelineBarrier(
          cmd, VK_PIPELINE_STAGE_HOST_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, host, null, null);
      vkCmdCopyBuffer(cmd, upload.buffer, heap.buffer, VkBufferCopy.calloc(1, s).size(bytes));
      // The initial upload clears target regions; order subsequent GPU target copies after it.
      memory(
          cmd,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_TRANSFER_WRITE_BIT);
      for (var e : pending.entrySet()) {
        SceneGpu scene = scenes.get(e.getKey());
        scene.record(cmd, 0, e.getValue());
        vkCmdCopyBuffer(
            cmd,
            scene.managedBuffer(),
            heap.buffer,
            VkBufferCopy.calloc(1, s)
                .dstOffset(offsets.get(e.getKey()))
                .size(scene.managedBytes()));
      }
      memory(
          cmd,
          VK_PIPELINE_STAGE_TRANSFER_BIT,
          VK_PIPELINE_STAGE_COMPUTE_SHADER_BIT,
          VK_ACCESS_TRANSFER_WRITE_BIT,
          VK_ACCESS_SHADER_READ_BIT);
      dirty = false;
    } finally {
      clearPending();
    }
  }

  private static void memory(VkCommandBuffer cmd, int src, int dst, int access, int next) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      vkCmdPipelineBarrier(
          cmd,
          src,
          dst,
          0,
          VkMemoryBarrier.calloc(1, s).sType$Default().srcAccessMask(access).dstAccessMask(next),
          null,
          null);
    }
  }

  private void clearPending() {
    for (var f : pending.values()) f.close();
    pending.clear();
  }

  public void close() {
    clearPending();
    for (var scene : scenes.values()) scene.close();
    scenes.clear();
    if (heap != null) {
      heap.close();
      heap = null;
    }
    if (upload != null) {
      upload.close();
      upload = null;
    }
  }

  private final class Buffer implements AutoCloseable {
    final int bytes;
    long buffer, memory;
    ByteBuffer mapped;

    Buffer(int bytes, boolean host) {
      this.bytes = bytes;
      try (MemoryStack s = MemoryStack.stackPush()) {
        var out = s.mallocLong(1);
        check(
            vkCreateBuffer(
                context.device,
                VkBufferCreateInfo.calloc(s)
                    .sType$Default()
                    .size(bytes)
                    .usage(
                        host
                            ? VK_BUFFER_USAGE_TRANSFER_SRC_BIT
                            : VK_BUFFER_USAGE_TRANSFER_DST_BIT | VK_BUFFER_USAGE_STORAGE_BUFFER_BIT)
                    .sharingMode(VK_SHARING_MODE_EXCLUSIVE),
                null,
                out),
            "resource buffer");
        buffer = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetBufferMemoryRequirements(context.device, buffer, req);
        var properties = VkPhysicalDeviceMemoryProperties.calloc(s);
        vkGetPhysicalDeviceMemoryProperties(context.physical, properties);
        int
            flags =
                host
                    ? VK_MEMORY_PROPERTY_HOST_VISIBLE_BIT | VK_MEMORY_PROPERTY_HOST_COHERENT_BIT
                    : VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT,
            type = -1;
        for (int i = 0; i < properties.memoryTypeCount(); i++)
          if ((req.memoryTypeBits() & (1 << i)) != 0
              && (properties.memoryTypes(i).propertyFlags() & flags) == flags) {
            type = i;
            break;
          }
        if (type < 0) throw new IllegalStateException("Resource memory type unavailable");
        check(
            vkAllocateMemory(
                context.device,
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .allocationSize(req.size())
                    .memoryTypeIndex(type),
                null,
                out),
            "resource memory");
        memory = out.get(0);
        check(vkBindBufferMemory(context.device, buffer, memory, 0), "resource bind");
        if (host) {
          var ptr = s.mallocPointer(1);
          check(vkMapMemory(context.device, memory, 0, bytes, 0, ptr), "resource map");
          mapped = MemoryUtil.memByteBuffer(ptr.get(0), bytes).order(ByteOrder.nativeOrder());
        }
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      if (mapped != null) {
        vkUnmapMemory(context.device, memory);
        mapped = null;
      }
      if (buffer != 0) {
        vkDestroyBuffer(context.device, buffer, null);
        buffer = 0;
      }
      if (memory != 0) {
        vkFreeMemory(context.device, memory, null);
        memory = 0;
      }
    }
  }
}
