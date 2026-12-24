// SPDX-License-Identifier: GPL-3.0-only
import static org.lwjgl.util.shaderc.Shaderc.*;

import java.nio.*;
import java.nio.file.*;

public final class Compile {
  private static void compile(long compiler, long options, Path dir, String name, String source)
      throws Exception {
    int kind = name.endsWith(".vert") ? shaderc_glsl_vertex_shader : shaderc_glsl_fragment_shader;
    long result = shaderc_compile_into_spv(compiler, source, kind, name, "main", options);
    if (result == 0) throw new IllegalStateException("Shader compiler failed for " + name);
    try {
      if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
        throw new IllegalStateException(shaderc_result_get_error_message(result));
      ByteBuffer bytes = shaderc_result_get_bytes(result);
      byte[] data = new byte[bytes.remaining()];
      bytes.get(data);
      Files.write(dir.resolve(name + ".spv"), data);
    } finally {
      shaderc_result_release(result);
    }
  }

  public static void main(String[] args) throws Exception {
    Path dir = Files.createDirectories(Path.of(args[0]));
    long compiler = shaderc_compiler_initialize(), options = shaderc_compile_options_initialize();
    try {
      shaderc_compile_options_set_target_env(
          options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_0);
      for (int i = 1; i < args.length; i++) {
        Path file = Path.of(args[i]);
        String name = file.getFileName().toString();
        String text = Files.readString(file);
        compile(compiler, options, dir, name, text);
        if (name.equals("foundation-scene.vert")) {
          compile(
              compiler,
              options,
              dir,
              "foundation-scene-native.vert",
              text.replace("#version 450", "#version 450\n#define DEPTH_CLIP_CONTROL 1"));
        }
      }
    } finally {
      shaderc_compile_options_release(options);
      shaderc_compiler_release(compiler);
    }
  }
}
