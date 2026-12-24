// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL21.*;
import static org.lwjgl.opengl.GL32.*;

import java.nio.*;
import java.util.*;
import org.lwjgl.system.MemoryUtil;

/** A bounded PBO snapshot. Readback is consumed only after a zero-timeout fence poll. */
final class TileReadback implements AutoCloseable {
  static final long MAX_BYTES = 96L * 1024 * 1024;

  static final class TextureCopy implements UiFrame.TextureSource, AutoCloseable {
    final int w, h;
    final boolean linear, repeat;
    final long revision;
    ByteBuffer pixels;

    TextureCopy(UiFrame.TextureSource s) {
      w = s.width();
      h = s.height();
      linear = s.linear();
      repeat = s.repeat();
      revision = s.revision();
    }

    boolean matches(UiFrame.TextureSource s) {
      return !s.dynamic()
          && w == s.width()
          && h == s.height()
          && revision == s.revision()
          && linear == s.linear()
          && repeat == s.repeat();
    }

    public int width() {
      return w;
    }

    public int height() {
      return h;
    }

    public boolean linear() {
      return linear;
    }

    public boolean repeat() {
      return repeat;
    }

    public boolean dynamic() {
      return false;
    }

    public long revision() {
      return revision;
    }

    public void read(ByteBuffer out) {
      MemoryUtil.memCopy(
          MemoryUtil.memAddress(pixels), MemoryUtil.memAddress(out), pixels.capacity());
    }

    public void close() {
      if (pixels != null) {
        MemoryUtil.memFree(pixels);
        pixels = null;
      }
    }
  }

  private record Import(Object key, PzUiAdapter.Source source, TextureCopy copy, int offset) {}

  final TileFrame frame;
  private final List<Import> imports = new ArrayList<>();
  private int pbo, size;
  private long fence;
  private boolean complete;
  ByteBuffer color, depth;

  TileReadback(TileFrame frame, Map<Object, TextureCopy> cache) {
    this.frame = frame;
    long bytes = (long) frame.width * frame.height * 6;
    try {
      for (var e : frame.textures.entrySet()) {
        var s = (PzUiAdapter.Source) e.getValue();
        if (s.dynamic()) throw new UnsupportedOperationException("dynamic tile atlas");
        TextureCopy old = cache.get(e.getKey());
        if (old != null && old.matches(s)) {
          e.setValue(old);
          continue;
        }
        TextureCopy copy = new TextureCopy(s);
        long cachedBytes = 0;
        for (TextureCopy t : cache.values()) cachedBytes += (long) t.w * t.h * 4;
        long incoming = 0;
        for (Import i : imports) incoming += (long) i.copy.w * i.copy.h * 4;
        if (cachedBytes + incoming + (long) copy.w * copy.h * 4 > 256L * 1024 * 1024)
          throw new UnsupportedOperationException("tile snapshot cache budget 256 MiB");
        long n = (long) copy.w * copy.h * 4;
        if (bytes + n > MAX_BYTES)
          throw new UnsupportedOperationException("tile snapshot exceeds 96 MiB");
        imports.add(new Import(e.getKey(), s, copy, (int) bytes));
        bytes += n;
        e.setValue(copy);
      }
      if (bytes > MAX_BYTES) throw new UnsupportedOperationException("large tile cache");
      size = (int) bytes;
      int bound = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
      int[]
          names =
              {
                GL_PACK_ALIGNMENT,
                GL_PACK_ROW_LENGTH,
                GL_PACK_SKIP_PIXELS,
                GL_PACK_SKIP_ROWS,
                GL_PACK_SWAP_BYTES
              },
          saved = new int[names.length];
      for (int i = 0; i < names.length; i++) saved[i] = glGetInteger(names[i]);
      try {
        pbo = glGenBuffers();
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        glBufferData(GL_PIXEL_PACK_BUFFER, size, GL_STREAM_READ);
        for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 1 : 0);
        glReadPixels(0, 0, frame.width, frame.height, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
        glReadPixels(
            0,
            0,
            frame.width,
            frame.height,
            GL_DEPTH_COMPONENT,
            GL_UNSIGNED_SHORT,
            (long) frame.width * frame.height * 4);
        for (Import imp : imports) imp.source.readToPbo(imp.offset);
        fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        glFlush();
      } finally {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, bound);
        for (int i = 0; i < names.length; i++) glPixelStorei(names[i], saved[i]);
      }
    } catch (Throwable e) {
      close();
      throw e;
    }
  }

  boolean ready() {
    int state = glClientWaitSync(fence, 0, 0);
    if (state == GL_WAIT_FAILED) throw new IllegalStateException("tile readback fence failed");
    return state == GL_ALREADY_SIGNALED || state == GL_CONDITION_SATISFIED;
  }

  void collect(Map<Object, TextureCopy> cache) {
    int bound = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
    ByteBuffer mapped = null, cpu = null;
    try {
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
      mapped = glMapBuffer(GL_PIXEL_PACK_BUFFER, GL_READ_ONLY, size, null);
      if (mapped == null) throw new IllegalStateException("tile PBO mapping failed");
      // One sequential copy out of potentially uncached mapped GPU memory.
      cpu = MemoryUtil.memAlloc(size).order(ByteOrder.nativeOrder());
      MemoryUtil.memCopy(MemoryUtil.memAddress(mapped), MemoryUtil.memAddress(cpu), size);
      boolean intact = glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
      mapped = null;
      if (!intact) throw new IllegalStateException("tile PBO contents lost");
      int pixels = frame.width * frame.height, bytes = pixels * 4;
      color = MemoryUtil.memAlloc(bytes);
      depth = MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
      MemoryUtil.memCopy(MemoryUtil.memAddress(cpu), MemoryUtil.memAddress(color), bytes);
      for (int p = 0; p < pixels; p++)
        depth.putFloat(p * 4, (cpu.getShort(bytes + p * 2) & 65535) / 65535f);
      for (Import imp : imports) {
        imp.copy.pixels = MemoryUtil.memAlloc(imp.copy.w * imp.copy.h * 4);
        MemoryUtil.memCopy(
            MemoryUtil.memAddress(cpu) + imp.offset,
            MemoryUtil.memAddress(imp.copy.pixels),
            imp.copy.pixels.capacity());
      }
      for (Import imp : imports) {
        TextureCopy old = cache.put(imp.key, imp.copy);
        if (old != null) old.close();
      }
      complete = true;
    } finally {
      if (mapped != null) glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, bound);
      if (cpu != null) MemoryUtil.memFree(cpu);
    }
  }

  void transferred() {
    color = null;
    depth = null;
  }

  public void close() {
    if (fence != 0) {
      glDeleteSync(fence);
      fence = 0;
    }
    if (pbo != 0) {
      glDeleteBuffers(pbo);
      pbo = 0;
    }
    if (color != null) {
      MemoryUtil.memFree(color);
      color = null;
    }
    if (depth != null) {
      MemoryUtil.memFree(depth);
      depth = null;
    }
    if (!complete) for (Import imp : imports) imp.copy.close();
  }
}
