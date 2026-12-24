// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.util.shaderc.Shaderc.*;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.lwjgl.system.*;

/** Translates the installed fog shaders for Vulkan. Live GL program sources only. */
final class FogProgram {
  final byte[] vertex, fragment;
  final List<Uniform> uniforms;

  record Uniform(String name, String type, int offset, int count) {}

  private static final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          r -> {
            var t = new Thread(r, "PZ fog compiler");
            t.setDaemon(true);
            return t;
          });
  private static final Map<Integer, CompletableFuture<FogProgram>> jobs = new HashMap<>();
  private static final Pattern UNIFORM =
      Pattern.compile("(?m)^\\s*uniform\\s+(\\w+)\\s+(\\w+)\\s*;");

  private FogProgram(byte[] vertex, byte[] fragment, List<Uniform> uniforms) {
    this.vertex = vertex;
    this.fragment = fragment;
    this.uniforms = uniforms;
  }

  static FogProgram get(int program) {
    var future = jobs.get(program);
    if (future == null) {
      if (jobs.size() >= 8) throw new UnsupportedOperationException("fog program budget");
      List<String> verts = new ArrayList<>(), frags = new ArrayList<>();
      try (MemoryStack s = MemoryStack.stackPush()) {
        var n = s.ints(0);
        var ids = s.mallocInt(16);
        glGetAttachedShaders(program, n, ids);
        for (int i = 0; i < n.get(0); i++) {
          int id = ids.get(i), kind = glGetShaderi(id, GL_SHADER_TYPE);
          String src = expandIncludes(glGetShaderSource(id));
          if (kind == GL_VERTEX_SHADER) verts.add(src);
          else if (kind == GL_FRAGMENT_SHADER) frags.add(src);
          else throw new UnsupportedOperationException("fog stage");
        }
      }
      if (verts.isEmpty() || frags.isEmpty())
        throw new UnsupportedOperationException("fog source unavailable");
      future = CompletableFuture.supplyAsync(() -> compile(join(verts), join(frags)), worker);
      jobs.put(program, future);
    }
    if (!future.isDone()) throw new UnsupportedOperationException("fog shader compiling");
    try {
      return future.join();
    } catch (CompletionException e) {
      throw new UnsupportedOperationException("fog shader: " + e.getCause().getMessage());
    }
  }

  private static String join(List<String> units) {
    StringBuilder b = new StringBuilder();
    for (String u : units) b.append(strip(u)).append('\n');
    return b.toString();
  }

  static FogProgram compile(String vertex, String fragment) {
    vertex = strip(vertex);
    fragment = strip(fragment);
    var uniforms = new ArrayList<Uniform>();
    var block = new StringBuilder("layout(set=0,binding=1,std140) readonly buffer FogData {\n");
    Set<String> seen = new HashSet<>();
    int offset = 0;
    for (String src : new String[] {vertex, fragment}) {
      var m = UNIFORM.matcher(src);
      while (m.find()) {
        String type = m.group(1), name = m.group(2);
        if (type.equals("sampler2D")) {
          if (!name.equals("NoiseTexture"))
            throw new UnsupportedOperationException("fog sampler " + name);
          continue;
        }
        if (!seen.add(name)) continue;
        int count =
            switch (type) {
              case "float" -> 1;
              case "vec2" -> 2;
              case "vec3" -> 3;
              case "vec4" -> 4;
              case "mat4" -> 16;
              default -> throw new UnsupportedOperationException("fog uniform " + type);
            };
        int stride = type.equals("mat4") ? 64 : 16;
        uniforms.add(new Uniform(name, type, offset, count));
        block
            .append("layout(offset=")
            .append(offset)
            .append(") ")
            .append(type)
            .append(' ')
            .append(name)
            .append(";\n");
        offset += stride;
      }
    }
    if (offset > 1024) throw new UnsupportedOperationException("fog uniform budget");
    block.append("};\n");
    String vsrc = UNIFORM.matcher(vertex).replaceAll("");
    String fsrc = UNIFORM.matcher(fragment).replaceAll("");
    if (vsrc.matches("(?s).*\\buniform\\b.*") || fsrc.matches("(?s).*\\buniform\\b.*"))
      throw new UnsupportedOperationException("unparsed fog uniform");
    String v = vertexGlsl(vsrc, block.toString()), f = fragmentGlsl(fsrc, block.toString());
    return new FogProgram(
        NativeModelProgram.compileStage(v, shaderc_vertex_shader),
        NativeModelProgram.compileStage(f, shaderc_fragment_shader),
        List.copyOf(uniforms));
  }

  private static String strip(String source) {
    return source
        .replaceAll("(?s)/\\*.*?\\*/", "")
        .replaceAll("(?m)//[^\\n]*", "")
        .replaceAll("(?m)^\\s*#(?:version|line)[^\\n]*", "")
        .replaceAll("(?m)^\\s*#include\\s+\"[^\"]+\"\\s*", "");
  }

  private static String expandIncludes(String source) {
    var matcher = Pattern.compile("(?m)^\\s*#include\\s+\"([^\"]+)\"\\s*$").matcher(source);
    if (!matcher.find()) return source;
    StringBuilder out = new StringBuilder();
    matcher.reset();
    while (matcher.find()) {
      String rel = matcher.group(1).replace('\\', '/');
      String body = "";
      try {
        Path file = gameShader(rel);
        if (file != null) body = Files.readString(file);
      } catch (Exception ignored) {
      }
      matcher.appendReplacement(out, Matcher.quoteReplacement("\n" + body + "\n"));
    }
    matcher.appendTail(out);
    return out.toString();
  }

  private static Path gameShader(String rel) {
    for (String root :
        new String[] {
          System.getProperty("pz.vulkan.gameRoot"),
          System.getenv("PZ_GAME_ROOT"),
          System.getProperty("user.dir")
        }) {
      if (root == null || root.isBlank()) continue;
      Path media = Path.of(root, "media", "shaders").resolve(rel);
      if (Files.isRegularFile(media)) return media;
    }
    return null;
  }

  private static String vertexGlsl(String source, String block) {
    source = helpers(source);
    source = source.replaceAll("(?m)^\\s*layout\\s*\\([^;\\n]*\\)\\s*", "");
    source =
        source
            .replaceAll(
                "(?m)^\\s*(?:in|attribute)\\s+vec3\\s+aPosition\\s*;",
                "layout(location=0) in vec3 aPosition;")
            .replaceAll(
                "(?m)^\\s*(?:in|attribute)\\s+vec4\\s+aColor\\s*;",
                "layout(location=1) in vec4 aColor;")
            .replaceAll(
                "(?m)^\\s*(?:in|attribute)\\s+vec2\\s+aUV1\\s*;",
                "layout(location=2) in vec2 aUV1;")
            .replaceAll(
                "(?m)^\\s*(?:in|attribute)\\s+float\\s+aDepth\\s*;",
                "layout(location=3) in float aDepth;")
            .replaceAll(
                "(?m)^\\s*(?:out|varying)\\s+vec4\\s+vColor\\s*;",
                "layout(location=0) out vec4 vColor;")
            .replaceAll(
                "(?m)^\\s*(?:out|varying)\\s+vec2\\s+vUV1\\s*;",
                "layout(location=1) out vec2 vUV1;")
            .replaceAll(
                "(?m)^\\s*(?:out|varying)\\s+float\\s+vDepth\\s*;",
                "layout(location=2) out float vDepth;");
    if (source.matches("(?s).*(?<!location=\\d\\) )\\b(?:attribute|varying)\\b.*")
        || source.matches("(?s).*(?m)^\\s*(?:in|out)\\b.*"))
      throw new UnsupportedOperationException("unsupported fog vertex interface");
    source = source.replaceFirst("void\\s+main\\s*\\(\\s*(?:void)?\\s*\\)", "void _pzFogV()");
    return "#version 450\n"
        + block
        + source
        + "\nvoid main(){_pzFogV();gl_Position.z=(gl_Position.z+gl_Position.w)*0.5;}\n";
  }

  private static String fragmentGlsl(String source, String block) {
    source = helpers(source).replace("texture2D", "texture");
    source =
        source
            .replaceAll(
                "(?m)^\\s*(?:in|varying)\\s+vec4\\s+vColor\\s*;",
                "layout(location=0) in vec4 vColor;")
            .replaceAll(
                "(?m)^\\s*(?:in|varying)\\s+vec2\\s+vUV1\\s*;", "layout(location=1) in vec2 vUV1;")
            .replaceAll(
                "(?m)^\\s*(?:in|varying)\\s+float\\s+vDepth\\s*;",
                "layout(location=2) in float vDepth;");
    if (source.contains("gl_FragColor"))
      source =
          "layout(location=0) out vec4 _pzColor;\n" + source.replace("gl_FragColor", "_pzColor");
    source = source.replaceFirst("void\\s+main\\s*\\(\\s*(?:void)?\\s*\\)", "void _pzFogF()");
    return "#version 450\n"
        + block
        + "layout(set=0,binding=0) uniform sampler2D NoiseTexture;\n"
        + source
        + "\nvoid main(){_pzFogF();}\n";
  }

  private static String helpers(String source) {
    var helpers =
        Pattern.compile("(?m)^\\s*(float|vec[234])\\s+(min|max|clamp)\\s*(\\([^{};]*\\))\\s*\\{")
            .matcher(source);
    Set<String> names = new HashSet<>();
    StringBuilder proto = new StringBuilder();
    while (helpers.find()) {
      names.add(helpers.group(2));
      proto
          .append(helpers.group(1))
          .append(" _pzLegacy_")
          .append(helpers.group(2))
          .append(helpers.group(3))
          .append(";\n");
    }
    for (String name : names)
      source = source.replaceAll("\\b" + name + "\\s*\\(", "_pzLegacy_" + name + "(");
    return proto + source;
  }

  void capture(int program, ByteBuffer data) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      for (var u : uniforms) {
        int loc = glGetUniformLocation(program, u.name);
        if (loc < 0) continue;
        var value = s.mallocFloat(Math.max(16, u.count));
        glGetUniformfv(program, loc, value);
        for (int j = 0; j < u.count; j++) data.putFloat(u.offset + j * 4, value.get(j));
      }
    }
  }

  static void close() {
    worker.shutdownNow();
    jobs.clear();
  }
}
