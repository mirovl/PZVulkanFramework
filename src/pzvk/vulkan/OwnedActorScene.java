// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static pzvk.vulkan.FoundationFrame.*;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import org.lwjgl.system.*;
import zombie.core.skinnedmodel.model.*;

/**
 * CPU game-data producer for supported actor layers. No GL mesh, uniform or source-image reads. GL
 * calls below describe ONLY the still-legacy destination and its raster contract.
 */
public final class OwnedActorScene {
  static ActorBufferedScene bridge;
  static ActorSpriteCache sprites;
  public static long spriteDraws;
  static boolean failed;
  public static long accepted, fallbacks, sourceUploads;
  static String reason = "not started";
  private static final Map<String, Long> rejectionReasons = new LinkedHashMap<>();

  private record Source(Ref ref, int bytes) {}

  private static final LinkedHashMap<String, Source> sources = new LinkedHashMap<>(32, .75f, true);
  private static final long[] generations = new long[32];
  private static final Map<ActorCpuAssets.Geometry, float[]> bounds = new WeakHashMap<>();

  public static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.stage3Validation")
        && Boolean.getBoolean("pz.vulkan.ownedActorScene");
  }

  public static String stats() {
    return "sceneDraws="
        + accepted
        + " fallbacks="
        + fallbacks
        + " pngUploads="
        + sourceUploads
        + " pngCached="
        + sources.size()
        + " rejectionReasons="
        + rejectionReasons
        + " "
        + ActorBatchSession.stats()
        + " spriteDraws="
        + spriteDraws
        + " "
        + (sprites == null ? "" : sprites.stats())
        + " reason="
        + reason;
  }

  static boolean fallback(String s) {
    ActorBatchSession.boundary("native fallback");
    reason = s;
    fallbacks++;
    if (rejectionReasons.size() >= 16 && !rejectionReasons.containsKey(s)) s = "other";
    rejectionReasons.merge(s, 1L, Long::sum);
    return false;
  }

  static FoundationResources.Sampled image(zombie.core.textures.Texture texture) throws Exception {
    Ref ref = LiveActorMaterials.owned(texture);
    if (ref != null)
      return (FoundationResources.Sampled) LiveActorMaterials.gpu.resources.get(ref.key());
    if (texture == null
        || texture instanceof zombie.core.textures.SmartTexture
        || texture.getName() == null) throw new IllegalArgumentException("appearance not owned");
    String file = texture.getName().replace('\\', '/');
    if (!file.endsWith(".png")) file += ".png";
    if (!file.startsWith("media/") && !Path.of(file).isAbsolute()) file = "media/textures/" + file;
    Path path =
        Path.of(zombie.ZomboidFileSystem.instance.getString(file)).toAbsolutePath().normalize();
    int max =
        zombie.core.Core.getInstance()
            .getMaxTextureSizeFromFlags(
                zombie.core.skinnedmodel.ModelManager.instance.getTextureFlags());
    String key =
        path
            + "#"
            + max
            + "#"
            + RenderSettings.pixelModels()
            + "#"
            + Files.size(path)
            + "#"
            + Files.getLastModifiedTime(path);
    Source src = sources.get(key);
    if (src == null) {
      ActorBatchSession.boundary("PNG source revision");
      var changes = new ArrayList<Change>();
      int index = sources.size();
      long replacing = 0;
      if (sources.size() == 32) {
        String victim = sources.keySet().iterator().next();
        Source old = sources.get(victim);
        index = Integer.parseInt(old.ref.asset().substring("actor-png-".length()));
        changes.add(new Delete(old.ref));
        replacing = old.bytes;
      }
      ref = new Ref(Kind.TEXTURE, "actor-png-" + index, ++generations[index]);
      var image = ItemPng.source(ref, path, max, !RenderSettings.pixelModels()).texture();
      if (sources.values().stream().mapToLong(Source::bytes).sum() - replacing + image.bytes()
          > 32L * 1024 * 1024) throw new IllegalArgumentException("actor PNG byte budget");
      changes.add(image);
      var ticket = LiveActorMaterials.queue.submit(new FoundationFrame(changes, List.of()));
      if (ticket == null) throw new IllegalStateException("Actor upload queue full");
      LiveActorMaterials.gpu.pump();
      LiveActorMaterials.gpu.awaitIdle();
      if (ticket.status != FoundationQueue.Status.COMPLETE)
        throw new IllegalStateException("Actor upload failed: " + ticket.error);
      if (sources.size() == 32) sources.remove(sources.keySet().iterator().next());
      src = new Source(ref, image.bytes());
      sources.put(key, src);
      sourceUploads++;
    }
    return (FoundationResources.Sampled) LiveActorMaterials.gpu.resources.get(src.ref.key());
  }

  public static boolean draw(ModelSlotRenderData slot, ModelInstanceRenderData data) {
    if (!enabled() || failed || ItemMigrationSafety.quarantined()) return false;
    if (slot.alpha < .01f
        || slot.animPlayer == null
        || zombie.debug.DebugOptions.instance.character.debug.render.skipCharacters.getValue())
      return false;
    if (zombie.core.Core.debug
        && (zombie.debug.DebugOptions.instance.model.render.wireframe.getValue()
            || zombie.debug.DebugOptions.instance.debugDrawSkipDrawNonSkinnedModel.getValue()))
      return false;
    ActorCpuFrame actor;
    try {
      actor = ActorCpuFrame.capture(slot, data, 0);
    } catch (IllegalArgumentException e) {
      return fallback(e.getMessage());
    }
    // Unknown inherited state is rejected before changing the destination.
    if (glIsEnabled(GL_POLYGON_OFFSET_FILL)
        || glIsEnabled(GL_COLOR_LOGIC_OP)
        || glGetInteger(GL_SAMPLES) > 1)
      return fallback(
          "destination raster offset="
              + glIsEnabled(GL_POLYGON_OFFSET_FILL)
              + " logic="
              + glIsEnabled(GL_COLOR_LOGIC_OP)
              + " samples="
              + glGetInteger(GL_SAMPLES));
    ByteBuffer mesh = null;
    boolean committed = false;
    try (MemoryStack stack = MemoryStack.stackPush()) {
      var range = stack.mallocFloat(2);
      glGetFloatv(GL_DEPTH_RANGE, range);
      if (range.get(0) != 0 || range.get(1) != 1) return fallback("destination depth range");
      int destination = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
      var depth = DirectModels.depthTarget(destination);
      if (DirectModels.srgbDrawTarget(destination)) return fallback("sRGB destination");
      SceneFrame.Stencil stencil;
      try {
        stencil = WorldStencil.capture();
      } catch (IllegalArgumentException e) {
        return fallback(e.getMessage());
      }
      var v = stack.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, v);
      int vx = v.get(0), vy = v.get(1), vw = v.get(2), vh = v.get(3);
      if (vw < 1 || vh < 1 || vw > 8192 || vh > 8192) return fallback("destination viewport");
      var m = new SceneFrame.Material();
      var material = stack.malloc(PARAM_FLOATS * 4).order(ByteOrder.nativeOrder());
      actor.material().copyTo(material, 0);
      material.asFloatBuffer().get(m.values);
      mesh = MemoryUtil.memAlloc(actor.geometry().mesh().bytes()).order(ByteOrder.nativeOrder());
      actor.geometry().mesh().copyTo(mesh);
      mesh.flip();
      float[] b = bounds.get(actor.geometry());
      if (b == null) {
        b = ActorBounds.snapshot(mesh, actor.geometry().skinned());
        if (b != null) bounds.put(actor.geometry(), b);
      }
      var region = ModelRegion.select(b, m, vx, vy, vw, vh, depth.width(), depth.height());
      if (region == null) return true;
      if ((long) region.width() * region.height() > 4_194_304) return fallback("actor ROI budget");
      if ((long) depth.width() * depth.height() > 4_194_304) return fallback("actor canvas budget");
      if ((long) SharedModelTarget.allocationExtent(depth.width())
              * SharedModelTarget.allocationExtent(depth.height())
          > 4_194_304) return fallback("actor private allocation budget");
      int sx = 0, sy = 0, sw = region.width(), sh = region.height();
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        glGetIntegerv(GL_SCISSOR_BOX, v);
        int right = Math.min(region.x() + sw, v.get(0) + v.get(2)),
            top = Math.min(region.y() + sh, v.get(1) + v.get(3));
        sx = Math.max(0, v.get(0) - region.x());
        sy = Math.max(0, v.get(1) - region.y());
        sw = right - region.x() - sx;
        sh = top - region.y() - sy;
        if (sw <= 0 || sh <= 0) return true;
      }
      var mask = stack.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, mask);
      int colorMask = 0;
      for (int i = 0; i < 4; i++) if (mask.get(i) != 0) colorMask |= 1 << i;
      DirectModels.flushPending();
      LiveActorMaterials.start();
      if (!LiveActorMaterials.gpu.nativeClipDepth)
        return fallback("native actor depth unavailable");
      if (bridge == null) bridge = new ActorBufferedScene(LiveActorMaterials.host);
      bridge.await();
      var texture = data.tex != null ? data.tex : data.model.tex;
      FoundationResources.Sampled source;
      try {
        source = image(texture);
      } catch (java.io.IOException | IllegalArgumentException e) {
        return fallback(e.getMessage());
      }
      if (source == null) return fallback("appearance retired");
      Object key = source.ref().asset().intern();
      try (SceneFrame frame = new SceneFrame(region.width(), region.height(), mesh)) {
        frame.sx = sx;
        frame.sy = sy;
        frame.sw = sw;
        frame.sh = sh;
        frame.textures.put(
            key,
            new ActorSceneImage(
                source,
                !RenderSettings.pixelModels(),
                !(texture instanceof zombie.core.textures.SmartTexture)));
        frame.draws.add(
            new SceneFrame.Draw(
                0,
                actor.geometry().mesh().vertices,
                key,
                new TileFrame.State(
                    glIsEnabled(GL_BLEND),
                    770,
                    771,
                    770,
                    771,
                    32774,
                    colorMask,
                    true,
                    glGetBoolean(GL_DEPTH_WRITEMASK),
                    513),
                m,
                actor.state().cull() == Cull.FRONT ? 1 : actor.state().cull() == Cull.BACK ? 2 : 0,
                glGetInteger(GL_FRONT_FACE) == GL_CCW ? 1 : 0,
                stencil));
        if (ActorBatchSession.active(slot)) {
          var contract =
              new ActorBatchPacket.Contract(
                  destination, depth.format(), depth.width(), depth.height(), vx, vy, vw, vh);
          if (ActorBatchSession.enqueue(
              slot,
              data,
              contract,
              frame,
              region.x(),
              region.y(),
              RenderSettings.pixelModels() && colorMask == 15)) {
            accepted++;
            reason = "CPU actor -> ordered Vulkan group";
            return true;
          }
        }
        if (stencil != null) return fallback("Active stencil requires grouped world consumer");
        ActorSpriteCache.Lease lease = null;
        try {
          boolean reusable =
              stencil == null
                  && !Boolean.getBoolean("pz.vulkan.actorSpritesOff")
                  && colorMask == 15
                  && glGetBoolean(GL_DEPTH_WRITEMASK)
                  && vw <= 4096
                  && vh <= 4096
                  && vx >= -4096
                  && vx <= 4096
                  && vy >= -4096
                  && vy <= 4096
                  && RenderSettings.pixelModels()
                  && LiveActorMaterials.gpu.raster.depthFormat
                      == org.lwjgl.vulkan.VK10.VK_FORMAT_D32_SFLOAT;
          if (reusable) {
            if (sprites == null)
              sprites = new ActorSpriteCache(LiveActorMaterials.queue, LiveActorMaterials.gpu, 8);
            lease =
                sprites.repeatedRegion(
                    actor,
                    source.ref(),
                    depth.width(),
                    depth.height(),
                    new Viewport(vx, vy, vw, vh),
                    region.x(),
                    region.y(),
                    region.width(),
                    region.height());
          }
          var sprite =
              lease == null
                  ? null
                  : (FoundationResources.Target)
                      LiveActorMaterials.gpu.resources.get(lease.image().key());
          bridge.prepare(
              frame,
              vx,
              vy,
              vw,
              vh,
              region.x(),
              region.y(),
              depth.width(),
              depth.height(),
              sprite != null);
          if (sprite != null) bridge.prepareSprite(sprite);
          committed = true;
          bridge.draw(
              frame,
              region.x(),
              region.y(),
              RenderSettings.pixelModels() && colorMask == 15,
              sprite);
          if (sprite != null) spriteDraws++;
        } finally {
          if (lease != null) {
            bridge.await();
            lease.close();
          }
        }
      }
      accepted++;
      reason = "CPU actor -> owned Vulkan material -> scene";
      return true;
    } catch (Throwable e) {
      failed = true;
      reason = e.toString();
      System.err.println("[PZVulkanFramework] owned actor scene failed: " + e);
      if (committed || ActorBatchSession.faulted())
        throw new IllegalStateException(
            "Actor scene failed after submission; do not continue native over partial output", e);
      return false;
    } finally {
      if (mesh != null) MemoryUtil.memFree(mesh);
    }
  }

  public static void close() {
    ActorBatchSession.close();
    OwnedWorldSession.close();
    if (bridge != null) {
      bridge.close();
      bridge = null;
    }
    if (sprites != null) {
      sprites.close();
      sprites = null;
    }
    sources.clear();
    bounds.clear();
    Arrays.fill(generations, 0);
  }
}
