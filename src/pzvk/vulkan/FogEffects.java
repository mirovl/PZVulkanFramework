// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.lang.reflect.Field;
import java.nio.*;
import org.lwjgl.system.*;

/** Vulkan ImprovedFogDrawer pass. Successful draws skip the native GenericDrawer.render body. */
public final class FogEffects {
  private static FogGpu gpu;
  private static boolean failed;
  private static long nextReport;

  private FogEffects() {}

  public static boolean draw(zombie.iso.weather.fog.ImprovedFogDrawer drawer) {
    if (!MenuBridge.ownsRenderer()
        || failed
        || Boolean.getBoolean("pz.vulkan.effectsOff")
        || Boolean.getBoolean("pz.vulkan.fogOff")) return false;
    if (!WorldPresenter.sharedInteropSubmissionsAllowed()) {
      WorldEffects.fogNative("shared-device preflight");
      return false;
    }
    try {
      if (!ModelInterop.supported())
        throw new UnsupportedOperationException("GPU sharing unavailable");
      var shader = zombie.iso.weather.fog.FogShader.instance;
      if (shader == null) throw new UnsupportedOperationException("fog shader missing");
      var program = shader.getProgram();
      if (program == null || !program.isCompiled())
        throw new UnsupportedOperationException("fog program not compiled");
      int programId = program.getShaderID();
      if (programId == 0) throw new UnsupportedOperationException("fog program id");
      ByteBuffer rects = buffer(drawer);
      if (rects == null || rects.remaining() < 60)
        throw new UnsupportedOperationException("fog rectangles empty");
      if (rects.remaining() % 60 != 0)
        throw new UnsupportedOperationException("fog rectangle stride");
      int count = rects.remaining() / 60;
      if (count > 256) throw new UnsupportedOperationException("fog rectangle budget");
      zombie.core.textures.Texture noise = zombie.iso.weather.fog.ImprovedFog.getNoiseTexture();
      if (noise == null || noise.getTextureId() == null)
        throw new UnsupportedOperationException("fog noise texture");
      int noiseId = noise.getTextureId().getID();
      if (noiseId == 0) throw new UnsupportedOperationException("fog noise id");
      try (MemoryStack s = MemoryStack.stackPush()) {
        var viewport = s.mallocInt(4);
        glGetIntegerv(GL_VIEWPORT, viewport);
        int x = viewport.get(0), y = viewport.get(1), w = viewport.get(2), h = viewport.get(3);
        if (w < 1 || h < 1 || w > 4096 || h > 4096 || (long) w * h > 4096L * 2160)
          throw new UnsupportedOperationException("fog viewport budget");
        // ImprovedFogDrawer always enables depth testing for the quad run in 42.23.
        boolean depthTest = true;
        int destination = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        int depthFormat = SharedModelTarget.destinationDepthFormat(destination);
        int sharedDepth = DirectModels.sharedDepthFormat(destination, depthFormat);
        zombie.core.ShaderHelper.setModelViewProjection();
        FogProgram translated = FogProgram.get(programId);
        float[] fields = fields(drawer);
        float alpha = field(drawer, "alpha");
        ByteBuffer base = s.calloc(1024).order(ByteOrder.nativeOrder());
        translated.capture(programId, base);
        put4(base, translated, "screenInfo", fields[0], fields[1], fields[2], fields[3]);
        put4(base, translated, "textureInfo", fields[4], fields[5], fields[6], fields[7]);
        put4(base, translated, "worldOffset", fields[8], fields[9], fields[10], fields[11]);
        put4(base, translated, "scalingInfo", fields[12], fields[13], fields[14], fields[15]);
        put4(base, translated, "colorInfo", fields[16], fields[17], fields[18], fields[19]);
        put4(base, translated, "paramInfo", fields[20], fields[21], fields[22], fields[23]);
        put4(base, translated, "cameraInfo", fields[24], fields[25], fields[26], fields[27]);
        for (var u : translated.uniforms)
          if (u.name().equals("ModelViewProjection")) {
            var m = new org.joml.Matrix4f();
            zombie.core.skinnedmodel.model.VertexBufferObject.getModelViewProjection(m);
            float[] matrix = new float[16];
            m.get(matrix);
            for (int i = 0; i < 16; i++) base.putFloat(u.offset() + i * 4, matrix[i]);
          }
        ByteBuffer vertices = MemoryUtil.memAlloc(count * 6 * 40).order(ByteOrder.nativeOrder());
        ByteBuffer uniformBlob = MemoryUtil.memAlloc(count * 1024).order(ByteOrder.nativeOrder());
        try {
          ByteBuffer src = rects.duplicate().order(ByteOrder.nativeOrder());
          for (int i = 0; i < count; i++) {
            float x0 = src.getFloat(),
                y0 = src.getFloat(),
                x1 = src.getFloat(),
                y1 = src.getFloat();
            float c0 = src.getFloat(),
                c1 = src.getFloat(),
                c2 = src.getFloat(),
                c3 = src.getFloat();
            float d0 = src.getFloat(),
                d1 = src.getFloat(),
                d2 = src.getFloat(),
                d3 = src.getFloat();
            float camW = src.getFloat(), layer = src.getFloat();
            src.getInt();
            // Native GL_QUADS path: pos3 + color(c0,c1,depthCorner,1) + uv(1,1) + depth(alpha)
            tri(vertices, x0, y0, c0, c1, d0, x1, y0, c2, c1, d1, x1, y1, c2, c3, d2, alpha);
            tri(vertices, x0, y0, c0, c1, d0, x1, y1, c2, c3, d2, x0, y1, c0, c3, d3, alpha);
            ByteBuffer slice = uniformBlob.slice(i * 1024, 1024).order(ByteOrder.nativeOrder());
            slice.put(0, base, 0, 1024);
            put4(slice, translated, "screenInfo", fields[0], fields[1], fields[2], layer);
            put4(slice, translated, "cameraInfo", fields[24], fields[25], fields[26], camW);
          }
          vertices.flip();
          if (gpu == null) gpu = new FogGpu();
          if (!gpu.draw(
              translated,
              uniformBlob,
              count,
              vertices,
              noiseId,
              destination,
              x,
              y,
              w,
              h,
              sharedDepth,
              depthTest)) throw new UnsupportedOperationException("fog slots busy");
          WorldEffects.fogSuccess();
          report();
          return true;
        } finally {
          MemoryUtil.memFree(vertices);
          MemoryUtil.memFree(uniformBlob);
        }
      }
    } catch (UnsupportedOperationException e) {
      WorldEffects.fogNative(e.getMessage());
      report();
      return false;
    } catch (Throwable e) {
      failed = true;
      MenuBridge.log("Fog Vulkan disabled: " + e);
      e.printStackTrace();
      WorldEffects.fogNative("disabled");
      return false;
    }
  }

  private static void tri(
      ByteBuffer v,
      float ax,
      float ay,
      float ac0,
      float ac1,
      float ad,
      float bx,
      float by,
      float bc0,
      float bc1,
      float bd,
      float cx,
      float cy,
      float cc0,
      float cc1,
      float cd,
      float alpha) {
    vert(v, ax, ay, ac0, ac1, ad, alpha);
    vert(v, bx, by, bc0, bc1, bd, alpha);
    vert(v, cx, cy, cc0, cc1, cd, alpha);
  }

  private static void vert(
      ByteBuffer v, float x, float y, float c0, float c1, float depthCorner, float alpha) {
    v.putFloat(x)
        .putFloat(y)
        .putFloat(0)
        .putFloat(c0)
        .putFloat(c1)
        .putFloat(depthCorner)
        .putFloat(1)
        .putFloat(1)
        .putFloat(1)
        .putFloat(alpha);
  }

  private static void put4(
      ByteBuffer values, FogProgram p, String name, float a, float b, float c, float d) {
    for (var u : p.uniforms)
      if (u.name().equals(name)) {
        values
            .putFloat(u.offset(), a)
            .putFloat(u.offset() + 4, b)
            .putFloat(u.offset() + 8, c)
            .putFloat(u.offset() + 12, d);
        return;
      }
  }

  private static ByteBuffer buffer(zombie.iso.weather.fog.ImprovedFogDrawer drawer)
      throws Exception {
    Field f = zombie.iso.weather.fog.ImprovedFogDrawer.class.getDeclaredField("rectangleBuffer");
    f.setAccessible(true);
    return (ByteBuffer) f.get(drawer);
  }

  private static float field(zombie.iso.weather.fog.ImprovedFogDrawer d, String name)
      throws Exception {
    Field f = zombie.iso.weather.fog.ImprovedFogDrawer.class.getDeclaredField(name);
    f.setAccessible(true);
    return f.getFloat(d);
  }

  private static float[] fields(zombie.iso.weather.fog.ImprovedFogDrawer d) throws Exception {
    String[] names = {
      "screenInfo1",
      "screenInfo2",
      "screenInfo3",
      "screenInfo4",
      "textureInfo1",
      "textureInfo2",
      "textureInfo3",
      "textureInfo4",
      "worldOffset1",
      "worldOffset2",
      "worldOffset3",
      "worldOffset4",
      "scalingInfo1",
      "scalingInfo2",
      "scalingInfo3",
      "scalingInfo4",
      "colorInfo1",
      "colorInfo2",
      "colorInfo3",
      "colorInfo4",
      "paramInfo1",
      "paramInfo2",
      "paramInfo3",
      "paramInfo4",
      "cameraInfo1",
      "cameraInfo2",
      "cameraInfo3",
      "cameraInfo4"
    };
    float[] out = new float[names.length];
    for (int i = 0; i < names.length; i++) out[i] = field(d, names[i]);
    return out;
  }

  private static void report() {
    if (System.nanoTime() > nextReport) {
      nextReport = System.nanoTime() + 10_000_000_000L;
      MenuBridge.log(WorldEffects.status());
    }
  }

  public static void close() {
    if (gpu != null) {
      gpu.close();
      gpu = null;
    }
    FogProgram.close();
  }
}
