// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Persistent SPIR-V blob cache under ~/Zomboid/cache/PZVulkanFramework/spirv-vN. Keys are SHA-256
 * of cache-version + shaderc stage + GLSL source. Second launch skips shaderc.
 */
final class SpirvCache {
  /** Bump when EffectCompiler.wrap, NativeModelProgram.convert, or shaderc options change. */
  static final String VERSION = "2";

  private static final AtomicLong hits = new AtomicLong(),
      misses = new AtomicLong(),
      bytes = new AtomicLong();
  private static volatile Path root;

  private SpirvCache() {}

  static long hits() {
    return hits.get();
  }

  static long misses() {
    return misses.get();
  }

  static long bytes() {
    return bytes.get();
  }

  static Path root() {
    Path current = root;
    if (current != null) return current;
    synchronized (SpirvCache.class) {
      if (root == null) {
        root =
            Path.of(
                System.getProperty("user.home"),
                "Zomboid",
                "cache",
                "PZVulkanFramework",
                "spirv-v" + VERSION);
        try {
          Files.createDirectories(root);
        } catch (IOException e) {
          System.out.println("[PZVulkanFramework] SPIR-V cache dir unavailable: " + e.getMessage());
        }
      }
      return root;
    }
  }

  /** Compile once, reuse forever for identical GLSL. Failures never poison the disk. */
  static byte[] getOrCompile(String label, int kind, String source, Supplier<byte[]> compile) {
    if (source == null || source.isEmpty())
      throw new IllegalArgumentException("empty shader source");
    String digest = sha256(VERSION + "|" + kind + "|" + source);
    Path dir = root().resolve(digest.substring(0, 2));
    Path file = dir.resolve(digest + ".spv");
    try {
      if (Files.isRegularFile(file)) {
        byte[] cached = Files.readAllBytes(file);
        if (cached.length > 0 && cached.length <= 1024 * 1024) {
          hits.incrementAndGet();
          bytes.addAndGet(cached.length);
          return cached;
        }
      }
    } catch (IOException ignored) {
    }
    byte[] compiled = compile.get();
    if (compiled == null || compiled.length == 0 || compiled.length > 1024 * 1024)
      throw new IllegalArgumentException("SPIR-V size");
    misses.incrementAndGet();
    bytes.addAndGet(compiled.length);
    try {
      Files.createDirectories(dir);
      Path tmp = dir.resolve(digest + ".spv.tmp");
      Files.write(
          tmp,
          compiled,
          StandardOpenOption.CREATE,
          StandardOpenOption.TRUNCATE_EXISTING,
          StandardOpenOption.WRITE);
      try {
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
      }
    } catch (IOException e) {
      System.out.println("[PZVulkanFramework] SPIR-V cache write skipped (" + label + "): " + e);
    }
    return compiled;
  }

  private static String sha256(String text) {
    try {
      MessageDigest md = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
    } catch (Exception e) {
      throw new IllegalStateException(e);
    }
  }

  static String status() {
    return "spirv cache hits="
        + hits.get()
        + " misses="
        + misses.get()
        + " bytes="
        + bytes.get()
        + " root="
        + root();
  }
}
