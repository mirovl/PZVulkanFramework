// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.nio.FloatBuffer;

/** A render-frame pose, never an AnimationPlayer/FloatBuffer retained across threads. */
public final class ActorPose {
  private final float[] matrices;
  public final int bones;

  private ActorPose(float[] matrices, int bones) {
    this.matrices = matrices;
    this.bones = bones;
  }

  public static ActorPose snapshot(FloatBuffer palette, int requiredBones) {
    if (palette == null
        || palette.remaining() == 0
        || palette.remaining() % 16 != 0
        || palette.remaining() > 60 * 16)
      throw new IllegalArgumentException("Actor palette must contain 1..60 complete matrices");
    int count = palette.remaining() / 16;
    if (requiredBones < 0 || requiredBones > count)
      throw new IllegalArgumentException("Actor pose does not cover mesh bones");
    var source = palette.duplicate();
    float[] out = new float[count * 16];
    int start = source.position();
    // The native renderer uploads this CPU palette with transpose=true.
    for (int bone = 0; bone < count; bone++)
      for (int col = 0; col < 4; col++)
        for (int row = 0; row < 4; row++) {
          float value = source.get(start + bone * 16 + row * 4 + col);
          if (!Float.isFinite(value)) throw new IllegalArgumentException("Nonfinite actor pose");
          out[bone * 16 + col * 4 + row] = value;
        }
    return new ActorPose(out, count);
  }

  void put(float[] material) {
    if (material.length != PARAM_FLOATS)
      throw new IllegalArgumentException("Actor material layout");
    System.arraycopy(matrices, 0, material, 32, matrices.length);
    material[1043] = 1;
  }
}
