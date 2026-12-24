// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.util.shaderc.Shaderc.shaderc_fragment_shader;

import java.nio.charset.StandardCharsets;
import java.util.IdentityHashMap;
import java.util.Map;

/**
 * Optional fragment variants over the unchanged native material/vertex ABI. Translation runs on the
 * existing WorldPrograms compiler, never a new worker. A compiled float candidate is not a native
 * D24 profile or activation proof.
 */
final class WorldD24FloatPrograms {
  static final int PROGRAM_LIMIT = 64, PROGRAM_BYTES = 512 * 1024, TOTAL_BYTES = 8 * 1024 * 1024;
  private static final int DIAGNOSTIC_CHARS = 256;
  private static final Object lock = new Object();
  private static final Map<NativeModelProgram, byte[]> variants = new IdentityHashMap<>();
  private static final Map<NativeModelProgram, String> failures = new IdentityHashMap<>();
  private static final ThreadLocal<Capture> compiling = new ThreadLocal<>();
  private static long generation;
  private static int bytes;
  private static boolean closed;

  private static final class Capture {
    final long generation;
    String source, failure;
    boolean seen, compiled;

    Capture(long generation) {
      this.generation = generation;
    }

    void reject(String reason) {
      source = null;
      if (failure == null) failure = reason;
    }
  }

  private WorldD24FloatPrograms() {}

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.retainD24FloatDestination");
  }

  /** Called immediately before the ordinary native translation begins. */
  static void begin() {
    if (!enabled()) return;
    synchronized (lock) {
      if (closed) return;
      Capture old = compiling.get();
      if (old != null) {
        old.reject("Nested D24 fragment compilation");
        return;
      }
      compiling.set(new Capture(generation));
    }
  }

  /** Receives the complete converted fragment, including the original alpha wrapper. */
  static void capture(String source) {
    if (!enabled()) return;
    Capture capture = compiling.get();
    if (capture == null || capture.compiled || capture.failure != null) return;
    if (capture.seen) {
      capture.reject("Multiple D24 fragment sources");
      return;
    }
    capture.seen = true;
    if (source == null || source.length() > PROGRAM_BYTES) {
      capture.reject("D24 float fragment source budget");
      return;
    }
    if (source.getBytes(StandardCharsets.UTF_8).length > PROGRAM_BYTES) {
      capture.reject("D24 float fragment source budget");
      return;
    }
    capture.source = source;
  }

  /** Base compilation has already succeeded; optional variant failure cannot reject it. */
  static void compiled(NativeModelProgram program) {
    if (!enabled()) return;
    Capture capture = compiling.get();
    if (capture == null || capture.compiled) return;
    capture.compiled = true;
    if (program == null) {
      capture.reject("D24 float base program absent");
      return;
    }
    String source = capture.source;
    capture.source = null;
    synchronized (lock) {
      if (closed
          || capture.generation != generation
          || variants.containsKey(program)
          || failures.containsKey(program)) return;
      if (capture.failure != null) {
        reject(program, capture.failure);
        return;
      }
      if (!capture.seen || source == null) {
        reject(program, "D24 float converted fragment unavailable");
        return;
      }
      if (variants.size() >= PROGRAM_LIMIT || bytes >= TOTAL_BYTES) {
        reject(program, "D24 float variant lifetime budget");
        return;
      }
    }
    try {
      // Preserve the original explicit finite F32 depth. No quantization
      // helper or packed code is introduced; native profile admission is separate.
      String wrapped = WorldD24Quantizer.wrapFloatFragment(source);
      if (wrapped.length() > PROGRAM_BYTES
          || wrapped.getBytes(StandardCharsets.UTF_8).length > PROGRAM_BYTES)
        throw new UnsupportedOperationException("D24 float wrapped fragment source budget");
      byte[] variant = NativeModelProgram.compileStage(wrapped, shaderc_fragment_shader);
      if (variant == null
          || variant.length == 0
          || variant.length > PROGRAM_BYTES
          || (variant.length & 3) != 0)
        throw new UnsupportedOperationException("D24 float fragment SPIR-V budget");
      synchronized (lock) {
        if (closed || capture.generation != generation) return;
        if (variants.containsKey(program) || failures.containsKey(program)) return;
        if (variants.size() >= PROGRAM_LIMIT || variant.length > TOTAL_BYTES - bytes) {
          reject(program, "D24 float variant lifetime budget");
          return;
        }
        variants.put(program, variant.clone());
        bytes += variant.length;
      }
    } catch (RuntimeException | LinkageError failure) {
      synchronized (lock) {
        if (!closed && capture.generation == generation) reject(program, diagnostic(failure));
      }
    }
  }

  static void end() {
    compiling.remove();
  }

  /** Must be checked before private-target ownership or any native draw is skipped. */
  static boolean eligible(NativeModelProgram program) {
    if (!enabled() || program == null) return false;
    synchronized (lock) {
      return !closed && variants.containsKey(program);
    }
  }

  static byte[] fragment(NativeModelProgram program) {
    if (!enabled()) throw new UnsupportedOperationException("D24 float fragment variants disabled");
    synchronized (lock) {
      byte[] variant = closed ? null : variants.get(program);
      if (variant == null)
        throw new UnsupportedOperationException(
            "D24 float fragment variant unavailable: " + failure(program));
      return variant.clone();
    }
  }

  static String failure(NativeModelProgram program) {
    synchronized (lock) {
      return failures.getOrDefault(
          program, closed ? "compiler closed" : "unsupported or not compiled");
    }
  }

  private static void reject(NativeModelProgram program, String reason) {
    if (variants.containsKey(program)
        || failures.containsKey(program)
        || failures.size() >= PROGRAM_LIMIT) return;
    failures.put(program, bounded(reason));
  }

  private static String diagnostic(Throwable failure) {
    return bounded(
        failure.getClass().getSimpleName() + ": " + String.valueOf(failure.getMessage()));
  }

  private static String bounded(String value) {
    String message = value == null ? "D24 float fragment rejected" : value;
    int end = Math.min(message.length(), DIAGNOSTIC_CHARS);
    return message.substring(0, end).replace('\r', ' ').replace('\n', ' ');
  }

  static void close() {
    synchronized (lock) {
      closed = true;
      generation++;
      variants.clear();
      failures.clear();
      bytes = 0;
    }
    compiling.remove();
  }
}
