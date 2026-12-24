// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.nio.*;
import java.util.*;
import zombie.core.skinnedmodel.model.*;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.textures.*;

/** Vehicle CPU geometry and complete native material into the shared owned world destination. */
public final class OwnedVehicleScene {
  static ModelInstanceRenderData scope;
  static volatile long accepted;
  static long rejected;
  static final Map<String, Long> reasons = new LinkedHashMap<>();

  public static void begin(ModelInstanceRenderData data) {
    if (!OwnedVboScene.enabled()) return;
    if (scope != null) throw new IllegalStateException("Nested vehicle producer");
    scope = data;
  }

  public static void end() {
    scope = null;
  }

  private static synchronized void countRejection(String reason) {
    rejected++;
    if (reasons.size() < 24 || reasons.containsKey(reason)) reasons.merge(reason, 1L, Long::sum);
  }

  static boolean reject(String s) {
    countRejection(s);
    ActorBatchSession.boundary("vehicle rejected");
    return false;
  }

  public static boolean draw(ModelMesh mesh, Shader shader) {
    if (scope == null || !OwnedVboScene.enabled() || OwnedWorldSession.busy) return false;
    try {
      if (shader == null
          || !shader.isStatic()
          || shader.isInstanced()
          || !shader.getName().startsWith("vehicle")
          || shader.getName().contains("wireframe"))
        throw new IllegalArgumentException("Vehicle shader contract");
      var geometry = ActorCpuAssets.get(mesh);
      if (geometry == null || geometry.skinned())
        throw new IllegalArgumentException("Vehicle CPU mesh absent/skinned");
      int id = shader.getID();
      if (glGetInteger(GL_CURRENT_PROGRAM) != id)
        throw new IllegalArgumentException("Vehicle inactive shader");
      var state = new WorldSceneState();
      if (state.sw == 0 || state.sh == 0) return true;
      var program = WorldPrograms.get(id, false);
      var material = new SceneFrame.Material();
      program.capture(id, material, true);
      material.nativeTextures = new Object[program.samplers.size()];
      var bytes = ByteBuffer.allocate(geometry.mesh().bytes()).order(ByteOrder.nativeOrder());
      geometry.mesh().copyTo(bytes);
      bytes.flip();
      var inst = scope.modelInstance;
      Object parent = inst instanceof VehicleSubModelInstance ? inst.parent : inst;
      var pose = new SceneFrame.Material();
      for (var u : program.uniforms)
        if (u.name().equals("ModelViewProjection") || u.name().equals("transform"))
          System.arraycopy(
              material.values,
              u.offset() / 4,
              pose.values,
              u.name().equals("transform") ? 16 : 0,
              16);
      var region =
          ModelRegion.select(
              ActorBounds.snapshot(bytes, false),
              pose,
              state.vx,
              state.vy,
              state.vw,
              state.vh,
              state.w,
              state.h);
      if (region == null) return true;
      try (var frame = new SceneFrame(region.width(), region.height(), bytes)) {
        ActorSceneImage first = null;
        for (int i = 0; i < program.samplers.size(); i++) {
          String name = program.samplers.get(i);
          var shape = NativeModelTexture.capture(id, name);
          if (shape == null) continue;
          Texture texture =
              switch (name) {
                case "Texture" -> scope.tex != null ? scope.tex : scope.model.tex;
                case "TextureReflectionA" ->
                    (Texture) zombie.iso.sprite.SkyBox.getInstance().getTextureCurrent();
                case "TextureReflectionB" ->
                    (Texture) zombie.iso.sprite.SkyBox.getInstance().getTexturePrev();
                case "Texture0" -> ((ModelInstance) parent).tex;
                case "TextureRust" -> (Texture) ItemCpuAssets.field(parent, "textureRust");
                case "TextureMask" -> (Texture) ItemCpuAssets.field(parent, "textureMask");
                case "TextureLights" -> (Texture) ItemCpuAssets.field(parent, "textureLights");
                case "TextureDamage1Overlay" ->
                    (Texture) ItemCpuAssets.field(parent, "textureDamage1Overlay");
                case "TextureDamage1Shell" ->
                    (Texture) ItemCpuAssets.field(parent, "textureDamage1Shell");
                case "TextureDamage2Overlay" ->
                    (Texture) ItemCpuAssets.field(parent, "textureDamage2Overlay");
                case "TextureDamage2Shell" ->
                    (Texture) ItemCpuAssets.field(parent, "textureDamage2Shell");
                default -> null;
              };
          if (texture == null)
            throw new IllegalArgumentException("Vehicle dynamic/unknown source " + name);
          ActorSceneImage image;
          try {
            image = WorldSources.image(texture.getTextureId(), shape);
            if (i == 0 && RenderSettings.pixelModels()) image = image.nearest();
          } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(
                shader.getName() + "/" + name + ": " + e.getMessage());
          }
          if (first == null) first = image;
          Object key = image.key();
          material.nativeTextures[i] = key;
          frame.textures.put(key, image);
        }
        if (!program.samplers.isEmpty() && first == null)
          throw new IllegalArgumentException("Vehicle sources absent");
        for (int i = 0; i < material.nativeTextures.length; i++)
          if (material.nativeTextures[i] == null) material.nativeTextures[i] = first.key();
        Object key = material.nativeTextures.length == 0 ? null : material.nativeTextures[0];
        frame.draws.add(
            new SceneFrame.Draw(
                0,
                geometry.mesh().vertices,
                key,
                state.state,
                material,
                state.cull,
                state.front,
                state.stencil));
        String kind = shader.getName().equals("vehiclewheel") ? "vehiclewheel" : "vehicle";
        boolean result =
            state.submit(
                frame,
                kind,
                region.x(),
                region.y(),
                RenderSettings.pixelModels() && state.state.colorMask() == 15);
        if (result) accepted++;
        else countRejection("Vehicle world packet not admitted");
        return result;
      }
    } catch (IllegalArgumentException | UnsupportedOperationException e) {
      return reject(e.getMessage());
    } catch (Exception e) {
      throw new IllegalStateException("Vehicle source capture failed before admission", e);
    }
  }

  static synchronized String stats() {
    return "vehicleOwned="
        + accepted
        + " vehicleRejected="
        + rejected
        + " vehicleReasons="
        + reasons;
  }
}
