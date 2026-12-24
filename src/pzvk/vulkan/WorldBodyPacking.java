// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import org.joml.Matrix4f;

/**
 * D16 packing adapter for the installed game shader; input color/depth are independent owned Vulkan
 * views.
 */
final class WorldBodyPacking {
  private static NativeModelProgram program;

  // Resolve the installed game's stock shader. Custom programs require a separate adapter.
  private static String source(String name) {
    String file = "media/shaders/DeadBodyAtlas." + name;
    String expected =
        name.equals("vert")
            ? "4f33ceb4d31877e99d3896b82530d5407ae67be54f6ae589e355e236e8707edc"
            : "adf98da977b1da3ca14be8bff253b12e27864ef043e7601c38534b891aead253";
    try {
      Path path = Path.of(zombie.ZomboidFileSystem.instance.getString(file));
      String text = Files.readString(path).replace("\r", "").replace("\ufeff", "");
      byte[] digest =
          java.security.MessageDigest.getInstance("SHA-256")
              .digest(text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
      if (!HexFormat.of().formatHex(digest).equals(expected))
        throw new IllegalArgumentException("Unrecognized body atlas shader " + file);
      return text;
    } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) {
      throw new IllegalArgumentException("Body shader contract unavailable", e);
    }
  }

  static NativeModelProgram program() {
    if (program == null) {
      String vertex = source("vert");
      String fragment = source("frag");
      var candidate = WorldPrograms.compile(WorldPrograms.vbo(vertex), fragment);
      if (!new HashSet<>(candidate.samplers).equals(Set.of("DIFFUSE", "DEPTH")))
        throw new IllegalArgumentException("Body shader samplers");
      program = candidate;
    }
    return program;
  }

  static void stockContract() {
    if (program == null) {
      program();
      return;
    }
    source("vert");
    source("frag");
  }

  static void uniform(SceneFrame.Material m, String name, float... values) {
    var u =
        m.nativeProgram.uniforms.stream()
            .filter(x -> x.name().equals(name))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("Body uniform " + name));
    System.arraycopy(values, 0, m.values, u.offset() / 4, values.length);
  }

  static ByteBuffer quad(float x, float y, float w, float h) {
    var b = ByteBuffer.allocate(384).order(ByteOrder.nativeOrder());
    float[][] q = {{x, y, 0, 0}, {x + w, y, 1, 0}, {x + w, y + h, 1, 1}, {x, y + h, 0, 1}};
    for (int i : new int[] {0, 1, 3, 1, 2, 3}) {
      b.putFloat(q[i][0]).putFloat(q[i][1]).putFloat(0);
      for (int k = 0; k < 3; k++) b.putFloat(0);
      b.putFloat(q[i][2]).putFloat(q[i][3]);
      for (int k = 0; k < 4; k++) b.putFloat(1);
      for (int k = 0; k < 4; k++) b.putFloat(0);
    }
    return b.flip();
  }

  static SceneFrame frame(
      WorldBodyPair bitmap,
      int atlasW,
      int atlasH,
      int x,
      int y,
      int w,
      int h,
      int sx,
      int sy,
      int sw,
      int sh,
      TileFrame.State state) {
    if (sx < 0 || sy < 0 || sw < 1 || sh < 1 || (long) sx + sw > atlasW || (long) sy + sh > atlasH)
      throw new IllegalArgumentException("Body packing slot");
    var f = new SceneFrame(atlasW, atlasH, quad(x, y, w, h));
    try {
      f.sx = sx;
      f.sy = sy;
      f.sw = sw;
      f.sh = sh;
      var m = new SceneFrame.Material();
      m.nativeProgram = program();
      m.values[1024] = m.values[1025] = 1;
      m.values[1028] = 519;
      uniform(
          m,
          "ModelViewProjection",
          new Matrix4f().setOrtho2D(0, atlasW, atlasH, 0).get(new float[16]));
      uniform(m, "zDepthBlendZ", 0);
      uniform(m, "zDepthBlendToZ", 1);
      m.nativeTextures = new Object[m.nativeProgram.samplers.size()];
      for (int i = 0; i < m.nativeTextures.length; i++) {
        boolean depth = m.nativeProgram.samplers.get(i).equals("DEPTH");
        var image = bitmap.image(depth, !depth, true);
        Object key = image.key();
        m.nativeTextures[i] = key;
        f.textures.put(key, image);
      }
      f.draws.add(
          new SceneFrame.Draw(
              0, 6, m.nativeTextures[m.nativeProgram.samplers.indexOf("DIFFUSE")], state, m, 0, 1));
      return f;
    } catch (Throwable e) {
      f.close();
      throw e;
    }
  }
}
