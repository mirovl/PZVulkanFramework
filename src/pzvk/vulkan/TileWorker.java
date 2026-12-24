// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.lwjgl.system.MemoryUtil;

/** One background job, including its unconsumed result. No render-thread waits or GL access. */
final class TileWorker {
  interface Backend extends AutoCloseable {
    void render(TileFrame frame);

    ByteBuffer color();

    ByteBuffer depth();

    String name();

    void close();
  }

  static final class Result implements AutoCloseable {
    final ByteBuffer nativeColor, nativeDepth;
    ByteBuffer color, depth;
    TileComparison.Result comparison;
    String device = "";
    Throwable failure;
    double ms;

    Result(ByteBuffer c, ByteBuffer d) {
      nativeColor = c;
      nativeDepth = d;
    }

    public void close() {
      MemoryUtil.memFree(nativeColor);
      MemoryUtil.memFree(nativeDepth);
      if (color != null) MemoryUtil.memFree(color);
      if (depth != null) MemoryUtil.memFree(depth);
    }
  }

  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "PZ-Vulkan-tiles");
            t.setDaemon(true);
            return t;
          });
  private final Supplier<Backend> factory;
  private Backend backend;
  private Future<Result> pending;
  private boolean closed;

  TileWorker() {
    this(
        () ->
            new Backend() {
              final TileDevice d = new TileDevice();

              public void render(TileFrame f) {
                d.render(f);
              }

              public ByteBuffer color() {
                return d.color();
              }

              public ByteBuffer depth() {
                return d.depth();
              }

              public String name() {
                return d.name;
              }

              public void close() {
                d.close();
              }
            });
  }

  TileWorker(Supplier<Backend> factory) {
    this.factory = factory;
  }

  boolean busy() {
    return pending != null;
  }

  boolean submit(TileFrame f, ByteBuffer c, ByteBuffer z, int mode) {
    if (closed || pending != null) return false;
    pending =
        executor.submit(
            () -> {
              Result result = new Result(c, z);
              long start = System.nanoTime();
              try {
                if (backend == null) backend = factory.get();
                result.device = backend.name();
                backend.render(f);
                ByteBuffer color = backend.color(), depth = backend.depth();
                result.comparison = TileComparison.compare(c, z, color, depth, f.width * f.height);
                if (result.comparison.accepted()) {
                  int bytes = f.width * f.height * 4;
                  result.color = MemoryUtil.memAlloc(bytes);
                  result.depth = MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
                  MemoryUtil.memCopy(
                      MemoryUtil.memAddress(color), MemoryUtil.memAddress(result.color), bytes);
                  MemoryUtil.memCopy(
                      MemoryUtil.memAddress(depth), MemoryUtil.memAddress(result.depth), bytes);
                  if (mode == 2)
                    for (int p = 0; p < bytes; p += 4)
                      if ((result.color.get(p + 3) & 255) > 0) {
                        result.color.put(p, (byte) ((result.color.get(p) & 255) / 3));
                        result.color.put(
                            p + 1,
                            (byte)
                                Math.max(
                                    result.color.get(p + 1) & 255,
                                    (result.color.get(p + 3) & 255) * 3 / 4));
                      }
                }
              } catch (Throwable e) {
                result.failure = e;
              } finally {
                f.close();
                result.ms = (System.nanoTime() - start) / 1e6;
              }
              return result;
            });
    return true;
  }

  Result poll() {
    if (pending == null || !pending.isDone()) return null;
    try {
      return pending.get();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (ExecutionException e) {
      throw new IllegalStateException(e.getCause());
    } finally {
      pending = null;
    }
  }

  void close(Runnable releaseSnapshots) {
    if (closed) return;
    closed = true;
    Future<Result> tail = pending;
    pending = null;
    executor.execute(
        () -> {
          try {
            if (tail != null) tail.get().close();
          } catch (Exception ignored) {
          } finally {
            try {
              if (backend != null) backend.close();
            } finally {
              releaseSnapshots.run();
            }
          }
        });
    executor.shutdown();
  }
}
