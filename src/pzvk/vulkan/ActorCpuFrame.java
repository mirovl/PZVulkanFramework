// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import zombie.core.Core;
import zombie.core.skinnedmodel.model.*;

/**
 * Independent geometry/material input for one basicEffect actor layer. The caller supplies an owned
 * image; generated skin/clothing images are NOT borrowed from GL.
 */
public record ActorCpuFrame(ActorCpuAssets.Geometry geometry, Material material, State state) {
  public Draw draw(Ref ownedImage) {
    return new Draw(geometry.mesh().ref, ownedImage, 0, geometry.mesh().vertices, material, state);
  }

  public static ActorCpuFrame capture(
      ModelSlotRenderData slot, ModelInstanceRenderData data, float highResDepth) {
    var core = Core.getInstance();
    return capture(
        slot,
        data,
        core.projectionMatrixStack.peek(),
        core.modelViewMatrixStack.peek(),
        highResDepth);
  }

  public static ActorCpuFrame capture(
      ModelSlotRenderData slot,
      ModelInstanceRenderData data,
      Matrix4fc projection,
      Matrix4fc view,
      float highResDepth) {
    if (data.model == null || data.modelInstance == null || slot.animPlayer == null)
      throw new IllegalArgumentException("Actor not ready");
    // Outlines, animal/vehicle materials and instanced shader contracts need separate adapters.
    if (data.model.effect == null
        || !"basicEffect".equals(data.model.effect.getName())
        || data.model.effect.isInstanced())
      throw new IllegalArgumentException("Unsupported actor shader");
    var mesh = ActorCpuAssets.get(data.model.mesh);
    if (mesh == null || mesh.skinned() == data.model.isStatic)
      throw new IllegalArgumentException(
          "Actor CPU mesh unavailable: "
              + data.model.name
              + " static="
              + data.model.isStatic
              + " snapshot="
              + (mesh == null ? "missing" : mesh.skinned())
              + " "
              + ActorCpuAssets.stats());
    float[] p = Material.defaults();
    new Matrix4f(projection).mul(view).get(p);
    if (mesh.skinned()) ActorPose.snapshot(data.matrixPalette, mesh.requiredBones()).put(p);
    else {
      float[] transform = new float[16];
      new Matrix4f(data.xfrm).transpose().get(transform);
      System.arraycopy(transform, 0, p, 16, 16);
    }
    p[992] = data.tintR;
    p[993] = data.tintG;
    p[994] = data.tintB;
    p[995] = slot.alpha;
    boolean unlit =
        data.ignoreLighting
            || slot.debugChunkState
            || zombie.debug.DebugOptions.instance.fboRenderChunk.nolighting.getValue();
    p[996] = unlit ? 1 : slot.ambientR * .45f;
    p[997] = unlit ? 1 : slot.ambientG * .45f;
    p[998] = unlit ? 1 : slot.ambientB * .45f;
    for (int i = 0; i < 5; i++) {
      var l = slot.effectLights[i];
      light(
          p,
          i,
          l.x,
          l.y,
          l.z,
          l.r,
          l.g,
          l.b,
          l.radius,
          slot.animPlayerAngle,
          slot.x,
          slot.y,
          slot.z);
    }
    p[1040] = slot.finalScale;
    p[1041] =
        data.modelInstance.parent == null
            ? data.modelInstance.targetDepth
            : data.modelInstance.parent.targetDepth;
    p[1042] = highResDepth;
    p[1047] = data.hue;
    p[1048] = 516;
    p[1049] = .01f;
    var texture = data.tex != null ? data.tex : data.model.tex;
    if (texture != null) {
      var uv = texture.getUVScale(new zombie.iso.Vector2());
      p[1044] = uv.x;
      p[1045] = uv.y;
    }
    int nativeCull =
        data.modelInstance.modelScript == null ? -1 : data.modelInstance.modelScript.cullFace;
    Cull cull =
        switch (nativeCull) {
          case -1, 1028 -> Cull.FRONT;
          case 0 -> Cull.NONE;
          case 1029 -> Cull.BACK;
          default -> throw new IllegalArgumentException("Unsupported actor cull mode");
        };
    return new ActorCpuFrame(
        mesh,
        new Material(p),
        new State(true, true, true, Stencil.OFF, true, true, false, Composite.NONE, cull));
  }

  static void light(
      float[] p,
      int index,
      float x,
      float y,
      float z,
      float r,
      float g,
      float b,
      float radius,
      float angle,
      float ox,
      float oy,
      float oz) {
    int dir = 1000 + index * 4, col = 1020 + index * 4;
    if (r + g + b == 0 || radius <= 0) {
      p[dir + 1] = 1;
      return;
    }
    var v = new org.lwjgl.util.vector.Vector3f(x, y, z);
    if (!Float.isNaN(angle)) {
      v.x -= ox;
      v.y -= oy;
      v.z -= oz;
    }
    float distance = v.length();
    if (distance < .0001f) v.set(0, 0, 1);
    else v.normalise();
    if (!Float.isNaN(angle)) {
      float vx = v.x, vy = v.y;
      float cos = org.joml.Math.cos(-angle), sin = org.joml.Math.sin(-angle);
      v.x = vx * cos - vy * sin;
      v.y = vx * sin + vy * cos;
    }
    float swap = v.y;
    v.y = v.z;
    v.z = swap;
    if (v.length() < .0001f) v.set(0, 1, 0);
    v.normalise();
    p[dir] = -v.x;
    p[dir + 1] = v.y;
    p[dir + 2] = v.z;
    float attenuation = Math.max(0, Math.min(1, 1 - distance / radius));
    p[col] = Math.max(0, Math.min(1, r * attenuation));
    p[col + 1] = Math.max(0, Math.min(1, g * attenuation));
    p[col + 2] = Math.max(0, Math.min(1, b * attenuation));
  }
}
