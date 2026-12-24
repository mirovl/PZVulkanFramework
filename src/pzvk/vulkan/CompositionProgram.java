// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.util.shaderc.Shaderc.*;

import java.nio.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import org.lwjgl.system.*;

/** The installed screen shader's equations, evaluated by Vulkan before native composition. */
final class CompositionProgram {
  record Uniform(String name, String type, int offset, int count) {}

  final byte[] code;
  final List<Uniform> uniforms;
  private static final ExecutorService worker =
      Executors.newSingleThreadExecutor(
          r -> {
            var t = new Thread(r, "PZ composition compiler");
            t.setDaemon(true);
            return t;
          });
  private static final Map<Integer, CompletableFuture<CompositionProgram>> jobs = new HashMap<>();
  private static final Pattern UNIFORM =
      Pattern.compile("(?m)^\\s*uniform\\s+(\\w+)\\s+(\\w+)\\s*;");

  private CompositionProgram(byte[] code, List<Uniform> uniforms) {
    this.code = code;
    this.uniforms = uniforms;
  }

  static CompositionProgram get(int program) {
    var future = jobs.get(program);
    if (future == null) {
      if (jobs.size() >= 16) throw new UnsupportedOperationException("composition program budget");
      List<String> sources = new ArrayList<>();
      try (MemoryStack s = MemoryStack.stackPush()) {
        var count = s.ints(0);
        var ids = s.mallocInt(16);
        glGetAttachedShaders(program, count, ids);
        for (int i = 0; i < count.get(0); i++)
          if (glGetShaderi(ids.get(i), GL_SHADER_TYPE) == GL_FRAGMENT_SHADER)
            sources.add(glGetShaderSource(ids.get(i)));
      }
      if (sources.isEmpty()) throw new UnsupportedOperationException("screen source unavailable");
      future =
          CompletableFuture.supplyAsync(
              () -> compile(NativeModelProgram.units(sources, shaderc_fragment_shader)), worker);
      jobs.put(program, future);
    }
    if (!future.isDone()) throw new UnsupportedOperationException("composition shader compiling");
    try {
      return future.join();
    } catch (CompletionException e) {
      throw new UnsupportedOperationException("composition shader: " + e.getCause().getMessage());
    }
  }

  static CompositionProgram compile(String source) {
    source =
        source
            .replaceAll("(?s)/\\*.*?\\*/", "")
            .replaceAll("(?m)//[^\\n]*", "")
            .replaceAll("(?m)^\\s*#(?:version|line)[^\\n]*", "");
    var uniforms = new ArrayList<Uniform>();
    var block = new StringBuilder("layout(set=0,binding=2,std140) readonly buffer GameData {\n");
    var m = UNIFORM.matcher(source);
    int offset = 0;
    while (m.find()) {
      String type = m.group(1), name = m.group(2);
      if (type.equals("sampler2D")) {
        if (!name.equals("DIFFUSE"))
          throw new UnsupportedOperationException("unknown screen sampler " + name);
        continue;
      }
      int count =
          switch (type) {
            case "float" -> 1;
            case "vec2" -> 2;
            case "vec3" -> 3;
            case "vec4" -> 4;
            default -> throw new UnsupportedOperationException("screen uniform " + type);
          };
      uniforms.add(new Uniform(name, type, offset, count));
      block
          .append("layout(offset=")
          .append(offset)
          .append(") ")
          .append(type)
          .append(' ')
          .append(name)
          .append(";\n");
      offset += 16;
    }
    if (offset > 1024) throw new UnsupportedOperationException("screen uniform budget");
    block.append(
        "layout(offset=1024) vec4 outputRect;\n"
            + "layout(offset=1040) vec4 uvRect;\n"
            + "layout(offset=1056) vec4 sourceInfo;\n"
            + "layout(offset=1072) vec4 rasterInfo;\n"
            + "};\n");
    source =
        UNIFORM
            .matcher(source)
            .replaceAll("")
            .replaceAll("(?m)^\\s*in\\s+vec[24]\\s+v(?:UV|Color)\\s*;", "");
    if (source.matches("(?s).*\\b(uniform|discard|dFdx|dFdy|fwidth)\\b.*"))
      throw new UnsupportedOperationException("unsupported screen operation");
    source =
        source
            .replace("gl_FragCoord", "_pzFragCoord")
            .replace("gl_FragColor", "_pzResult")
            .replaceFirst("void\\s+main\\s*\\(\\s*(?:void)?\\s*\\)", "void _pzScreen()");
    // Stock helpers redefine scalar built-ins; keep their exact equations under private names.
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
    String glsl =
        "#version 450\n"
            + block
            + """
            layout(location=0) in vec2 vUV; layout(location=0) out vec4 _pzOutput;
            layout(set=0,binding=0) uniform sampler2D DIFFUSE;
            vec4 vColor=vec4(1);vec4 _pzFragCoord;vec4 _pzResult;
            vec2 _pzSampleUV(vec2 uv){if(all(equal(rasterInfo.zw,vec2(1))))return uv;
             return clamp(uv*sourceInfo.xy*rasterInfo.zw,vec2(.5),outputRect.zw*rasterInfo.zw-vec2(.5))/vec2(textureSize(DIFFUSE,0));}
            vec4 _pzTexture(sampler2D image,vec2 uv){return texture(image,_pzSampleUV(uv));}
            vec4 _pzTexture(sampler2D image,vec2 uv,float bias){return texture(image,_pzSampleUV(uv),bias);}
            """
            + proto
            + source.replace("texture2D", "_pzTexture")
            + """
            void main(){_pzFragCoord=vec4(gl_FragCoord.xy*(outputRect.zw/rasterInfo.xy)+outputRect.xy,0,1);_pzScreen();_pzOutput=clamp(_pzResult,0,1);}
            """;
    return new CompositionProgram(
        NativeModelProgram.compileStage(
            glsl.replace("texture2D", "texture").replaceAll("\\bsampler\\b", "_pzSampler"),
            shaderc_fragment_shader),
        List.copyOf(uniforms));
  }

  void capture(int program, ByteBuffer data) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      for (var u : uniforms) {
        int loc = glGetUniformLocation(program, u.name);
        if (loc < 0) continue;
        var value = s.mallocFloat(u.count);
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
