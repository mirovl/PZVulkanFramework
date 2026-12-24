// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.util.Arrays;
import org.joml.Matrix4f;
import org.joml.Matrix4fc;
import zombie.core.Core;
import zombie.core.skinnedmodel.advancedanimation.AnimatedModel;
import zombie.core.skinnedmodel.model.ModelInstance;
import zombie.core.textures.ColorInfo;
import zombie.iso.IsoGridSquare;

/**
 * CPU snapshot of the singular basicEffect path used by DeadBodyAtlas AnimatedModel. No GL source,
 * uniform or state reads. The caller owns texture resolution and raster state, including
 * AnimatedModel.StartCharacter's potentially separate alpha blend factors.
 */
public final class AnimatedBodyFrame {
  private AnimatedBodyFrame() {}

  public static ActorCpuFrame capture(AnimatedModel model, Object instanceData) {
    var core = Core.getInstance();
    return capture(
        model, instanceData, core.projectionMatrixStack.peek(), core.modelViewMatrixStack.peek());
  }

  public static ActorCpuFrame capture(
      AnimatedModel model, Object instanceData, Matrix4fc projection, Matrix4fc view) {
    if (model == null) throw new IllegalArgumentException("Animated body model missing");
    Object state = ItemCpuAssets.call(model, "stateInfoRender", new Class<?>[0]);
    boolean noLighting = zombie.debug.DebugOptions.instance.fboRenderChunk.nolighting.getValue();
    return capture(model, instanceData, projection, view, state, noLighting);
  }

  /** Explicit render-state overload also permits CPU fixtures without Core/SpriteRenderer/GL. */
  public static ActorCpuFrame capture(
      AnimatedModel model,
      Object instanceData,
      Matrix4fc projection,
      Matrix4fc view,
      Object stateInfo,
      boolean noLighting) {
    if (model == null
        || stateInfo == null
        || projection == null
        || view == null
        || instanceData == null
        || instanceData.getClass() != AnimatedModel.AnimatedModelInstanceRenderData.class)
      throw new IllegalArgumentException("Animated body render contract");
    var data = (AnimatedModel.AnimatedModelInstanceRenderData) instanceData;
    ModelInstance inst = data.modelInstance;
    if (inst == null || inst.model == null || inst.animPlayer == null)
      throw new IllegalArgumentException("Animated body instance not ready");
    var nativeModel = inst.model;
    if (nativeModel.effect == null
        || !"basicEffect".equals(nativeModel.effect.getName())
        || nativeModel.effect.isInstanced())
      throw new IllegalArgumentException(
          "Unsupported animated body shader: "
              + (nativeModel.effect == null
                  ? "null"
                  : nativeModel.effect.getName()
                      + " instanced="
                      + nativeModel.effect.isInstanced()));
    var geometry = ActorCpuAssets.get(nativeModel.mesh);
    if (geometry == null || geometry.skinned() == nativeModel.isStatic)
      throw new IllegalArgumentException("Animated body CPU mesh unavailable or incompatible");
    // The pinned stock basicEffect/static vertices declare DepthBias but never use it.
    // FoundationFrame has NO DepthBias slot (1046 is compositor intensity). Refuse a
    // nonzero bias rather than invent an ABI mapping or assume a modified shader ignores it.
    if (inst.depthBias != 0.0f)
      throw new IllegalArgumentException("Animated body nonzero DepthBias unsupported");
    var texture = inst.tex != null ? inst.tex : nativeModel.tex;
    if (texture == null) throw new IllegalArgumentException("Animated body texture missing");

    float[] p = Material.defaults();
    new Matrix4f(projection).mul(view).get(p);
    if (geometry.skinned()) ActorPose.snapshot(data.matrixPalette, geometry.requiredBones()).put(p);
    else {
      if (data.xfrm == null)
        throw new IllegalArgumentException("Animated body static transform missing");
      float[] transform = new float[16];
      new Matrix4f(data.xfrm).transpose().get(transform);
      System.arraycopy(transform, 0, p, 16, 16);
    }
    p[992] = inst.tintR * number(stateInfo, "tintR");
    p[993] = inst.tintG * number(stateInfo, "tintG");
    p[994] = inst.tintB * number(stateInfo, "tintB");
    p[995] = number(model, "alpha");
    ColorInfo ambient = (ColorInfo) ItemCpuAssets.field(model, "ambient");
    if (ambient == null) throw new IllegalArgumentException("Animated body ambient missing");
    p[996] = noLighting ? 1.0f : ambient.r * 0.45f;
    p[997] = noLighting ? 1.0f : ambient.g * 0.45f;
    p[998] = noLighting ? 1.0f : ambient.b * 0.45f;
    for (int i = 0; i < 5; i++) light(p, i, 0, 0, 0, 0, 0, 0, 0, Float.NaN, 0, 0, 0);
    if (!noLighting) {
      var lights = (IsoGridSquare.ResultLight[]) ItemCpuAssets.field(model, "lights");
      if (lights == null || lights.length != 5)
        throw new IllegalArgumentException("Animated body light array contract");
      float angle = number(data, "animPlayerAngle");
      float ox = number(model, "lightsOriginX"),
          oy = number(model, "lightsOriginY"),
          oz = number(model, "lightsOriginZ");
      for (int i = 0; i < lights.length; i++) {
        var l = lights[i];
        if (l == null) throw new IllegalArgumentException("Animated body light missing");
        if (l.radius > 0)
          light(
              p,
              i,
              l.x + 0.5f,
              l.y + 0.5f,
              l.z + 0.5f,
              l.r * 0.7f,
              l.g * 0.7f,
              l.b * 0.7f,
              l.radius,
              angle,
              ox,
              oy,
              oz);
      }
      if ((boolean) ItemCpuAssets.field(model, "outside")) {
        light(
            p,
            3,
            ox - 2.0f,
            oy - 2.0f,
            oz + 1.0f,
            ambient.r * 1.7f / 4.0f,
            ambient.g * 1.7f / 4.0f,
            ambient.b * 1.7f / 4.0f,
            5000.0f,
            angle,
            ox,
            oy,
            oz);
        light(
            p,
            4,
            ox + 2.0f,
            oy + 2.0f,
            oz + 1.0f,
            ambient.r * 1.7f / 4.0f,
            ambient.g * 1.7f / 4.0f,
            ambient.b * 1.7f / 4.0f,
            5000.0f,
            angle,
            ox,
            oy,
            oz);
      } else if ((boolean) ItemCpuAssets.field(model, "room")) {
        light(
            p,
            4,
            ox + 2.0f,
            oy + 2.0f,
            oz + 1.0f,
            ambient.r * 1.7f / 4.0f,
            ambient.g * 1.7f / 4.0f,
            ambient.b * 1.7f / 4.0f,
            5000.0f,
            angle,
            ox,
            oy,
            oz);
      }
    }
    p[1040] = number(model, "finalScale");
    p[1041] = inst.targetDepth;
    p[1042] = number(model, "highResDepthMultiplier"); // Explicit zero resets each snapshot.
    var uv = texture.getUVScale(new zombie.iso.Vector2());
    p[1044] = uv.x;
    p[1045] = uv.y;
    p[1047] = inst.hue;
    p[1048] = 516; // GL_GREATER, as DrawChar sets before DrawCharSingular.
    p[1049] = 0.01f;
    Cull cull =
        switch ((int) ItemCpuAssets.field(model, "cullFace")) {
          case 1028 -> Cull.FRONT;
          case 1029 -> Cull.BACK;
          default -> throw new IllegalArgumentException("Unsupported animated body cull mode");
        };
    return new ActorCpuFrame(
        geometry,
        new Material(p),
        new State(true, true, true, Stencil.OFF, true, true, false, Composite.NONE, cull));
  }

  private static float number(Object object, String name) {
    return ((Number) ItemCpuAssets.field(object, name)).floatValue();
  }

  private static void light(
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
    // Outdoor/room and no-lighting writes replace earlier lights, including their colour.
    Arrays.fill(p, 1000 + index * 4, 1004 + index * 4, 0.0f);
    Arrays.fill(p, 1020 + index * 4, 1024 + index * 4, 0.0f);
    ActorCpuFrame.light(p, index, x, y, z, r, g, b, radius, angle, ox, oy, oz);
  }
}
