// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;

import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Immutable two-sided S8 state; unsupported state is never discarded. */
final class WorldStencil {
  static long captured;
  static Boolean exportSupported;
  static long checkedPhysical;
  static boolean checkedFormat;

  static boolean enabled() {
    return OwnedWorldSession.enabled() && Boolean.getBoolean("pz.vulkan.worldStencil");
  }

  static boolean exportSupported() {
    if (exportSupported == null) {
      boolean found = false;
      for (int i = 0, n = glGetInteger(GL_NUM_EXTENSIONS); i < n; i++)
        found |= "GL_ARB_shader_stencil_export".equals(glGetStringi(GL_EXTENSIONS, i));
      exportSupported = found;
    }
    return exportSupported;
  }

  static boolean formatSupported(VkPhysicalDevice physical) {
    if (checkedPhysical != physical.address()) {
      try (var s = MemoryStack.stackPush()) {
        var p = VkFormatProperties.calloc(s);
        vkGetPhysicalDeviceFormatProperties(physical, VK_FORMAT_D32_SFLOAT_S8_UINT, p);
        int required = VK_FORMAT_FEATURE_DEPTH_STENCIL_ATTACHMENT_BIT | 0x4000 | 0x8000;
        checkedFormat = (p.optimalTilingFeatures() & required) == required;
        checkedPhysical = physical.address();
      }
    }
    return checkedFormat;
  }

  static boolean op(int v) {
    return v == 7680 || v == 0 || v == 7681 || v == 7682 || v == 7683 || v == 5386 || v == 34055
        || v == 34056;
  }

  static void valid(SceneFrame.Stencil value) {
    if (value == null) return;
    if (value.front() == null || value.back() == null)
      throw new IllegalArgumentException("Stencil missing face");
    for (var f : new SceneFrame.StencilFace[] {value.front(), value.back()})
      if (f.func() < 512
          || f.func() > 519
          || f.ref() < 0
          || f.ref() > 255
          || f.compareMask() < 0
          || f.compareMask() > 255
          || f.writeMask() < 0
          || f.writeMask() > 255
          || !op(f.fail())
          || !op(f.depthFail())
          || !op(f.pass())) throw new IllegalArgumentException("Stencil S8 state outside contract");
  }

  private static SceneFrame.StencilFace face(boolean back) {
    return new SceneFrame.StencilFace(
        glGetInteger(back ? GL_STENCIL_BACK_FUNC : GL_STENCIL_FUNC),
        glGetInteger(back ? GL_STENCIL_BACK_REF : GL_STENCIL_REF) & 255,
        glGetInteger(back ? GL_STENCIL_BACK_VALUE_MASK : GL_STENCIL_VALUE_MASK) & 255,
        glGetInteger(back ? GL_STENCIL_BACK_WRITEMASK : GL_STENCIL_WRITEMASK) & 255,
        glGetInteger(back ? GL_STENCIL_BACK_FAIL : GL_STENCIL_FAIL),
        glGetInteger(back ? GL_STENCIL_BACK_PASS_DEPTH_FAIL : GL_STENCIL_PASS_DEPTH_FAIL),
        glGetInteger(back ? GL_STENCIL_BACK_PASS_DEPTH_PASS : GL_STENCIL_PASS_DEPTH_PASS));
  }

  private static boolean inert(SceneFrame.StencilFace f) {
    return f.func() == GL_ALWAYS
        && (f.writeMask() == 0
            || f.fail() == GL_KEEP && f.depthFail() == GL_KEEP && f.pass() == GL_KEEP);
  }

  static SceneFrame.Stencil read() {
    if (!glIsEnabled(GL_STENCIL_TEST) || glGetInteger(GL_STENCIL_BITS) == 0) return null;
    var value = new SceneFrame.Stencil(face(false), face(true));
    valid(value);
    return inert(value.front()) && inert(value.back()) ? null : value;
  }

  static SceneFrame.Stencil capture() {
    var value = read();
    if (value == null) return null;
    if (!enabled()) throw new IllegalArgumentException("World active stencil disabled");
    LiveActorMaterials.start();
    if (!exportSupported() || !formatSupported(LiveActorMaterials.gpu.physical))
      throw new IllegalArgumentException("World stencil transfer unavailable");
    captured++;
    return value;
  }

  static SceneFrame.Stencil pipeline(SceneFrame.Stencil s) {
    if (s == null) return null;
    return new SceneFrame.Stencil(pipeline(s.front()), pipeline(s.back()));
  }

  private static SceneFrame.StencilFace pipeline(SceneFrame.StencilFace f) {
    return new SceneFrame.StencilFace(f.func(), 0, 0, 0, f.fail(), f.depthFail(), f.pass());
  }
}
