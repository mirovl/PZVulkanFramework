// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.*;

/**
 * Exact-key tile result cache. Prefers GPU-shared results; CPU readbacks remain the portable
 * fallback.
 */
final class DirectTileCache implements AutoCloseable {
  private final LinkedHashMap<TileContentKey, DirectTileWorker.Result> ready =
      new LinkedHashMap<>(16, .75f, true);
  private long bytes;
  private static final long MAX_BYTES = 96L * 1024 * 1024;
  private static final int MAX_ENTRIES = 16;

  DirectTileWorker.Result get(TileContentKey key) {
    return ready.get(key);
  }

  void put(TileContentKey key, DirectTileWorker.Result r) {
    var old = ready.remove(key);
    if (old != null) {
      bytes -= size(old);
      old.close();
    }
    ready.put(key, r);
    bytes += size(r);
    var it = ready.entrySet().iterator();
    while (bytes > MAX_BYTES || ready.size() > MAX_ENTRIES) {
      var value = it.next().getValue();
      bytes -= size(value);
      value.close();
      it.remove();
    }
  }

  private long size(DirectTileWorker.Result r) {
    if (r.shared != null) return r.shared.size;
    return (long) (r.color == null ? 0 : r.color.remaining())
        + (r.depth == null ? 0 : r.depth.remaining());
  }

  int size() {
    return ready.size();
  }

  public void close() {
    for (var r : ready.values()) r.close();
    ready.clear();
    bytes = 0;
  }
}
