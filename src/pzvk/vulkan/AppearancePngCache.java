// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.*;

/**
 * Bounded immutable CPU source cache. File revision, size policy and filtering are part of
 * identity.
 */
final class AppearancePngCache {
  record Key(
      Path path,
      int limit,
      boolean linear,
      long size,
      java.nio.file.attribute.FileTime modified,
      Object fileKey) {}

  static final long BUDGET = 64L * 1024 * 1024;
  private static final LinkedHashMap<Key, ItemPng.Prepared> cache =
      new LinkedHashMap<>(64, .75f, true);
  private static long bytes, sequence, hits, decodes, evictions;

  static synchronized ItemPng.Prepared get(Path path, int limit, boolean linear) throws Exception {
    var a = Files.readAttributes(path, BasicFileAttributes.class);
    Key key = new Key(path, limit, linear, a.size(), a.lastModifiedTime(), a.fileKey());
    var found = cache.get(key);
    if (found != null) {
      hits++;
      return found;
    }
    var prepared =
        ItemPng.source(
            new Ref(Kind.TEXTURE, "appearance-png-" + (++sequence), 1), path, limit, linear);
    long need = prepared.texture().bytes();
    if (need > BUDGET) throw new IllegalArgumentException("Appearance PNG cache asset budget");
    while (bytes + need > BUDGET || cache.size() >= 256) {
      var it = cache.entrySet().iterator();
      var old = it.next();
      bytes -= old.getValue().texture().bytes();
      it.remove();
      evictions++;
    }
    cache.put(key, prepared);
    bytes += need;
    decodes++;
    return prepared;
  }

  static synchronized String stats() {
    return "pngHits="
        + hits
        + " pngDecodes="
        + decodes
        + " pngEntries="
        + cache.size()
        + " pngBytes="
        + bytes
        + " pngEvictions="
        + evictions;
  }

  static synchronized void clear() {
    cache.clear();
    bytes = 0;
  }
}
