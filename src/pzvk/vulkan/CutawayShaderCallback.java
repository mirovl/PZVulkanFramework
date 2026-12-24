// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import zombie.core.opengl.Shader;
import zombie.iso.IsoGridSquare;
import zombie.tileDepth.CutawayAttachedShader;

/**
 * The pre-execution chunk interpreter cannot replay arbitrary Java shader callbacks. Stock
 * CircleStencil only restores the Core MVP; base Shader's callback is a no-op. Native Attached
 * restores units 0/1/2 and Core MVP. Uniform values remain fresh per capture, not cached.
 */
final class CutawayShaderCallback {
  private CutawayShaderCallback() {}

  static void require(String family, Shader shader) {
    if (!family.equals("CircleStencil") && !family.equals("CutawayAttached"))
      throw new UnsupportedOperationException("Unknown cutaway callback family " + family);
    if (shader == null || !family.equals(shader.getName()))
      throw new UnsupportedOperationException(family + " shader callback identity");
    Class<?> type = shader.getClass();
    if (type == Shader.class) return;
    if (family.equals("CircleStencil") && type == IsoGridSquare.CircleStencilShader.class) return;
    if (family.equals("CutawayAttached") && type == CutawayAttachedShader.class) return;
    throw new UnsupportedOperationException(
        family + " unsupported startRenderThread callback " + type.getName());
  }

  /**
   * Call only for a recorded StartShader, before its uniform setter chain. A bare active draw/live
   * adapter must retain the actual live uniform state.
   */
  static void resetSamplers(String family, Shader shader, int[] values) {
    require(family, shader);
    if (shader.getClass() != CutawayAttachedShader.class) return;
    if (values == null || values.length != 3)
      throw new UnsupportedOperationException(family + " callback sampler layout");
    values[0] = 0;
    values[1] = 1;
    values[2] = 2;
  }
}
