// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL45.*;
import static org.lwjgl.vulkan.VK10.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.LinkedHashSet;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.vulkan.*;

/**
 * An explicitly enabled, same-context operational profile, never a D24-format guess. Only this
 * observed driver and a successful private allocation-kind probe qualify. The probe never reads or
 * changes a pixel in the supplied native destination.
 */
final class WorldD24FloatProfile implements AutoCloseable {
  record Identity(
      Object capabilities,
      long context,
      long device,
      long queue,
      int family,
      String vendor,
      String renderer,
      String version,
      String glsl) {
    boolean same(Identity other) {
      return other != null && capabilities == other.capabilities && equals(other);
    }
  }

  record Key(Identity identity, boolean immutable) {
    boolean same(Key other) {
      return other != null
          && immutable == other.immutable
          && identity != null
          && identity.same(other.identity);
    }
  }

  private static final String VS =
      "#version 330\n"
          + "void main(){vec2"
          + " p=vec2((gl_VertexID<<1)&2,gl_VertexID&2);gl_Position=vec4(p*2.0-1.0,0,1);}";
  private static final String FS =
      "#version 330\n"
          + "uniform uint inputBits;layout(location=0)out uvec4 color;void main(){uint"
          + " b=inputBits;color=uvec4(b&255u,(b>>8u)&255u,(b>>16u)&255u,b>>24u);gl_FragDepth=uintBitsToFloat(b);}";
  private static final int SENTINEL = 0xeeeeeeee, SEED_STENCIL = 37, PASS_STENCIL = 93;
  private static final int[] FUNCTIONS = {
    GL_LESS, GL_EQUAL, GL_LEQUAL, GL_GREATER, GL_GEQUAL, GL_NOTEQUAL, GL_ALWAYS, GL_NEVER
  };
  private final ModelInterop host;
  private final Boolean[] results = new Boolean[2];
  private Identity identity;
  private WorldRetainedTarget.Snapshot admitted;
  private Key admittedKey;
  private boolean closed, featuresChecked, features;
  private int maxWidth, maxHeight;
  int attempts, probes;
  String failure = "not probed";

  WorldD24FloatProfile(ModelInterop host) {
    this.host = host;
  }

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.retainD24FloatDestination");
  }

  static boolean candidate(WorldRetainedTarget.Snapshot snapshot) {
    return snapshot != null
        && snapshot.eligible(true)
        && snapshot.depth().format() == GL_DEPTH24_STENCIL8
        && snapshot.color().type() == GL_TEXTURE
        && snapshot.depth().type() == GL_TEXTURE
        && snapshot.depth().equals(snapshot.stencilAttachment());
  }

  static boolean knownDriver(String vendor, String renderer, String version, String shading) {
    return "ATI Technologies Inc.".equals(vendor)
        && "AMD Radeon RX 7900 XTX".equals(renderer)
        && "4.6.0 Compatibility Profile Context 26.8.1.260810".equals(version)
        && "4.60".equals(shading);
  }

  int attempts() {
    return attempts;
  }

  int probes() {
    return probes;
  }

  private boolean owner(WorldRetainedTarget.Snapshot snapshot) {
    if (closed
        || host == null
        || host.device == null
        || host.physical == null
        || host.queue == null
        || host.owner != Thread.currentThread()
        || snapshot == null
        || snapshot.device() != host.device.address()
        || snapshot.queue() != host.queue.address()
        || snapshot.family() != host.family) return false;
    try {
      return GL.getCapabilities() == snapshot.capabilities()
          && GLFW.glfwGetCurrentContext() == snapshot.context();
    } catch (RuntimeException absent) {
      return false;
    }
  }

  /** OFF is a true no-query branch. A transient unsafe scope does not spend a probe. */
  synchronized boolean eligible(WorldRetainedTarget.Snapshot snapshot) {
    if (!enabled() || !candidate(snapshot) || !owner(snapshot)) return false;
    try {
      var caps = GL.getCapabilities();
      if (!caps.OpenGL45
          || (glGetInteger(GL_CONTEXT_PROFILE_MASK) & GL_CONTEXT_COMPATIBILITY_PROFILE_BIT) == 0)
        return false;
      Identity current = identity;
      if (current == null) {
        current =
            new Identity(
                caps,
                snapshot.context(),
                host.device.address(),
                host.queue.address(),
                host.family,
                glGetString(GL_VENDOR),
                glGetString(GL_RENDERER),
                glGetString(GL_VERSION),
                glGetString(GL_SHADING_LANGUAGE_VERSION));
        if (!knownDriver(current.vendor(), current.renderer(), current.version(), current.glsl()))
          return false;
        identity = current;
      }
      if (!current.same(
          new Identity(
              caps,
              snapshot.context(),
              host.device.address(),
              host.queue.address(),
              host.family,
              current.vendor(),
              current.renderer(),
              current.version(),
              current.glsl()))) return false;
      if (!snapshot.matchesCurrent(host) || !featureSupport(snapshot.width(), snapshot.height()))
        return false;
      int kind = storage(snapshot.depth().id());
      if (kind < 0 || storage(snapshot.color().id()) < 0) return false;
      if (results[kind] == null) {
        if (!safeScope()) return false;
        if (attempts >= 2) return false;
        attempts++;
        boolean passed;
        try {
          passed = probe(kind != 0);
        } catch (RuntimeException rejected) {
          failure = shortMessage(rejected);
          passed = false;
        }
        results[kind] = passed;
        if (passed) {
          probes++;
          failure = "";
        }
      }
      if (!Boolean.TRUE.equals(results[kind])
          || !enabled()
          || closed
          || !snapshot.matchesCurrent(host)) return false;
      admitted = snapshot;
      admittedKey = new Key(current, kind != 0);
      return true;
    } catch (RuntimeException unsupported) {
      failure = shortMessage(unsupported);
      return false;
    }
  }

  /**
   * Cached cleanup policy, independent of the flag. The bridge also checks
   * snapshot.matchesCurrent(host) before exporting its retained destination.
   */
  synchronized boolean matches(WorldRetainedTarget.Snapshot snapshot) {
    return candidate(snapshot)
        && owner(snapshot)
        && admitted != null
        && snapshot.same(admitted)
        && admittedKey != null
        && identity != null
        && admittedKey.identity().same(identity)
        && Boolean.TRUE.equals(results[admittedKey.immutable() ? 1 : 0]);
  }

  private boolean featureSupport(int width, int height) {
    if (!featuresChecked) {
      featuresChecked = true;
      if (!GL.getCapabilities().GL_ARB_shader_stencil_export) return false;
      try (var stack = MemoryStack.stackPush()) {
        var format = VkFormatProperties.calloc(stack);
        vkGetPhysicalDeviceFormatProperties(host.physical, VK_FORMAT_D32_SFLOAT_S8_UINT, format);
        int needed = VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT | 0x4000 | 0x8000;
        if ((format.optimalTilingFeatures() & needed) != needed) return false;
        var image = VkImageFormatProperties.calloc(stack);
        int usage =
            VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT
                | VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        if (vkGetPhysicalDeviceImageFormatProperties(
                    host.physical,
                    VK_FORMAT_D32_SFLOAT_S8_UINT,
                    VK_IMAGE_TYPE_2D,
                    VK_IMAGE_TILING_OPTIMAL,
                    usage,
                    0,
                    image)
                != VK_SUCCESS
            || image.maxExtent().depth() < 1
            || image.maxMipLevels() < 1
            || image.maxArrayLayers() < 1
            || (image.sampleCounts() & VK_SAMPLE_COUNT_1_BIT) == 0) return false;
        maxWidth = image.maxExtent().width();
        maxHeight = image.maxExtent().height();
        features = true;
      }
    }
    return features
        && SharedModelTarget.allocationExtent(width) <= maxWidth
        && SharedModelTarget.allocationExtent(height) <= maxHeight;
  }

  /** -1 rejects every target/storage other than one allocated 2D image. */
  private static int storage(int texture) {
    if (texture <= 0
        || !glIsTexture(texture)
        || glGetTextureParameteri(texture, GL_TEXTURE_TARGET) != GL_TEXTURE_2D
        || glGetTextureParameteri(texture, GL_TEXTURE_BASE_LEVEL) != 0) return -1;
    boolean immutable = glGetTextureParameteri(texture, GL_TEXTURE_IMMUTABLE_FORMAT) != 0;
    if (immutable) {
      if (glGetTextureParameteri(texture, GL_TEXTURE_IMMUTABLE_LEVELS) != 1
          || glGetTextureParameteri(texture, GL_TEXTURE_VIEW_MIN_LEVEL) != 0
          || glGetTextureParameteri(texture, GL_TEXTURE_VIEW_NUM_LEVELS) != 1
          || glGetTextureParameteri(texture, GL_TEXTURE_VIEW_MIN_LAYER) != 0
          || glGetTextureParameteri(texture, GL_TEXTURE_VIEW_NUM_LAYERS) != 1) return -1;
    } else {
      int last = 31 - Integer.numberOfLeadingZeros(glGetInteger(GL_MAX_TEXTURE_SIZE));
      for (int level = 1; level <= last; level++)
        if (glGetTextureLevelParameteri(texture, level, GL_TEXTURE_WIDTH) != 0) return -1;
    }
    return immutable ? 1 : 0;
  }

  /**
   * Immutable admission evidence captured with the original draw, not later global state which may
   * already belong to another queued operation.
   */
  record DrawState(Object capabilities, long context) {}

  static DrawState captureDrawState() {
    if (!enabled()) return null;
    try {
      var caps = GL.getCapabilities();
      if (!caps.OpenGL45
          || (glGetInteger(GL_CONTEXT_PROFILE_MASK) & GL_CONTEXT_COMPATIBILITY_PROFILE_BIT) == 0
          || !safeScope()) return null;
      if (glGetInteger(GL_CLIP_ORIGIN) != GL_LOWER_LEFT
          || glGetInteger(GL_CLIP_DEPTH_MODE) != GL_NEGATIVE_ONE_TO_ONE) return null;
      for (int cap :
          new int[] {
            GL_DEPTH_CLAMP,
            GL_POLYGON_STIPPLE,
            GL_POLYGON_SMOOTH,
            GL_POLYGON_OFFSET_FILL,
            GL_SAMPLE_ALPHA_TO_COVERAGE,
            GL_SAMPLE_ALPHA_TO_ONE,
            GL_SAMPLE_COVERAGE,
            GL_SAMPLE_MASK,
            GL_FRAMEBUFFER_SRGB
          }) if (glIsEnabled(cap)) return null;
      for (int i = 0, n = glGetInteger(GL_MAX_CLIP_DISTANCES); i < n; i++)
        if (glIsEnabled(GL_CLIP_DISTANCE0 + i)) return null;
      if (caps.GL_EXT_depth_bounds_test && glIsEnabled(0x8890)) return null;
      try (var stack = MemoryStack.stackPush()) {
        var modes = stack.mallocInt(2);
        glGetIntegerv(GL_POLYGON_MODE, modes);
        if (modes.get(0) != GL_FILL || modes.get(1) != GL_FILL) return null;
        var range = stack.mallocDouble(2);
        glGetDoublev(GL_DEPTH_RANGE, range);
        if (range.get(0) != 0 || range.get(1) != 1) return null;
      }
      long context = GLFW.glfwGetCurrentContext();
      return context == 0 ? null : new DrawState(caps, context);
    } catch (RuntimeException unsupported) {
      return null;
    }
  }

  static boolean current(DrawState state) {
    if (state == null) return false;
    try {
      return state.capabilities() == GL.getCapabilities()
          && state.context() != 0
          && state.context() == GLFW.glfwGetCurrentContext();
    } catch (RuntimeException absent) {
      return false;
    }
  }

  private static boolean safeScope() {
    if (WorldRetention.conditionalBlocked()
        || glGetInteger(GL_RENDER_MODE) != GL_RENDER
        || glIsEnabled(GL_RASTERIZER_DISCARD)
        || glGetBoolean(GL_TRANSFORM_FEEDBACK_ACTIVE)
        || glGetInteger(GL_ATTRIB_STACK_DEPTH) >= glGetInteger(GL_MAX_ATTRIB_STACK_DEPTH)
        || glGetInteger(GL_CLIENT_ATTRIB_STACK_DEPTH)
            >= glGetInteger(GL_MAX_CLIENT_ATTRIB_STACK_DEPTH)) return false;
    for (int target :
        new int[] {
          GL_SAMPLES_PASSED,
          GL_ANY_SAMPLES_PASSED,
          GL_ANY_SAMPLES_PASSED_CONSERVATIVE,
          GL_PRIMITIVES_GENERATED,
          GL_TRANSFORM_FEEDBACK_PRIMITIVES_WRITTEN,
          GL_TIME_ELAPSED
        }) if (glGetQueryi(target, GL_CURRENT_QUERY) != 0) return false;
    if (GL.getCapabilities().GL_ARB_pipeline_statistics_query)
      for (int target :
          new int[] {
            0x82ee, 0x82ef, 0x82f0, 0x82f1, 0x82f2, 0x82f3, 0x82f4, 0x82f5, 0x82f6, 0x82f7, 0x887f
          }) if (glGetQueryi(target, GL_CURRENT_QUERY) != 0) return false;
    return true;
  }

  private static String shortMessage(RuntimeException error) {
    String message = error.getClass().getSimpleName() + ": " + error.getMessage();
    return message
        .substring(0, Math.min(160, message.length()))
        .replace('\n', ' ')
        .replace('\r', ' ');
  }

  private static void require(boolean condition, String message) {
    if (!condition) throw new IllegalArgumentException(message);
  }

  private record Pixel(int depth, int stencil, int color) {}

  private static int shader(int type, String source) {
    int shader = glCreateShader(type);
    require(shader > 0, "D24 float profile shader allocation");
    glShaderSource(shader, source);
    glCompileShader(shader);
    if (glGetShaderi(shader, GL_COMPILE_STATUS) == 0) {
      glDeleteShader(shader);
      throw new IllegalArgumentException("D24 float profile shader compile");
    }
    return shader;
  }

  private static int program() {
    int vertex = 0, fragment = 0, program = 0;
    try {
      vertex = shader(GL_VERTEX_SHADER, VS);
      fragment = shader(GL_FRAGMENT_SHADER, FS);
      program = glCreateProgram();
      require(program > 0, "D24 float profile program allocation");
      glAttachShader(program, vertex);
      glAttachShader(program, fragment);
      glLinkProgram(program);
      require(glGetProgrami(program, GL_LINK_STATUS) != 0, "D24 float profile shader link");
      return program;
    } catch (RuntimeException failure) {
      if (program != 0) glDeleteProgram(program);
      throw failure;
    } finally {
      if (vertex != 0) glDeleteShader(vertex);
      if (fragment != 0) glDeleteShader(fragment);
    }
  }

  private static int texture(int format, boolean immutable) {
    int texture = glGenTextures();
    require(texture > 0, "D24 float profile texture allocation");
    glBindTexture(GL_TEXTURE_2D, texture);
    try {
      if (immutable) glTexStorage2D(GL_TEXTURE_2D, 1, format, 1, 1);
      else
        glTexImage2D(
            GL_TEXTURE_2D,
            0,
            format,
            1,
            1,
            0,
            format == GL_RGBA8UI ? GL_RGBA_INTEGER : GL_DEPTH_STENCIL,
            format == GL_RGBA8UI ? GL_UNSIGNED_BYTE : GL_UNSIGNED_INT_24_8,
            (ByteBuffer) null);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
      glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAX_LEVEL, 0);
      require(
          (glGetTextureParameteri(texture, GL_TEXTURE_IMMUTABLE_FORMAT) != 0) == immutable,
          "D24 float profile allocation kind");
      return texture;
    } catch (RuntimeException failure) {
      glDeleteTextures(texture);
      throw failure;
    }
  }

  private static void resetWitness() {
    glStencilMask(255);
    try (var stack = MemoryStack.stackPush()) {
      glClearBufferuiv(GL_COLOR, 0, stack.ints(238, 238, 238, 238));
      glClearBufferiv(GL_STENCIL, 0, stack.ints(SEED_STENCIL));
    }
  }

  private static Pixel read(ByteBuffer out) {
    out.clear();
    glReadPixels(0, 0, 1, 1, GL_DEPTH_COMPONENT, GL_FLOAT, out);
    int depth = out.getInt(0);
    out.clear();
    glReadPixels(0, 0, 1, 1, GL_STENCIL_INDEX, GL_UNSIGNED_BYTE, out);
    int stencil = out.get(0) & 255;
    out.clear();
    glReadPixels(0, 0, 1, 1, GL_RGBA_INTEGER, GL_UNSIGNED_BYTE, out);
    int color =
        (out.get(0) & 255)
            | ((out.get(1) & 255) << 8)
            | ((out.get(2) & 255) << 16)
            | ((out.get(3) & 255) << 24);
    return new Pixel(depth, stencil, color);
  }

  private static void draw(int location, int bits) {
    glUniform1ui(location, bits);
    glDrawArrays(GL_TRIANGLES, 0, 3);
  }

  private static boolean subnormal(int bits) {
    return (bits & 0x7fffffff) > 0 && (bits & 0x7fffffff) < 0x800000;
  }

  private static int normalized(int bits) {
    return (bits & 0x7fffffff) == 0 ? 0 : bits;
  }

  private static void add(LinkedHashSet<Integer> set, float value) {
    if (Float.isFinite(value) && value >= 0 && value <= 1) set.add(Float.floatToRawIntBits(value));
  }

  private static int[] neighbors(float value) {
    var set = new LinkedHashSet<Integer>();
    add(set, Math.nextDown(value));
    add(set, value);
    add(set, Math.nextUp(value));
    return set.stream().mapToInt(Integer::intValue).toArray();
  }

  private static boolean compare(int function, float incoming, float stored) {
    return switch (function) {
      case GL_LESS -> incoming < stored;
      case GL_EQUAL -> incoming == stored;
      case GL_LEQUAL -> incoming <= stored;
      case GL_GREATER -> incoming > stored;
      case GL_GEQUAL -> incoming >= stored;
      case GL_NOTEQUAL -> incoming != stored;
      case GL_ALWAYS -> true;
      case GL_NEVER -> false;
      default -> throw new IllegalArgumentException("D24 float profile comparison");
    };
  }

  private static final class Saved implements AutoCloseable {
    final int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),
        read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
    final int program = glGetInteger(GL_CURRENT_PROGRAM),
        vao = glGetInteger(GL_VERTEX_ARRAY_BINDING);
    final int active = glGetInteger(GL_ACTIVE_TEXTURE),
        pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING),
        unpack = glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING);
    final int clipOrigin = glGetInteger(GL_CLIP_ORIGIN),
        clipDepth = glGetInteger(GL_CLIP_DEPTH_MODE);
    final boolean boundsAvailable = GL.getCapabilities().GL_EXT_depth_bounds_test;
    final boolean depthBounds = boundsAvailable && glIsEnabled(0x8890);
    final int texture, sampler;
    boolean server, client;

    Saved() {
      int textureValue, samplerValue;
      glActiveTexture(GL_TEXTURE0);
      try {
        textureValue = glGetInteger(GL_TEXTURE_BINDING_2D);
        samplerValue = glGetInteger(GL_SAMPLER_BINDING);
      } finally {
        glActiveTexture(active);
      }
      texture = textureValue;
      sampler = samplerValue;
    }

    void push() {
      int before = glGetInteger(GL_ATTRIB_STACK_DEPTH);
      glPushAttrib(GL_ALL_ATTRIB_BITS);
      server = glGetInteger(GL_ATTRIB_STACK_DEPTH) == before + 1;
      require(server, "D24 profile server state stack");
      before = glGetInteger(GL_CLIENT_ATTRIB_STACK_DEPTH);
      glPushClientAttrib(GL_CLIENT_PIXEL_STORE_BIT);
      client = glGetInteger(GL_CLIENT_ATTRIB_STACK_DEPTH) == before + 1;
      require(client, "D24 profile client state stack");
    }

    public void close() {
      // Read/draw selectors saved by legacy attributes belong to these
      // original FBOs, never to a deleted private probe framebuffer.
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      if (client) {
        glPopClientAttrib();
        client = false;
      }
      if (server) {
        glPopAttrib();
        server = false;
      }
      glClipControl(clipOrigin, clipDepth);
      if (boundsAvailable) {
        if (depthBounds) glEnable(0x8890);
        else glDisable(0x8890);
      }
      glUseProgram(program);
      glBindVertexArray(vao);
      glActiveTexture(GL_TEXTURE0);
      glBindTexture(GL_TEXTURE_2D, texture);
      glBindSampler(0, sampler);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
      glBindBuffer(GL_PIXEL_UNPACK_BUFFER, unpack);
      glActiveTexture(active);
    }
  }

  private static void probeState() {
    glActiveTexture(GL_TEXTURE0);
    glBindSampler(0, 0);
    glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
    glBindBuffer(GL_PIXEL_UNPACK_BUFFER, 0);
    for (int name : new int[] {GL_PACK_ALIGNMENT, GL_UNPACK_ALIGNMENT}) glPixelStorei(name, 1);
    for (int name :
        new int[] {
          GL_PACK_ROW_LENGTH,
          GL_PACK_IMAGE_HEIGHT,
          GL_PACK_SKIP_PIXELS,
          GL_PACK_SKIP_ROWS,
          GL_PACK_SKIP_IMAGES,
          GL_PACK_SWAP_BYTES,
          GL_PACK_LSB_FIRST,
          GL_UNPACK_ROW_LENGTH,
          GL_UNPACK_IMAGE_HEIGHT,
          GL_UNPACK_SKIP_PIXELS,
          GL_UNPACK_SKIP_ROWS,
          GL_UNPACK_SKIP_IMAGES,
          GL_UNPACK_SWAP_BYTES,
          GL_UNPACK_LSB_FIRST
        }) glPixelStorei(name, 0);
    glPixelTransferf(GL_DEPTH_SCALE, 1);
    glPixelTransferf(GL_DEPTH_BIAS, 0);
    glPixelTransferi(GL_MAP_STENCIL, GL_FALSE);
    glPixelTransferi(GL_MAP_COLOR, GL_FALSE);
    glPixelTransferi(GL_INDEX_SHIFT, 0);
    glPixelTransferi(GL_INDEX_OFFSET, 0);
    for (int cap :
        new int[] {
          GL_BLEND,
          GL_SCISSOR_TEST,
          GL_ALPHA_TEST,
          GL_CULL_FACE,
          GL_FRAMEBUFFER_SRGB,
          GL_POLYGON_OFFSET_FILL,
          GL_COLOR_LOGIC_OP,
          GL_DITHER,
          GL_DEPTH_CLAMP,
          GL_RASTERIZER_DISCARD,
          GL_POLYGON_STIPPLE,
          GL_POLYGON_SMOOTH,
          GL_SAMPLE_ALPHA_TO_COVERAGE,
          GL_SAMPLE_ALPHA_TO_ONE,
          GL_SAMPLE_COVERAGE,
          GL_SAMPLE_MASK
        }) glDisable(cap);
    if (GL.getCapabilities().GL_EXT_depth_bounds_test) glDisable(0x8890);
    glClipControl(GL_LOWER_LEFT, GL_NEGATIVE_ONE_TO_ONE);
    for (int i = 0, n = glGetInteger(GL_MAX_CLIP_DISTANCES); i < n; i++)
      glDisable(GL_CLIP_DISTANCE0 + i);
    glColorMask(true, true, true, true);
    glDepthRange(0, 1);
    glViewport(0, 0, 1, 1);
    glPolygonMode(GL_FRONT_AND_BACK, GL_FILL);
    glEnable(GL_DEPTH_TEST);
    glDisable(GL_STENCIL_TEST);
  }

  private boolean probe(boolean immutable) {
    WorldRetention.enterInternal();
    Saved saved = null;
    int framebuffer = 0, color = 0, depth = 0, program = 0, vao = 0;
    ByteBuffer bytes = null;
    try {
      saved = new Saved();
      saved.push();
      probeState();
      color = texture(GL_RGBA8UI, immutable);
      depth = texture(GL_DEPTH24_STENCIL8, immutable);
      framebuffer = glGenFramebuffers();
      require(framebuffer > 0, "D24 float profile framebuffer allocation");
      glBindFramebuffer(GL_FRAMEBUFFER, framebuffer);
      glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color, 0);
      glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT, GL_TEXTURE_2D, depth, 0);
      glDrawBuffer(GL_COLOR_ATTACHMENT0);
      glReadBuffer(GL_COLOR_ATTACHMENT0);
      require(
          glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE,
          "D24 float profile target incomplete");
      require(
          glGetFramebufferAttachmentParameteri(
                      GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_DEPTH_SIZE)
                  == 24
              && glGetFramebufferAttachmentParameteri(
                      GL_FRAMEBUFFER, GL_STENCIL_ATTACHMENT, GL_FRAMEBUFFER_ATTACHMENT_STENCIL_SIZE)
                  == 8,
          "D24 float profile native format");
      program = program();
      vao = glGenVertexArrays();
      require(vao > 0, "D24 float profile VAO allocation");
      glUseProgram(program);
      glBindVertexArray(vao);
      int location = glGetUniformLocation(program, "inputBits");
      require(location >= 0, "D24 float profile input uniform");
      bytes = MemoryUtil.memAlloc(4).order(ByteOrder.nativeOrder());
      var seeds = new LinkedHashSet<Integer>();
      for (float value :
          new float[] {0, .0625f, .125f, .25f, .375f, .5f, .75f, 1, Float.MIN_NORMAL})
        for (int bits : neighbors(value)) seeds.add(bits);
      seeds.add(0x80000000);
      seeds.add(2);
      var inputs = new LinkedHashSet<Integer>(seeds);
      for (int bits : seeds)
        for (int incoming : neighbors(Float.intBitsToFloat(bits))) inputs.add(incoming);
      require(seeds.size() <= 32 && inputs.size() <= 96, "D24 float profile finite probe budget");
      var delivered = new java.util.HashMap<Integer, Integer>();
      for (int bits : inputs) {
        glDisable(GL_STENCIL_TEST);
        glDepthFunc(GL_ALWAYS);
        glDepthMask(true);
        resetWitness();
        draw(location, bits);
        Pixel pixel = read(bytes);
        require(
            pixel.color() == bits && pixel.stencil() == SEED_STENCIL,
            "D24 float profile input/stencil delivery");
        if (subnormal(bits))
          require(
              normalized(pixel.depth()) == 0, "D24 float profile requires observed subnormal FTZ");
        else
          require(
              normalized(pixel.depth()) == normalized(bits),
              "D24 target does not preserve native normal F32 writes");
        delivered.put(bits, normalized(pixel.depth()));
      }
      for (int seed : seeds) {
        glDisable(GL_STENCIL_TEST);
        glDepthFunc(GL_ALWAYS);
        glDepthMask(true);
        resetWitness();
        draw(location, seed);
        Pixel initial = read(bytes);
        require(
            normalized(initial.depth()) == delivered.get(seed),
            "D24 float profile unstable native seed");
        glEnable(GL_STENCIL_TEST);
        glDepthMask(false);
        for (int incoming : neighbors(Float.intBitsToFloat(seed)))
          for (int function : FUNCTIONS) {
            resetWitness();
            glStencilFunc(GL_ALWAYS, PASS_STENCIL, 255);
            glStencilOp(GL_ZERO, GL_INCR, GL_REPLACE);
            glDepthFunc(function);
            draw(location, incoming);
            Pixel pixel = read(bytes);
            boolean pass =
                compare(
                    function,
                    Float.intBitsToFloat(delivered.get(incoming)),
                    Float.intBitsToFloat(delivered.get(seed)));
            require(
                normalized(pixel.depth()) == delivered.get(seed)
                    && pixel.stencil() == (pass ? PASS_STENCIL : SEED_STENCIL + 1)
                    && pixel.color() == (pass ? incoming : SENTINEL),
                "D24 native comparisons do not match delivered F32 semantics");
          }
        resetWitness();
        glStencilFunc(GL_NEVER, PASS_STENCIL, 255);
        glStencilOp(GL_ZERO, GL_INCR, GL_REPLACE);
        glDepthFunc(GL_ALWAYS);
        draw(location, seed);
        Pixel failed = read(bytes);
        require(
            failed.color() == SENTINEL
                && failed.stencil() == 0
                && normalized(failed.depth()) == delivered.get(seed),
            "D24 float profile stencil failure");
      }
      return true;
    } finally {
      try {
        if (program != 0) glDeleteProgram(program);
        if (vao != 0) glDeleteVertexArrays(vao);
        if (framebuffer != 0) glDeleteFramebuffers(framebuffer);
        if (color != 0) glDeleteTextures(color);
        if (depth != 0) glDeleteTextures(depth);
        if (bytes != null) MemoryUtil.memFree(bytes);
      } finally {
        try {
          if (saved != null) saved.close();
        } finally {
          WorldRetention.exitInternal();
        }
      }
    }
  }

  public synchronized void close() {
    closed = true;
    admitted = null;
    admittedKey = null;
    identity = null;
    results[0] = results[1] = null;
  }
}
