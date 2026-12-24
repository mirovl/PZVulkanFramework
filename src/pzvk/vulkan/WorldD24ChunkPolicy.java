// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL45.*;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import org.lwjgl.system.MemoryStack;

/**
 * Startup opt-in for the exact stock resident chunk compositor only. Source digests name the
 * observed installed shaders; no file is opened here. Detached, binary-only, modified and unknown
 * programs keep their old route.
 */
final class WorldD24ChunkPolicy {
  // Original installed file bytes include CRLF. Attached GLSL is compared after
  // replacing CRLF with LF only; no whitespace/comment/source rewriting is accepted.
  static final String VERTEX_FILE_SHA256 =
      "2B0551C931422744C277DF0E3CA1BDC8E552D3D12F9E2C318900547FA5245596";
  static final String FRAGMENT_FILE_SHA256 =
      "188BD1465CEC758B3587B3704253147711F9C5E59DA05ECFC1B04D8B76D8B247";
  static final String VERTEX_SHA256 =
      "88dfcb3f8914d234639b74329e75e15f1c9a8ba991fd0d11624442437434b271";
  static final String FRAGMENT_SHA256 =
      "caf9b610db8ef90f7d46dc4a3312ea8c92e78988ad8732dff1f6a82d96b01cf0";
  private static final int SOURCE_LIMIT = 4096;

  /** Immutable evidence from the original operation, not later mutable GL state. */
  record Proof(WorldD24FloatProfile.DrawState state, int program) {}

  private WorldD24ChunkPolicy() {}

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.retainD24ChunkDestination")
        && WorldD24FloatProfile.enabled();
  }

  /** OFF returns before any GL query, source allocation or hashing work. */
  static Proof capture() {
    if (!enabled()) return null;
    try {
      var state = WorldD24FloatProfile.captureDrawState();
      if (state == null
          || !inertStencil()
          || glIsEnabled(GL_COLOR_LOGIC_OP)
          || glIsEnabled(GL_DITHER)) return null;
      int program = glGetInteger(GL_CURRENT_PROGRAM);
      if (program <= 0
          || !glIsProgram(program)
          || glGetProgrami(program, GL_LINK_STATUS) == 0
          || glGetProgrami(program, GL_ATTACHED_SHADERS) != 2) return null;
      try (var stack = MemoryStack.stackPush()) {
        var count = stack.mallocInt(1);
        var shaders = stack.mallocInt(2);
        glGetAttachedShaders(program, count, shaders);
        if (count.get(0) != 2) return null;
        boolean vertex = false, fragment = false;
        for (int i = 0; i < 2; i++) {
          int shader = shaders.get(i);
          if (shader <= 0 || !glIsShader(shader) || glGetShaderi(shader, GL_COMPILE_STATUS) == 0)
            return null;
          int type = glGetShaderi(shader, GL_SHADER_TYPE),
              length = glGetShaderi(shader, GL_SHADER_SOURCE_LENGTH);
          if (length < 1 || length > SOURCE_LIMIT) return null;
          String source = glGetShaderSource(shader);
          if (type == GL_VERTEX_SHADER) {
            if (vertex || !source(source, VERTEX_SHA256)) return null;
            vertex = true;
          } else if (type == GL_FRAGMENT_SHADER) {
            if (fragment || !source(source, FRAGMENT_SHA256)) return null;
            fragment = true;
          } else return null;
        }
        if (!vertex || !fragment) return null;
      }
      if (!uniform(program, "useTexture", 1)
          || !uniform(program, "DIFFUSE", 0)
          || !uniform(program, "DEPTH", 1)) return null;
      if (!stockSources()) return null;
      return new Proof(state, program);
    } catch (RuntimeException unavailable) {
      return null;
    }
  }

  static boolean current(Proof proof) {
    return enabled()
        && proof != null
        && proof.program() > 0
        && WorldD24FloatProfile.current(proof.state());
  }

  private static boolean source(String source, String expected) {
    if (source == null || source.length() > SOURCE_LIMIT) return false;
    byte[] bytes = source.replace("\r\n", "\n").getBytes(StandardCharsets.UTF_8);
    if (bytes.length > SOURCE_LIMIT) return false;
    try {
      return expected.equals(
          HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
    } catch (NoSuchAlgorithmException absent) {
      return false;
    }
  }

  private static boolean uniform(int program, String name, int expected) {
    int location = glGetUniformLocation(program, name);
    return location >= 0 && glGetUniformi(program, location) == expected;
  }

  /**
   * Metadata only for the original native bindings. Vulkan entry identity is a separate caller
   * contract; this does not discover arbitrary storage aliases.
   */
  private static boolean stockSources() {
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    try {
      glActiveTexture(GL_TEXTURE0);
      long color = sourceShape(GL_RGBA8);
      if (color == 0) return false;
      glActiveTexture(GL_TEXTURE1);
      return color == sourceShape(GL_DEPTH_COMPONENT16);
    } finally {
      glActiveTexture(active);
    }
  }

  /** A packed positive width/height pair, or zero for an unsupported source. */
  private static long sourceShape(int format) {
    int texture = glGetInteger(GL_TEXTURE_BINDING_2D);
    if (texture <= 0
        || !glIsTexture(texture)
        || glGetInteger(GL_SAMPLER_BINDING) != 0
        || glGetTextureParameteri(texture, GL_TEXTURE_TARGET) != GL_TEXTURE_2D
        || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT) != format
        || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_DEPTH) != 1
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL) != 0
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER) != GL_NEAREST
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER) != GL_NEAREST
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_COMPARE_MODE) != GL_NONE
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S) != GL_CLAMP_TO_EDGE
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T) != GL_CLAMP_TO_EDGE
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R) != GL_RED
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G) != GL_GREEN
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_B) != GL_BLUE
        || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_A) != GL_ALPHA) return 0;
    int width = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH);
    int height = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
    return width < 1 || height < 1 ? 0 : ((long) width << 32) | (height & 0xffffffffL);
  }

  private static boolean inertStencil() {
    if (!glIsEnabled(GL_STENCIL_TEST)) return true;
    for (int[] face :
        new int[][] {
          {
            GL_STENCIL_FUNC,
            GL_STENCIL_WRITEMASK,
            GL_STENCIL_FAIL,
            GL_STENCIL_PASS_DEPTH_FAIL,
            GL_STENCIL_PASS_DEPTH_PASS
          },
          {
            GL_STENCIL_BACK_FUNC,
            GL_STENCIL_BACK_WRITEMASK,
            GL_STENCIL_BACK_FAIL,
            GL_STENCIL_BACK_PASS_DEPTH_FAIL,
            GL_STENCIL_BACK_PASS_DEPTH_PASS
          }
        }) {
      if (glGetInteger(face[0]) != GL_ALWAYS) return false;
      if (glGetInteger(face[1]) != 0
          && (glGetInteger(face[2]) != GL_KEEP
              || glGetInteger(face[3]) != GL_KEEP
              || glGetInteger(face[4]) != GL_KEEP)) return false;
    }
    return true;
  }
}
