// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import org.joml.Vector3f;
import org.joml.Vector3fc;

/** Explicit CPU contract for WorldItemAtlas's basic static material; no shader/GL reads. */
public final class ItemAtlasMaterial {
  public static final State STATE = new State(true, true, true, Stencil.OFF, true, true);

  public static Material make(
      Matrix4fc projection,
      Matrix4fc modelView,
      Matrix4fc itemTransform,
      Matrix4fc partTransform,
      Vector3fc angle,
      Vector3fc ambient,
      Vector3fc tint,
      float hue,
      int w,
      int h,
      int offsetX,
      int offsetY,
      float uvX,
      float uvY) {
    float[] v = Material.defaults();
    Matrix4f world = new Matrix4f(modelView).mul(new Matrix4f(itemTransform).invert());
    // Keep the native matrix arithmetic; shift the viewport instead of baking a crop matrix
    // into the projection, which changes depth ties on overlapping thin item surfaces.
    new Matrix4f(projection).mul(world).get(v);
    Matrix4f transform = new Matrix4f(itemTransform);
    if (partTransform != null) transform.mul(partTransform);
    float[] m = new float[16];
    transform.get(m);
    System.arraycopy(m, 0, v, 16, 16);
    v[992] = tint.x();
    v[993] = tint.y();
    v[994] = tint.z();
    v[995] = 1;
    v[996] = ambient.x() * .4f;
    v[997] = ambient.y() * .4f;
    v[998] = ambient.z() * .4f;
    Vector3f light = new Vector3f(0, 5, -2).rotateY((float) Math.toRadians(angle.y()));
    float distance = light.length();
    light.normalize();
    v[1016] = -light.x;
    v[1017] = light.y;
    v[1018] = light.z;
    float attenuation = Math.max(0, Math.min(1, 1 - distance / 5000f)) * .375f;
    v[1036] = ambient.x() * attenuation;
    v[1037] = ambient.y() * attenuation;
    v[1038] = ambient.z() * attenuation;
    v[1047] = hue;
    v[1044] = uvX;
    v[1045] = uvY;
    return new Material(v);
  }
}
