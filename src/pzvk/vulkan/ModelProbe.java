// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL21.*;

import java.lang.reflect.Field;
import java.nio.*;
import java.util.concurrent.*;
import org.lwjgl.system.*;
import zombie.core.skinnedmodel.model.VertexBufferObject;
import zombie.core.skinnedmodel.shader.Shader;

/** Opt-in isolated Vulkan model probe. NEVER replaces a moving actor with an older frame. */
public final class ModelProbe {
  private static volatile boolean enabled = Boolean.getBoolean("pz.vulkan.modelProbe"),
      closed,
      failed;
  private static final Object IMAGE = new Object();
  private static ExecutorService executor;
  private static Future<Result> pending;
  private static SceneDevice device;
  private static Field handleField, formatField;
  private static long next, frames, skinned, statics, skipped;
  private static double lastMs, captureMs;
  private static volatile String detail = "off (native models retained)";
  private static boolean down, mouseDown;

  private record Result(
      String device, int pixels, int triangles, boolean skin, double ms, Throwable failure) {}

  public record Status(
      boolean enabled,
      boolean failed,
      long samples,
      long skinned,
      long statics,
      long skipped,
      double workerMs,
      double captureMs,
      String detail) {}

  public static Status status() {
    return new Status(
        enabled, failed, frames, skinned, statics, skipped, lastMs, captureMs, detail);
  }

  public static void capture(VertexBufferObject model, Shader shader) {
    if (!enabled
        || closed
        || failed
        || !MenuBridge.ownsRenderer()
        || pending != null
        || System.nanoTime() < next) return;
    if (shader == null || !shader.getName().equals("basicEffect") || shader.isInstanced()) return;
    next = System.nanoTime() + 1_000_000_000L;
    long start = System.nanoTime();
    SceneFrame f = null;
    try {
      f = snapshot(model, shader);
      f.validate();
      if (executor == null)
        executor =
            Executors.newSingleThreadExecutor(
                r -> {
                  Thread t = new Thread(r, "PZ-Vulkan-model-probe");
                  t.setDaemon(true);
                  return t;
                });
      SceneFrame owned = f;
      boolean skin = !shader.isStatic();
      pending =
          executor.submit(
              () -> {
                long t = System.nanoTime();
                try (owned) {
                  if (device == null) device = new SceneDevice();
                  device.render(owned);
                  ByteBuffer b = device.color();
                  int pixels = 0;
                  for (int p = 3; p < b.remaining(); p += 4) if ((b.get(p) & 255) != 0) pixels++;
                  return new Result(
                      device.name(),
                      pixels,
                      owned.vertices.remaining() / 192,
                      skin,
                      (System.nanoTime() - t) / 1e6,
                      null);
                } catch (Throwable e) {
                  return new Result("", 0, 0, skin, 0, e);
                }
              });
      f = null;
    } catch (UnsupportedOperationException e) {
      skipped++;
      detail = "native-only model: " + e.getMessage();
    } catch (Throwable e) {
      failed = true;
      detail = "model probe disabled: " + e;
      MenuBridge.log(detail);
      e.printStackTrace();
    } finally {
      if (f != null) f.close();
      captureMs = (System.nanoTime() - start) / 1e6;
    }
  }

  private static SceneFrame snapshot(VertexBufferObject model, Shader shader) throws Exception {
    if (handleField == null) {
      handleField = VertexBufferObject.class.getDeclaredField("handle");
      handleField.setAccessible(true);
      formatField = VertexBufferObject.class.getDeclaredField("vertexFormat");
      formatField.setAccessible(true);
    }
    var vbo = (VertexBufferObject.Vbo) handleField.get(model);
    var format = (VertexBufferObject.VertexFormat) formatField.get(model);
    if (vbo == null
        || vbo.faceDataOnly
        || vbo.vboId == 0
        || vbo.eboId == 0
        || vbo.numElements <= 0
        || vbo.numElements > 150000
        || vbo.numElements % 3 != 0)
      throw new UnsupportedOperationException("geometry outside probe budget");
    int program = shader.getID();
    if (glGetInteger(GL_CURRENT_PROGRAM) != program)
      throw new UnsupportedOperationException("shader not active");
    if (uniform(program, "HueChange", 0) != 0)
      throw new UnsupportedOperationException("hue material not ported");
    var material = new SceneFrame.Material();
    var mvp = new org.joml.Matrix4f();
    VertexBufferObject.getModelViewProjection(mvp);
    float[] matrix = new float[16];
    mvp.get(matrix);
    System.arraycopy(matrix, 0, material.values, 0, 16);
    vector(program, "transform", material.values, 16, 16);
    if (!shader.isStatic()) {
      material.skinned();
      for (int i = 0; i < 60; i++)
        vector(program, "MatrixPalette[" + i + "]", material.values, 32 + 16 * i, 16);
    }
    vector(program, "TintColour", material.values, 992, 3);
    material.values[995] = uniform(program, "Alpha", 1);
    vector(program, "AmbientColour", material.values, 996, 3);
    for (int i = 0; i < 5; i++) {
      vector(program, "Light" + i + "Direction", material.values, 1000 + 4 * i, 3);
      vector(program, "Light" + i + "Colour", material.values, 1020 + 4 * i, 3);
    }
    material.values[1040] = uniform(program, "FinalScale", 1);
    material.values[1041] = uniform(program, "targetDepth", .5f);
    material.values[1042] = uniform(program, "HighResDepthMultiplier", 0);
    vector(program, "UVScale", material.values, 1044, 2);
    SceneFrame f = new SceneFrame(512, 512, vbo.numElements);
    boolean success = false;
    int old = glGetInteger(GL_ARRAY_BUFFER_BINDING);
    ByteBuffer vertices = null, indices = null;
    try {
      glBindBuffer(GL_ARRAY_BUFFER, vbo.vboId);
      int size = glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE);
      if (size <= 0 || size > 8 * 1024 * 1024 || size % vbo.vertexStride != 0)
        throw new UnsupportedOperationException("VBO size");
      vertices = MemoryUtil.memAlloc(size).order(ByteOrder.nativeOrder());
      glGetBufferSubData(GL_ARRAY_BUFFER, 0, vertices);
      glBindBuffer(GL_ARRAY_BUFFER, vbo.eboId);
      if (glGetBufferParameteri(GL_ARRAY_BUFFER, GL_BUFFER_SIZE) < vbo.numElements * 4)
        throw new UnsupportedOperationException("index data");
      indices = MemoryUtil.memAlloc(vbo.numElements * 4).order(ByteOrder.nativeOrder());
      glGetBufferSubData(GL_ARRAY_BUFFER, 0, indices);
      int[] offsets = {
        offset(format, VertexBufferObject.VertexType.VertexArray, 12),
        offset(format, VertexBufferObject.VertexType.NormalArray, 12),
        offset(format, VertexBufferObject.VertexType.TextureCoordArray, 8),
        offset(format, VertexBufferObject.VertexType.BlendWeightArray, 16),
        offset(format, VertexBufferObject.VertexType.BlendIndexArray, 16)
      };
      if (offsets[0] < 0
          || offsets[1] < 0
          || offsets[2] < 0
          || (!shader.isStatic() && (offsets[3] < 0 || offsets[4] < 0)))
        throw new UnsupportedOperationException("vertex format");
      for (int i = 0; i < vbo.numElements; i++) {
        int index = indices.getInt(i * 4);
        if (index < 0 || index >= size / vbo.vertexStride)
          throw new UnsupportedOperationException("mesh index range");
        int base = index * vbo.vertexStride;
        for (int a = 0; a < 5; a++) {
          int count = a < 2 ? 3 : a == 2 ? 2 : 4;
          for (int n = 0; n < count; n++)
            f.vertices.putFloat(
                offsets[a] < 0
                    ? (a == 3 && n == 0 ? 1 : 0)
                    : vertices.getFloat(base + offsets[a] + n * 4));
        }
      }
      f.vertices.flip();
      f.textures.put(IMAGE, texture());
      int cull = 0;
      if (glIsEnabled(GL_CULL_FACE)) {
        int face = glGetInteger(GL_CULL_FACE_MODE);
        cull = face == GL_FRONT ? 1 : face == GL_BACK ? 2 : 3;
      }
      var state =
          new TileFrame.State(
              glIsEnabled(GL_BLEND),
              glGetInteger(org.lwjgl.opengl.GL14.GL_BLEND_SRC_RGB),
              glGetInteger(org.lwjgl.opengl.GL14.GL_BLEND_DST_RGB),
              glGetInteger(org.lwjgl.opengl.GL14.GL_BLEND_SRC_ALPHA),
              glGetInteger(org.lwjgl.opengl.GL14.GL_BLEND_DST_ALPHA),
              glGetInteger(GL_BLEND_EQUATION_RGB),
              15,
              true,
              true,
              GL_LEQUAL,
              false);
      f.draws.add(
          new SceneFrame.Draw(
              0,
              vbo.numElements,
              IMAGE,
              state,
              material,
              cull,
              glGetInteger(GL_FRONT_FACE) == GL_CCW ? 1 : 0));
      success = true;
      return f;
    } finally {
      glBindBuffer(GL_ARRAY_BUFFER, old);
      if (vertices != null) MemoryUtil.memFree(vertices);
      if (indices != null) MemoryUtil.memFree(indices);
      if (!success) f.close();
    }
  }

  private static int offset(
      VertexBufferObject.VertexFormat f, VertexBufferObject.VertexType t, int bytes) {
    int i = f.indexOf(t);
    if (i < 0) return -1;
    var e = f.getElement(i);
    if (e.byteSize != bytes || e.byteOffset < 0 || e.byteOffset + bytes > f.getStride())
      throw new UnsupportedOperationException("attribute size " + t);
    return e.byteOffset;
  }

  private static float uniform(int program, String name, float fallback) {
    int location = glGetUniformLocation(program, name);
    return location < 0 ? fallback : glGetUniformf(program, location);
  }

  private static void vector(int program, String name, float[] dest, int at, int count) {
    int location = glGetUniformLocation(program, name);
    if (location < 0) return;
    try (MemoryStack s = MemoryStack.stackPush()) {
      FloatBuffer b = s.mallocFloat(count);
      glGetUniformfv(program, location, b);
      for (int i = 0; i < count; i++) dest[at + i] = b.get(i);
    }
  }

  private static UiFrame.TextureSource texture() {
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int pbo = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
    int[]
        names =
            {
              GL_PACK_ALIGNMENT,
              GL_PACK_ROW_LENGTH,
              GL_PACK_SKIP_PIXELS,
              GL_PACK_SKIP_ROWS,
              GL_PACK_SWAP_BYTES
            },
        saved = new int[names.length];
    for (int i = 0; i < names.length; i++) saved[i] = glGetInteger(names[i]);
    ByteBuffer pixels = null;
    try {
      int w = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH),
          h = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
      if (w < 1 || h < 1 || (long) w * h > 4194304)
        throw new UnsupportedOperationException("model texture budget");
      boolean linear = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER) == GL_LINEAR,
          repeat = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S) == GL_REPEAT;
      glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 1 : 0);
      pixels = MemoryUtil.memAlloc(w * h * 4);
      glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, pixels);
      byte[] copy = new byte[w * h * 4];
      pixels.get(copy);
      return new UiFrame.TextureSource() {
        public int width() {
          return w;
        }

        public int height() {
          return h;
        }

        public boolean linear() {
          return linear;
        }

        public boolean repeat() {
          return repeat;
        }

        public boolean dynamic() {
          return true;
        }

        public void read(ByteBuffer out) {
          out.put(0, copy);
        }
      };
    } finally {
      if (pixels != null) MemoryUtil.memFree(pixels);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], saved[i]);
      glActiveTexture(active);
    }
  }

  public static void poll() {
    if (pending == null || !pending.isDone()) return;
    try {
      Result r = pending.get();
      if (r.failure() != null) {
        failed = true;
        detail = "model probe failed: " + r.failure();
        MenuBridge.log(detail);
        return;
      }
      frames++;
      if (r.skin()) skinned++;
      else statics++;
      lastMs = r.ms();
      detail =
          "isolated VK model: "
              + r.triangles()
              + " triangles / "
              + r.pixels()
              + " pixels; native screen retained";
      if (frames <= 4 || frames % 10 == 0)
        MenuBridge.log("VULKAN MODEL PROBE " + status() + " device=" + r.device());
    } catch (Exception e) {
      failed = true;
      detail = e.toString();
    } finally {
      pending = null;
    }
  }

  public static void hud() {
    if (!MenuBridge.ownsRenderer() || zombie.characters.IsoPlayer.getInstance() == null) return;
    boolean key = zombie.input.GameKeyboard.isKeyDownRaw(87),
        mouse = zombie.input.Mouse.isLeftDown();
    boolean click =
        mouse
            && !mouseDown
            && zombie.input.Mouse.getXA() >= 16
            && zombie.input.Mouse.getXA() < 640
            && zombie.input.Mouse.getYA() >= 152
            && zombie.input.Mouse.getYA() < 170;
    if ((key && !down) || click) {
      enabled = !enabled;
      detail = enabled ? "waiting for basicEffect model" : "off (native models retained)";
    }
    down = key;
    mouseDown = mouse;
    zombie.ui.TextManager.instance.DrawString(
        zombie.ui.UIFont.Small,
        16,
        152,
        "3D Vulkan probe: "
            + (enabled ? "ON" : "OFF")
            + " | F11 / click | samples "
            + frames
            + " | "
            + detail,
        0.6,
        0.9,
        1,
        1);
  }

  public static void close() {
    if (closed) return;
    closed = true;
    if (executor != null) {
      executor.execute(
          () -> {
            if (device != null) {
              device.close();
              device = null;
            }
          });
      executor.shutdown();
    }
  }

  private ModelProbe() {}
}
