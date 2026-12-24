// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL20.*;
import static pzvk.vulkan.CutawayProfileDiagnostics.Reason.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import org.lwjgl.system.MemoryStack;

/**
 * Exact stock B42 profile. A same-name shader modified by another mod must remain on its existing
 * path instead of receiving different Vulkan math.
 */
final class CircleStencilProfile {
  private static final String VERTEX =
      "5ff802888eb44f260909ee284e0719a9a5b2057181fee7b624d2b91f27c5d331";
  private static final String FRAGMENT =
      "6001d18fb36d67bf17077f4df5814a5f27a1fbf6afa28d33ca72384802c8db9c";

  private CircleStencilProfile() {}

  static String digest(String source) {
    if (source == null || source.isEmpty() || source.length() > 4096)
      throw new UnsupportedOperationException("CircleStencil source bounds");
    // Native ShaderUnit trims each input line and appends a platform newline.
    StringBuilder canonical = new StringBuilder();
    String[] lines = source.replace("\r\n", "\n").split("\n", -1);
    int end = lines.length;
    if (end > 0 && lines[end - 1].isEmpty()) end--;
    for (int i = 0; i < end; i++) canonical.append(lines[i].trim()).append('\n');
    try {
      return HexFormat.of()
          .formatHex(
              MessageDigest.getInstance("SHA-256")
                  .digest(canonical.toString().getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException error) {
      throw new IllegalStateException(error);
    }
  }

  static void requireStock(int program) {
    requireStock(program, "CircleStencil", VERTEX, FRAGMENT);
  }

  static void requireStock(int program, String expectedVertex, String expectedFragment) {
    requireStock(program, "CircleStencil", expectedVertex, expectedFragment);
  }

  static void requireStock(
      int program, String family, String expectedVertex, String expectedFragment) {
    var sample = CutawayProfileDiagnostics.begin(family);
    boolean accepted = false;
    try {
      sample.query();
      if (glGetProgrami(program, GL_LINK_STATUS) == 0)
        throw sample.reject(PROGRAM_LAYOUT, "program is not linked");
      sample.query();
      if (glGetProgrami(program, GL_ATTACHED_SHADERS) != 2)
        throw sample.reject(PROGRAM_LAYOUT, "expected exactly two attached shaders");
      boolean vertex = false, fragment = false;
      try (var stack = MemoryStack.stackPush()) {
        var count = stack.ints(0);
        var attached = stack.mallocInt(2);
        sample.query();
        glGetAttachedShaders(program, count, attached);
        if (count.get(0) != 2)
          throw sample.reject(ATTACHED_COUNT, "expected exactly two attached sources");
        for (int i = 0; i < 2; i++) {
          int shader = attached.get(i);
          sample.query();
          int type = glGetShaderi(shader, GL_SHADER_TYPE);
          sample.query();
          int length = glGetShaderi(shader, GL_SHADER_SOURCE_LENGTH);
          sample.query();
          if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0)
            throw sample.reject(COMPILE_STATUS, "attached shader is not compiled");
          if (length < 1 || length > 4097)
            throw sample.reject(SOURCE_BOUNDS, "compiled source length=" + length);
          if (type != GL_VERTEX_SHADER && type != GL_FRAGMENT_SHADER
              || type == GL_VERTEX_SHADER && vertex
              || type == GL_FRAGMENT_SHADER && fragment)
            throw sample.reject(STAGE_LAYOUT, "expected one vertex and one fragment source");
          // Reuse the length already queried above; the convenience one-argument
          // overload performs a second hidden GL_SHADER_SOURCE_LENGTH query.
          sample.query();
          String source = glGetShaderSource(shader, length);
          if (source == null || source.isEmpty() || source.length() > 4096)
            throw sample.reject(
                SOURCE_BOUNDS, "returned source is empty or exceeds 4096 characters");
          sample.source(source);
          String hash = digest(source),
              expected = type == GL_VERTEX_SHADER ? expectedVertex : expectedFragment;
          if (!hash.equals(expected))
            throw sample.reject(
                SOURCE_MISMATCH,
                (type == GL_VERTEX_SHADER ? "vertex" : "fragment")
                    + " expected="
                    + expected
                    + " actual="
                    + hash);
          if (type == GL_VERTEX_SHADER) vertex = true;
          else fragment = true;
        }
      }
      if (!vertex || !fragment)
        throw sample.reject(STAGE_LAYOUT, "missing vertex or fragment source");
      accepted = true;
    } finally {
      sample.finish(accepted);
    }
  }
}
