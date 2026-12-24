// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.util.concurrent.*;
import java.util.function.Supplier;
import org.lwjgl.system.MemoryUtil;

/** Vulkan-only raster job. No reference image, GL calls or comparison pass. */
final class DirectTileWorker {
  interface Backend extends AutoCloseable {
    void render(TileFrame f);

    ByteBuffer color();

    ByteBuffer depth16();

    String name();

    void close();

    default boolean sharedExport() {
      return false;
    }

    default SharedTileOutput takeShared() {
      return null;
    }

    default void releaseShared(SharedTileOutput shared) {
      if (shared != null) shared.closeVulkan();
    }
  }

  static final class Result implements AutoCloseable {
    ByteBuffer color, depth;
    SharedTileOutput shared;
    String device = "";
    Throwable failure;
    double ms;
    boolean cpuRoundTrip = true;
    volatile Runnable releaseVulkan;
    private int references = 1;

    synchronized Result retain() {
      if (references <= 0) throw new IllegalStateException("tile result already released");
      references++;
      return this;
    }

    public void close() {
      SharedTileOutput releaseShared = null;
      ByteBuffer releaseColor = null, releaseDepth = null;
      Runnable release = null;
      synchronized (this) {
        if (references <= 0) return;
        if (--references != 0) return;
        releaseShared = shared;
        shared = null;
        releaseColor = color;
        color = null;
        releaseDepth = depth;
        depth = null;
        release = releaseVulkan;
        releaseVulkan = null;
      }
      if (releaseShared != null) {
        long bytes = releaseShared.size;
        releaseShared.close();
        VulkanAssets.releaseTileShared(bytes);
        if (release != null) release.run();
        else releaseShared.closeVulkan();
      }
      if (releaseColor != null) MemoryUtil.memFree(releaseColor);
      if (releaseDepth != null) MemoryUtil.memFree(releaseDepth);
    }
  }

  private final Supplier<Backend> factory;
  private Backend backend;
  private final ExecutorService executor =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "PZ-Vulkan-direct-tiles");
            t.setDaemon(true);
            return t;
          });
  private Future<Result> pending;
  private boolean closed;

  DirectTileWorker() {
    this(
        () ->
            new Backend() {
              final TileDevice d = new TileDevice();

              public void render(TileFrame f) {
                d.render(f, d.sharedExport);
              }

              public ByteBuffer color() {
                return d.color();
              }

              public ByteBuffer depth16() {
                return d.depth16();
              }

              public String name() {
                return d.name;
              }

              public boolean sharedExport() {
                return d.sharedExport;
              }

              public SharedTileOutput takeShared() {
                return d.takeShared();
              }

              public void releaseShared(SharedTileOutput shared) {
                d.releaseShared(shared);
              }

              public void close() {
                d.close();
              }
            });
  }

  DirectTileWorker(Supplier<Backend> factory) {
    this.factory = factory;
  }

  boolean busy() {
    return pending != null;
  }

  boolean submit(TileFrame f) {
    if (closed || pending != null) return false;
    pending =
        executor.submit(
            () -> {
              Result r = new Result();
              long started = System.nanoTime();
              try (f) {
                if (backend == null) backend = factory.get();
                r.device = backend.name();
                backend.render(f);
                SharedTileOutput shared = backend.sharedExport() ? backend.takeShared() : null;
                if (shared != null) {
                  r.shared = shared;
                  r.cpuRoundTrip = false;
                  VulkanAssets.acquireTileShared(shared.size);
                  final SharedTileOutput owned = shared;
                  final Backend b = backend;
                  r.releaseVulkan =
                      () -> {
                        if (Thread.currentThread().getName().equals("PZ-Vulkan-direct-tiles"))
                          b.releaseShared(owned);
                        else executor.execute(() -> b.releaseShared(owned));
                      };
                } else {
                  r.color = copy(backend.color());
                  r.depth = copy(backend.depth16());
                  r.cpuRoundTrip = true;
                }
              } catch (Throwable e) {
                r.failure = e;
                if (r.shared != null) {
                  backend.releaseShared(r.shared);
                  r.shared = null;
                }
              } finally {
                r.ms = (System.nanoTime() - started) / 1e6;
              }
              return r;
            });
    return true;
  }

  private static ByteBuffer copy(ByteBuffer from) {
    ByteBuffer to = MemoryUtil.memAlloc(from.remaining());
    MemoryUtil.memCopy(MemoryUtil.memAddress(from), MemoryUtil.memAddress(to), from.remaining());
    return to;
  }

  /** Deadline limits render-thread waiting. A timed-out job stays owned until discarded. */
  Result await(long nanos) {
    if (pending == null) return null;
    try {
      Result r =
          nanos == 0
              ? (pending.isDone() ? pending.get() : null)
              : pending.get(Math.max(0, nanos), TimeUnit.NANOSECONDS);
      if (r != null) pending = null;
      return r;
    } catch (TimeoutException e) {
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    } catch (ExecutionException e) {
      pending = null;
      throw new IllegalStateException(e.getCause());
    }
  }

  void close(Runnable release) {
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
              release.run();
            }
          }
        });
    executor.shutdown();
  }
}
