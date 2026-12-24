// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.*;
import static org.lwjgl.opengl.GL32.*;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.MemoryUtil;

/** Imports source atlases only. Never reads the native rendered chunk or its depth. */
final class DirectAtlas {
  private final Map<Object, TileReadback.TextureCopy> cache = new IdentityHashMap<>();

  private record Import(
      Object key, PzUiAdapter.Source source, TileReadback.TextureCopy copy, int offset) {}

  private List<Import> pending;
  private int pbo, bytes;
  private long fence;
  long importedBytes;

  boolean bind(TileFrame frame) {
    List<Import> missing = new ArrayList<>();
    long total = 0;
    for (var t : cache.values()) total += (long) t.w * t.h * 4;
    int size = 0;
    for (var e : frame.textures.entrySet()) {
      var s = (PzUiAdapter.Source) e.getValue();
      if (s.dynamic()) throw new UnsupportedOperationException("dynamic atlas");
      var old = cache.get(e.getKey());
      if (old != null && old.matches(s)) {
        e.setValue(old);
        VulkanAssets.atlasCpu(0, true);
        continue;
      }
      var copy = new TileReadback.TextureCopy(s);
      long n = (long) copy.w * copy.h * 4;
      if (total + size + n > 256L * 1024 * 1024 || size + n > 96L * 1024 * 1024)
        throw new UnsupportedOperationException("atlas import budget");
      missing.add(new Import(e.getKey(), s, copy, size));
      size += (int) n;
    }
    if (missing.isEmpty()) return true;
    if (pending == null) enqueue(missing, size);
    return false;
  }

  private void enqueue(List<Import> list, int size) {
    int bound = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
    int[] names = {
      GL_PACK_ALIGNMENT,
      GL_PACK_ROW_LENGTH,
      GL_PACK_SKIP_PIXELS,
      GL_PACK_SKIP_ROWS,
      GL_PACK_SWAP_BYTES
    };
    int[] old = new int[names.length];
    for (int i = 0; i < names.length; i++) old[i] = glGetInteger(names[i]);
    pending = list;
    bytes = size;
    try {
      pbo = glGenBuffers();
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
      glBufferData(GL_PIXEL_PACK_BUFFER, size, GL_STREAM_READ);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 1 : 0);
      for (var imp : list) imp.source.readToPbo(imp.offset);
      fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
      glFlush();
    } catch (Throwable e) {
      closePending();
      throw e;
    } finally {
      glBindBuffer(GL_PIXEL_PACK_BUFFER, bound);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], old[i]);
    }
  }

  /** Call only while the worker is idle; cached snapshots must outlive submitted jobs. */
  void poll() {
    if (pending == null) return;
    int ready = glClientWaitSync(fence, 0, 0);
    if (ready == GL_WAIT_FAILED) throw new IllegalStateException("atlas fence failed");
    if (ready != GL_ALREADY_SIGNALED && ready != GL_CONDITION_SATISFIED) return;
    int bound = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
    ByteBuffer mapped = null;
    try {
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
      mapped = glMapBuffer(GL_PIXEL_PACK_BUFFER, GL_READ_ONLY, bytes, null);
      if (mapped == null) throw new IllegalStateException("atlas mapping failed");
      // Copy each atlas slice straight from the mapped PBO — no intermediate full-size CPU staging
      // buffer.
      for (var imp : pending) {
        if (!imp.copy.matches(imp.source)) continue;
        var pixels = MemoryUtil.memAlloc(imp.copy.w * imp.copy.h * 4);
        MemoryUtil.memCopy(
            MemoryUtil.memAddress(mapped) + imp.offset,
            MemoryUtil.memAddress(pixels),
            pixels.capacity());
        imp.copy.pixels = pixels;
        var old = cache.put(imp.key, imp.copy);
        if (old != null) old.close();
        importedBytes += pixels.capacity();
        VulkanAssets.atlasCpu(pixels.capacity(), false);
      }
      boolean intact = glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
      mapped = null;
      if (!intact) throw new IllegalStateException("atlas storage lost");
    } finally {
      if (mapped != null) glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, bound);
      closePending();
    }
  }

  void closePending() {
    if (fence != 0) {
      glDeleteSync(fence);
      fence = 0;
    }
    if (pbo != 0) {
      glDeleteBuffers(pbo);
      pbo = 0;
    }
    pending = null;
    bytes = 0;
  }

  void closeSnapshots() {
    for (var t : cache.values()) t.close();
    cache.clear();
  }
}
