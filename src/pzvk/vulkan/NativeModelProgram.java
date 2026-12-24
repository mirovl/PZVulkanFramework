// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.util.shaderc.Shaderc.*;

import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;

/**
 * Converts the installed game's linked model shader, retaining its material equations. Game shader
 * sources are read from the current program, never bundled with this mod.
 */
final class NativeModelProgram {
  record Uniform(String type, String name, int count, int offset, int stride) {}

  final byte[] vertex, fragment;
  final List<Uniform> uniforms;
  final List<String> samplers;
  final List<String> samplerTypes;
  final boolean instanced;

  private NativeModelProgram(
      byte[] v,
      byte[] f,
      List<Uniform> u,
      List<String> samplers,
      List<String> types,
      boolean instanced) {
    vertex = v;
    fragment = f;
    uniforms = u;
    this.samplers = samplers;
    samplerTypes = types;
    this.instanced = instanced;
  }

  private static final Map<Integer, CompletableFuture<NativeModelProgram>> jobs = new HashMap<>();
  private static final ExecutorService compiler =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread t = new Thread(r, "PZ native shader translator");
            t.setDaemon(true);
            return t;
          });
  private static final Pattern UNIFORM =
      Pattern.compile(
          "(?m)^\\s*uniform\\s+(\\w+)\\s+(\\w+)\\s*(?:\\[\\s*(\\d+)\\s*\\])?\\s*(?:=[^;]*)?;");
  private static final Pattern INTERFACE =
      Pattern.compile(
          "(?m)^\\s*(?:layout\\s*\\([^;\\n"
              + "]*\\)\\s*)?(varying|in|out|attribute)\\s+(\\w+)\\s+(\\w+)\\s*;");

  static NativeModelProgram get(int program) {
    var job = jobs.get(program);
    if (job == null) {
      if (jobs.size() >= 32)
        throw new UnsupportedOperationException("native shader program budget");
      List<String> vert = new ArrayList<>(), frag = new ArrayList<>();
      try (MemoryStack s = MemoryStack.stackPush()) {
        var count = s.ints(0);
        var attached = s.mallocInt(16);
        glGetAttachedShaders(program, count, attached);
        for (int i = 0; i < count.get(0); i++) {
          int shader = attached.get(i), kind = glGetShaderi(shader, GL_SHADER_TYPE);
          if (kind == GL_VERTEX_SHADER) vert.add(glGetShaderSource(shader));
          else if (kind == GL_FRAGMENT_SHADER) frag.add(glGetShaderSource(shader));
          else throw new UnsupportedOperationException("native shader stage");
        }
      }
      if (vert.isEmpty() || frag.isEmpty())
        throw new UnsupportedOperationException("native shader source unavailable");
      job =
          CompletableFuture.supplyAsync(
              () ->
                  compile(units(vert, shaderc_vertex_shader), units(frag, shaderc_fragment_shader)),
              compiler);
      jobs.put(program, job);
    }
    if (!job.isDone()) throw new UnsupportedOperationException("native shader compiling");
    try {
      return job.join();
    } catch (CompletionException e) {
      throw new UnsupportedOperationException(
          "native shader translation: " + e.getCause().getMessage());
    }
  }

  static String units(List<String> sources, int kind) {
    StringBuilder result = new StringBuilder();
    for (String unit : sources)
      result.append(preprocess(unit, kind).replaceAll("(?m)^\\s*#version[^\\n]*", "")).append("\n");
    return result.toString();
  }

  static NativeModelProgram compile(String vertex, String fragment) {
    String v = preprocess(vertex, shaderc_vertex_shader),
        f = preprocess(fragment, shaderc_fragment_shader);
    v = instancedInterface(v);
    f = instancedInterface(f);
    Map<String, Uniform> uniforms = new LinkedHashMap<>();
    List<String> samplers = new ArrayList<>(), types = new ArrayList<>();
    int offset = 0;
    boolean instanced = v.contains("instancedStructs") && f.contains("instancedStructs");
    for (String source : new String[] {v, f}) {
      var matcher = UNIFORM.matcher(source);
      while (matcher.find()) {
        String type = matcher.group(1), name = matcher.group(2);
        int count = matcher.group(3) == null ? 1 : Integer.parseInt(matcher.group(3));
        if (type.equals("sampler2D") || type.equals("sampler2DArray")) {
          if (count != 1) throw new UnsupportedOperationException("sampler arrays");
          if (!samplers.contains(name)) {
            samplers.add(name);
            types.add(type);
          } else if (!types.get(samplers.indexOf(name)).equals(type))
            throw new UnsupportedOperationException("sampler type mismatch");
          continue;
        }
        if (!Set.of(
                    "float", "int", "bool", "vec2", "vec3", "vec4", "ivec2", "ivec3", "ivec4",
                    "mat3", "mat4")
                .contains(type)
            || count < 1
            || count > 60) throw new UnsupportedOperationException("uniform " + type + " " + name);
        int stride = type.equals("mat4") ? 64 : type.equals("mat3") ? 48 : 16;
        Uniform prior = uniforms.get(name);
        if (prior != null) {
          if (!prior.type.equals(type) || prior.count != count)
            throw new UnsupportedOperationException("uniform mismatch " + name);
          continue;
        }
        uniforms.put(name, new Uniform(type, name, count, offset, stride));
        offset += stride * count;
      }
    }
    if (offset > 4096 || samplers.size() > 10)
      throw new UnsupportedOperationException("native material budget");
    List<String> varyings = new ArrayList<>();
    var im = INTERFACE.matcher(v);
    while (im.find())
      if (im.group(1).equals("out") || im.group(1).equals("varying")) varyings.add(im.group(3));
    Collections.sort(varyings);
    StringBuilder block = new StringBuilder("layout(set=1,binding=0,std140) uniform PZNative {\n");
    for (var u : uniforms.values())
      block
          .append("layout(offset=")
          .append(u.offset)
          .append(") ")
          .append(u.type)
          .append(" ")
          .append(u.name)
          .append(u.count > 1 ? "[" + u.count + "]" : "")
          .append(";\n");
    block.append("layout(offset=4096) vec4 _pzClip;\nlayout(offset=4112) vec4 _pzAlpha;\n};\n");
    for (int i = 0; i < samplers.size(); i++)
      block
          .append("layout(set=2,binding=")
          .append(i)
          .append(") uniform ")
          .append(types.get(i))
          .append(" ")
          .append(samplers.get(i))
          .append(";\n");
    v = convert(v, true, varyings, block.toString());
    f = convert(f, false, varyings, block.toString());
    return new NativeModelProgram(
        compileStage(v, shaderc_vertex_shader),
        compileStage(f, shaderc_fragment_shader),
        List.copyOf(uniforms.values()),
        List.copyOf(samplers),
        List.copyOf(types),
        instanced);
  }

  private static String instancedInterface(String source) {
    if (source.contains("instancedStructs")) source = source.replace(";", ";\n");
    return source.replaceAll(
        "(?m)^\\s*flat\\s+(in|out)\\s+int\\s+instanceID\\s*;", "$1 int instanceID;");
  }

  private static String convert(
      String source, boolean vertex, List<String> varyings, String block) {
    source = source.replaceAll("(?m)^\\s*#version[^\\n]*", "");
    source = UNIFORM.matcher(source).replaceAll("");
    if (source.matches("(?s).*\\buniform\\b.*"))
      throw new UnsupportedOperationException("unparsed shader uniform");
    var matcher = INTERFACE.matcher(source);
    StringBuffer out = new StringBuffer();
    String color = null;
    while (matcher.find()) {
      String qualifier = matcher.group(1), type = matcher.group(2), name = matcher.group(3);
      int location;
      boolean input =
          vertex
              ? (qualifier.equals("in") || qualifier.equals("attribute"))
              : !qualifier.equals("out");
      if (vertex && input) {
        location =
            switch (name) {
              case "vertex" -> 0;
              case "normal" -> 1;
              case "uv" -> 2;
              case "uv2", "boneWeights" -> 3;
              case "boneIndices" -> 4;
              default -> throw new UnsupportedOperationException("model attribute " + name);
            };
      } else if (!vertex && !input) {
        if (color != null) throw new UnsupportedOperationException("multiple fragment outputs");
        color = name;
        location = 0;
      } else {
        location = varyings.indexOf(name);
        if (location < 0) throw new UnsupportedOperationException("varying missing: " + name);
      }
      matcher.appendReplacement(
          out,
          Matcher.quoteReplacement(
              "layout(location="
                  + location
                  + ") "
                  + (name.equals("instanceID") ? "flat " : "")
                  + (input ? "in" : "out")
                  + " "
                  + type
                  + " "
                  + name
                  + ";"));
    }
    matcher.appendTail(out);
    source =
        out.toString()
            .replace("gl_InstanceID", "gl_InstanceIndex")
            .replaceAll(
                "layout\\s*\\(\\s*std430\\s*\\)\\s*buffer\\s+instancedData",
                "layout(set=3,binding=0,std430) readonly buffer instancedData")
            .replaceAll("\\btexture2D\\s*\\(", "texture(");
    // The game's GLSL 110 helpers redefine built-ins. Keep their bodies and give them
    // private names so Vulkan GLSL does not conflict with built-in precision qualifiers.
    var helpers =
        Pattern.compile("(?m)^\\s*(float|vec[234])\\s+(min|max|clamp)\\s*(\\([^{};]*\\))\\s*\\{")
            .matcher(source);
    Set<String> names = new HashSet<>();
    StringBuilder prototypes = new StringBuilder();
    while (helpers.find()) {
      names.add(helpers.group(2));
      prototypes
          .append(helpers.group(1))
          .append(" _pzLegacy_")
          .append(helpers.group(2))
          .append(helpers.group(3))
          .append(";\n");
    }
    for (String name : names)
      source =
          source.replaceAll(
              "\\b" + name + "\\s*\\(",
              "_pzLegacy_"
                  + name
                  + "("); // Stock instancing also calls vector min; it is a built-in overload, not
                          // a game helper.
    if (names.contains("min")
        && !Pattern.compile("vec3\\s+_pzLegacy_min\\s*\\(\\s*vec3\\s+\\w+\\s*,\\s*vec3")
            .matcher(source)
            .find()) prototypes.append("vec3 _pzLegacy_min(vec3 a,vec3 b){return min(a,b); }\n");
    source = prototypes + source;
    if (!vertex && source.contains("gl_FragColor")) {
      if (color != null) throw new UnsupportedOperationException("ambiguous fragment output");
      color = "_pzColor";
      source =
          "layout(location=0) out vec4 _pzColor;\n" + source.replace("gl_FragColor", "_pzColor");
    }
    source =
        source.replaceFirst("void\\s+main\\s*\\(\\s*(?:void)?\\s*\\)", "void _pzOriginalMain()");
    if (vertex)
      source +=
          "\n"
              + "void main(){_pzOriginalMain();gl_Position.xy=gl_Position.xy*_pzClip.xy+gl_Position.w*_pzClip.zw;gl_Position.z=(gl_Position.z+gl_Position.w)*0.5;}\n";
    else {
      if (color == null) throw new UnsupportedOperationException("fragment output absent");
      source +=
          "\nvoid main(){_pzOriginalMain();float a="
              + color
              + ".a;int f=int(_pzAlpha.x);float r=_pzAlpha.y;bool"
              + " pass=f==519||(f==513&&a<r)||(f==514&&a==r)||(f==515&&a<=r)||(f==516&&a>r)||(f==517&&a!=r)||(f==518&&a>=r);if(!pass)discard;}\n";
    }
    return WorldPrograms.converted("#version 450\n" + block + source, vertex);
  }

  private static String preprocess(String source, int kind) {
    if (source.length() > 1024 * 1024)
      throw new UnsupportedOperationException("shader source budget");
    source =
        "#version 450\n" + source.replace("\uFEFF", "").replaceAll("(?m)^\\s*#version[^\\n]*", "");
    long compiler = shaderc_compiler_initialize(), result = 0;
    try {
      result =
          shaderc_compile_into_preprocessed_text(compiler, source, kind, "native-model", "main", 0);
      if (result == 0
          || shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
        throw new UnsupportedOperationException(
            result == 0 ? "preprocess failed" : shaderc_result_get_error_message(result));
      return MemoryUtil.memUTF8(shaderc_result_get_bytes(result));
    } finally {
      if (result != 0) shaderc_result_release(result);
      shaderc_compiler_release(compiler);
    }
  }

  static byte[] compileStage(String source, int kind) {
    return SpirvCache.getOrCompile(
        "stage-" + kind, kind, source, () -> compileStageUncached(source, kind));
  }

  private static byte[] compileStageUncached(String source, int kind) {
    long compiler = shaderc_compiler_initialize(),
        options = shaderc_compile_options_initialize(),
        result = 0;
    try {
      shaderc_compile_options_set_target_env(
          options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_1);
      shaderc_compile_options_set_optimization_level(
          options, shaderc_optimization_level_performance);
      result = shaderc_compile_into_spv(compiler, source, kind, "native-model", "main", options);
      if (result == 0
          || shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
        throw new UnsupportedOperationException(
            result == 0 ? "compile failed" : shaderc_result_get_error_message(result));
      ByteBuffer bytes = shaderc_result_get_bytes(result);
      if (bytes.remaining() > 1024 * 1024)
        throw new UnsupportedOperationException("native SPIR-V budget");
      byte[] copy = new byte[bytes.remaining()];
      bytes.get(copy);
      return copy;
    } finally {
      if (result != 0) shaderc_result_release(result);
      shaderc_compile_options_release(options);
      shaderc_compiler_release(compiler);
    }
  }

  void capture(int program, SceneFrame.Material material) {
    capture(program, material, true);
  }

  void capture(int program, SceneFrame.Material material, boolean gameMatrix) {
    Arrays.fill(material.values, 0);
    try (MemoryStack s = MemoryStack.stackPush()) {
      for (var u : uniforms) {
        for (int item = 0; item < u.count; item++) {
          int location =
              glGetUniformLocation(program, u.name + (u.count > 1 ? "[" + item + "]" : ""));
          if (location < 0) continue;
          int n =
              switch (u.type) {
                case "mat4" -> 16;
                case "mat3" -> 9;
                case "vec4", "ivec4" -> 4;
                case "vec3", "ivec3" -> 3;
                case "vec2", "ivec2" -> 2;
                default -> 1;
              };
          int at = (u.offset + u.stride * item) / 4;
          if (u.type.startsWith("i") || u.type.equals("bool")) {
            var b = s.mallocInt(n);
            glGetUniformiv(program, location, b);
            for (int i = 0; i < n; i++) material.values[at + i] = Float.intBitsToFloat(b.get(i));
          } else {
            var b = s.mallocFloat(n);
            glGetUniformfv(program, location, b);
            for (int i = 0; i < n; i++)
              material.values[at + (u.type.equals("mat3") ? (i / 3) * 4 + i % 3 : i)] = b.get(i);
          }
        }
      }
    }
    var mvp = uniforms.stream().filter(u -> u.name.equals("ModelViewProjection")).findFirst();
    if (gameMatrix && mvp.isPresent()) {
      float[] matrix = new float[16];
      var m = new org.joml.Matrix4f();
      zombie.core.skinnedmodel.model.VertexBufferObject.getModelViewProjection(m);
      m.get(matrix);
      System.arraycopy(matrix, 0, material.values, mvp.get().offset / 4, 16);
    }
    material.values[1024] = material.values[1025] = 1;
    material.values[1028] =
        GL11.glIsEnabled(GL11.GL_ALPHA_TEST) ? GL11.glGetInteger(GL11.GL_ALPHA_TEST_FUNC) : 519;
    material.values[1029] = GL11.glGetFloat(GL11.GL_ALPHA_TEST_REF);
    material.nativeProgram = this;
  }

  static void close() {
    compiler.shutdownNow();
    jobs.clear();
  }
}
