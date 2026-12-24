// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL14.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import java.util.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import zombie.core.skinnedmodel.model.VertexBufferObject;
import zombie.core.skinnedmodel.shader.Shader;

/** Specialized instanced models translated to Vulkan using the installed shader program. */
public final class InstancedModels {
  private static ModelInterop context;
  private static boolean failed;
  private static long draws, fallbacks, nextReport, nextAudit, instances;
  private static final Map<String, Long> reasons = new TreeMap<>();
  private static final boolean AUDIT = Boolean.getBoolean("pz.vulkan.modelAudit");

  private record Audit(
      ModelInterop.Slot slot,
      int destination,
      int x,
      int y,
      int width,
      int height,
      String shader) {}

  private static Audit audit;
  private static java.lang.reflect.Field dataField;
  private static int white;

  static String status() {
    return "instanceBatches="
        + draws
        + " instances="
        + instances
        + " instanceFallbacks="
        + fallbacks
        + (failed ? " instancePathStopped" : "");
  }

  static boolean supports(Shader shader) {
    return shader != null && shader.isInstanced() && shader.getName().equals("basicEffect");
  }

  public static boolean draw(VertexBufferObject model, Shader shader, int count) {
    if (!DirectModels.isEnabled()
        || !MenuBridge.ownsRenderer()
        || failed
        || !supports(shader)
        || zombie.debug.DebugOptions.instance.debugDrawSkipVboDraw.getValue())
      return WorldPresenter.skipUnsupportedModel("instanced model path unavailable");
    if (!WorldPresenter.sharedInteropSubmissionsAllowed()) return false;
    if (count < 1 || count > 128) return fallback("instance count");
    if (AUDIT && System.nanoTime() < nextAudit) return false;
    DirectModels.flushPending();
    if (!DirectModels.allowRoundTrip()) return fallback("frame round-trip budget");
    try (MemoryStack s = MemoryStack.stackPush()) {
      if (!ModelInterop.supported()) return fallback("GPU sharing unavailable");
      int program = shader.getID();
      if (glGetInteger(GL_CURRENT_PROGRAM) != program) return fallback("inactive shader");
      NativeModelProgram translated = NativeModelProgram.get(program);
      if (!translated.instanced) return fallback("instance shader layout");
      var data = instanceData(shader, count);
      if (glIsEnabled(GL_POLYGON_OFFSET_FILL)
          || glIsEnabled(GL_COLOR_LOGIC_OP)
          || glGetInteger(GL_SAMPLES) > 1) return fallback("unsupported raster state");
      var vp = s.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, vp);
      int vx = vp.get(0), vy = vp.get(1), vw = vp.get(2), vh = vp.get(3);
      if (vw < 1 || vh < 1 || vw > 8192 || vh > 8192) return fallback("viewport budget");
      var range = s.mallocFloat(2);
      glGetFloatv(GL_DEPTH_RANGE, range);
      if (range.get(0) != 0 || range.get(1) != 1) return fallback("depth range");
      int destination = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
      var depth = DirectModels.depthTarget(destination);
      if (DirectModels.srgbDrawTarget(destination)) return fallback("sRGB target");
      if (destination == 0
          && depth.format() != DirectModels.defaultFramebufferDepthFormat()
          && glIsEnabled(GL_STENCIL_TEST)
          && glGetInteger(GL_STENCIL_BITS) > 0)
        return fallback("default framebuffer stencil bridge");
      var mesh = DirectModels.mesh(model, shader.isStatic());
      var region =
          region(mesh.bounds(), data, shader, count, vx, vy, vw, vh, depth.width(), depth.height());
      if (region == null)
        return WorldPresenter.skipUnsupportedModel("instanced region outside target");
      if ((long) region.width() * region.height() > 4194304) return fallback("region budget");
      if (translated.samplers.size() != 1
          || !translated.samplerTypes.get(0).equals("sampler2DArray"))
        return fallback("instance samplers");
      var texture = NativeModelTexture.capture(program, translated.samplers.get(0), true);
      if (texture == null) return fallback("instance array unavailable");
      // A separate 2D placeholder keeps the existing basic/vehicle descriptor sets compatible.
      if (white == 0) {
        int old = glGetInteger(GL_TEXTURE_BINDING_2D);
        try {
          white = glGenTextures();
          glBindTexture(GL_TEXTURE_2D, white);
          glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, 1, 1, 0, GL_RGBA, GL_UNSIGNED_BYTE, s.ints(-1));
          glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
          glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        } finally {
          glBindTexture(GL_TEXTURE_2D, old);
        }
      }
      var first = new NativeModelTexture(white, 1, 1, 1, false, false, false, false);
      var extra = new NativeModelTexture[] {texture};
      if (context == null) {
        context = ModelInterop.acquireShared();
        MenuBridge.log("Instanced models joined shared Vulkan device: " + context.name);
      }
      var slot =
          context.acquire(
              region.width(),
              region.height(),
              depth.format(),
              first.width(),
              first.height(),
              first.levels(),
              extra);
      if (slot == null) return fallback("instanced model slots busy/budget");
      try (SceneFrame frame = new SceneFrame(region.width(), region.height(), mesh.data())) {
        var material = new SceneFrame.Material();
        translated.capture(program, material);
        material.nativeTextures = new Object[] {NativeModelTexture.KEYS[1]};
        material.instanceData = data;
        material.instanceCount = count;
        material.values[1024] = (float) vw / region.width();
        material.values[1025] = (float) vh / region.height();
        material.values[1026] = (2f * (vx - region.x()) + vw - region.width()) / region.width();
        material.values[1027] = (2f * (vy - region.y()) + vh - region.height()) / region.height();
        int equation = glGetInteger(GL_BLEND_EQUATION_RGB);
        if (equation != glGetInteger(GL_BLEND_EQUATION_ALPHA))
          return fallback("separate blend equations");
        int mask = 0;
        var colorMask = s.malloc(4);
        glGetBooleanv(GL_COLOR_WRITEMASK, colorMask);
        for (int i = 0; i < 4; i++) if (colorMask.get(i) != 0) mask |= 1 << i;
        var state =
            new TileFrame.State(
                glIsEnabled(GL_BLEND),
                glGetInteger(GL_BLEND_SRC_RGB),
                glGetInteger(GL_BLEND_DST_RGB),
                glGetInteger(GL_BLEND_SRC_ALPHA),
                glGetInteger(GL_BLEND_DST_ALPHA),
                equation,
                mask,
                glIsEnabled(GL_DEPTH_TEST),
                glGetBoolean(GL_DEPTH_WRITEMASK),
                glGetInteger(GL_DEPTH_FUNC),
                false);
        SceneFrame.Stencil stencil = null;
        if (glIsEnabled(GL_STENCIL_TEST) && glGetInteger(GL_STENCIL_BITS) > 0) {
          if (depth.format() != GL_DEPTH24_STENCIL8 && depth.format() != GL_DEPTH32F_STENCIL8)
            return fallback("separate stencil");
          stencil = new SceneFrame.Stencil(stencil(false), stencil(true));
        }
        int cull = 0;
        if (glIsEnabled(GL_CULL_FACE)) {
          int face = glGetInteger(GL_CULL_FACE_MODE);
          cull = face == GL_FRONT ? 1 : face == GL_BACK ? 2 : 3;
        }
        int left = vx, bottom = vy, right = vx + vw, top = vy + vh;
        if (glIsEnabled(GL_SCISSOR_TEST)) {
          var box = s.mallocInt(4);
          glGetIntegerv(GL_SCISSOR_BOX, box);
          left = Math.max(left, box.get(0));
          bottom = Math.max(bottom, box.get(1));
          right = Math.min(right, box.get(0) + box.get(2));
          top = Math.min(top, box.get(1) + box.get(3));
        }
        frame.sx = Math.max(0, left - region.x());
        frame.sy = Math.max(0, bottom - region.y());
        frame.sw = Math.max(0, Math.min(region.width(), right - region.x()) - frame.sx);
        frame.sh = Math.max(0, Math.min(region.height(), top - region.y()) - frame.sy);
        if (frame.sw <= 0 || frame.sh <= 0) return false;
        frame.draws.add(
            new SceneFrame.Draw(
                0,
                mesh.count(),
                NativeModelTexture.KEYS[0],
                state,
                material,
                cull,
                glGetInteger(GL_FRONT_FACE) == GL_CCW ? 1 : 0,
                stencil));
        slot.prepare(
            frame,
            depth.format(),
            first.width(),
            first.height(),
            first.levels(),
            first.minLinear(),
            first.magLinear(),
            first.mipLinear(),
            first.repeat(),
            extra);
        int output =
            WorldPresenter.modelDestination(
                destination, depth.width(), depth.height(), depth.format());
        slot.render(
            frame,
            output,
            first.id(),
            region.x(),
            region.y(),
            Arrays.stream(extra).mapToInt(NativeModelTexture::id).toArray());
        if (AUDIT) {
          audit =
              new Audit(
                  slot,
                  destination,
                  region.x(),
                  region.y(),
                  region.width(),
                  region.height(),
                  shader.getName() + "/instances=" + count);
          nextAudit = System.nanoTime() + 250_000_000L;
          return false;
        }
        slot.target.copyOut(output, region.x(), region.y());
        WorldPresenter.modelWritten(destination, output);
        DirectModels.noteRoundTrip();
        draws++;
        instances += count;
        report();
        return true;
      }
    } catch (UnsupportedOperationException e) {
      return fallback(e.getMessage());
    } catch (Throwable e) {
      failed = true;
      MenuBridge.log("Instanced model path disabled: " + e);
      e.printStackTrace();
      return WorldPresenter.skipUnsupportedModel("instanced error " + e.getClass().getSimpleName());
    }
  }

  static java.nio.ByteBuffer instanceData(Shader shader, int count) throws Exception {
    var buffer = shader.instancedData;
    if (buffer == null || buffer.GetBufferID() <= 0)
      throw new UnsupportedOperationException("instance buffer absent");
    if (GL30.glGetIntegeri(GL43.GL_SHADER_STORAGE_BUFFER_BINDING, buffer.GetBinding())
        != buffer.GetBufferID()) throw new UnsupportedOperationException("instance buffer binding");
    if (dataField == null) {
      dataField = zombie.core.rendering.ShaderBuffer.class.getDeclaredField("data");
      dataField.setAccessible(true);
    }
    var source = (java.nio.ByteBuffer) dataField.get(buffer);
    int stride = buffer.GetBufferData().GetSize();
    long bytes = (long) count * stride;
    if (source == null
        || stride < 16
        || stride % 16 != 0
        || bytes > 1048576
        || bytes > source.capacity())
      throw new UnsupportedOperationException("instance snapshot budget");
    return source
        .duplicate()
        .order(java.nio.ByteOrder.nativeOrder())
        .position(0)
        .limit((int) bytes)
        .slice()
        .order(java.nio.ByteOrder.nativeOrder());
  }

  private static ModelRegion.Rect region(
      float[] bounds,
      java.nio.ByteBuffer data,
      Shader shader,
      int count,
      int x,
      int y,
      int w,
      int h,
      int fw,
      int fh) {
    var layout = shader.instancedData.GetBufferData();
    int stride = layout.GetSize();
    var mvp = layout.parameters.get("mvp");
    var transform = layout.parameters.get("transform");
    if (mvp == null
        || transform == null
        || mvp.offset < 0
        || transform.offset < 0
        || mvp.offset + 64 > stride
        || transform.offset + 64 > stride)
      throw new UnsupportedOperationException("instance transform layout");
    int left = Integer.MAX_VALUE, bottom = left, right = 0, top = 0;
    var pose = new SceneFrame.Material();
    var bones = layout.parameters.get("MatrixPalette");
    if (!shader.isStatic()
        && (bones == null || bones.offset < 0 || bones.offset + 60 * 64 > stride))
      throw new UnsupportedOperationException("instance bone layout");
    for (int n = 0; n < count; n++) {
      for (int i = 0; i < 16; i++) {
        float a = data.getFloat(n * stride + mvp.offset + i * 4),
            b = data.getFloat(n * stride + transform.offset + i * 4);
        if (!Float.isFinite(a) || !Float.isFinite(b))
          throw new UnsupportedOperationException("nonfinite instance transform");
        pose.values[i] = a;
        pose.values[16 + i] = b;
      }
      if (!shader.isStatic()) {
        pose.skinned();
        float[] model = Arrays.copyOfRange(pose.values, 16, 32);
        var combined =
            new org.joml.Matrix4f().set(pose.values).mul(new org.joml.Matrix4f().set(model));
        combined.get(pose.values);
        for (int i = 0; i < 60 * 16; i++) {
          float value = data.getFloat(n * stride + bones.offset + i * 4);
          if (!Float.isFinite(value))
            throw new UnsupportedOperationException("nonfinite instance bone");
          pose.values[32 + i] = value;
        }
      }
      var region = ModelRegion.select(bounds, pose, x, y, w, h, fw, fh);
      if (region == null) continue;
      left = Math.min(left, region.x());
      bottom = Math.min(bottom, region.y());
      right = Math.max(right, region.x() + region.width());
      top = Math.max(top, region.y() + region.height());
    }
    if (left == Integer.MAX_VALUE) return null;
    int rw = Math.min(fw, Math.max(1, SharedModelTarget.allocationExtent(right - left))),
        rh = Math.min(fh, Math.max(1, SharedModelTarget.allocationExtent(top - bottom)));
    return new ModelRegion.Rect(Math.min(left, fw - rw), Math.min(bottom, fh - rh), rw, rh);
  }

  private static SceneFrame.StencilFace stencil(boolean back) {
    return new SceneFrame.StencilFace(
        glGetInteger(back ? GL_STENCIL_BACK_FUNC : GL_STENCIL_FUNC),
        glGetInteger(back ? GL_STENCIL_BACK_REF : GL_STENCIL_REF),
        glGetInteger(back ? GL_STENCIL_BACK_VALUE_MASK : GL_STENCIL_VALUE_MASK),
        glGetInteger(back ? GL_STENCIL_BACK_WRITEMASK : GL_STENCIL_WRITEMASK),
        glGetInteger(back ? GL_STENCIL_BACK_FAIL : GL_STENCIL_FAIL),
        glGetInteger(back ? GL_STENCIL_BACK_PASS_DEPTH_FAIL : GL_STENCIL_PASS_DEPTH_FAIL),
        glGetInteger(back ? GL_STENCIL_BACK_PASS_DEPTH_PASS : GL_STENCIL_PASS_DEPTH_PASS));
  }

  private static boolean fallback(String why) {
    fallbacks++;
    reasons.merge(why, 1L, Long::sum);
    report();
    return WorldPresenter.skipUnsupportedModel("instanced: " + why);
  }

  private static void report() {
    if (System.nanoTime() > nextReport) {
      nextReport = System.nanoTime() + 10_000_000_000L;
      MenuBridge.log(
          "Vulkan instanced models draws="
              + draws
              + " fallback="
              + fallbacks
              + " reasons="
              + reasons);
    }
  }

  public static void auditNative() {
    if (audit == null) return;
    var a = audit;
    audit = null;
    byte[] nativePixels = DirectModels.readColor(a.destination, a.x, a.y, a.width, a.height),
        vk = DirectModels.readColor(a.slot.target.fbo, 0, 0, a.width, a.height);
    int bad = 0, max = 0;
    for (int i = 0; i < vk.length; i++) {
      int d = Math.abs((vk[i] & 255) - (nativePixels[i] & 255));
      max = Math.max(max, d);
      if (d > 3) bad++;
    }
    float[] nativeDepth = DirectModels.readDepth(a.destination, a.x, a.y, a.width, a.height),
        vkDepth = DirectModels.readDepth(a.slot.target.fbo, 0, 0, a.width, a.height);
    int badDepth = 0;
    for (int i = 0; i < vkDepth.length; i++)
      if (Math.abs(nativeDepth[i] - vkDepth[i]) > 3f / 65535) badDepth++;
    MenuBridge.log(
        "INSTANCED MODEL ORACLE "
            + a.shader
            + " "
            + a.width
            + "x"
            + a.height
            + " badChannels="
            + bad
            + " max="
            + max
            + " badDepth="
            + badDepth);
  }

  static void close() {
    if (context != null) {
      context.close();
      context = null;
    }
    if (white != 0) {
      glDeleteTextures(white);
      white = 0;
    }
    report();
  }
}
