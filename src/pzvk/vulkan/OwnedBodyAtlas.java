// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.nio.*;
import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import org.lwjgl.system.*;
import zombie.core.Core;
import zombie.core.skinnedmodel.DeadBodyAtlas;
import zombie.core.skinnedmodel.ModelManager;
import zombie.core.skinnedmodel.advancedanimation.AnimatedModel;
import zombie.core.textures.*;

/**
 * Guarded CPU AnimatedModel -> private D16 bitmap -> private D16 atlas producer. Legacy consumers
 * receive outbound GPU copies only. An incomplete/mixed page is never advertised as an owned
 * source. All layers pass admission before takeover.
 */
public final class OwnedBodyAtlas {
  static final int MAX_PAGES = 8;

  static final class Page {
    final Object atlas;
    final TextureID color, depth;
    final WorldBodyPair pair;
    boolean fullyOwned;

    Page(Object atlas, TextureID color, TextureID depth, WorldBodyPair pair, boolean empty) {
      this.atlas = atlas;
      this.color = color;
      this.depth = depth;
      this.pair = pair;
      fullyOwned = empty;
    }
  }

  record Plane(Page page, boolean depth) {}

  static final Map<Object, Page> pages = new IdentityHashMap<>();
  static final Map<TextureID, Plane> planes = new IdentityHashMap<>();
  static final ConcurrentLinkedQueue<WorldBodyPair> retired = new ConcurrentLinkedQueue<>();
  static WorldBodyPair bitmap;
  static WorldBodyExport export;
  static Scope scope;
  static boolean failed;
  static long producers, packs, layers, exports, nativeJobs, clears, sourceHits;
  static final Map<String, Long> reasons = new LinkedHashMap<>();

  static final class Scope {
    final Object job;
    boolean produced, packed;
    Page page;

    Scope(Object job) {
      this.job = job;
    }
  }

  private OwnedBodyAtlas() {}

  public static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.worldBodies") && OwnedVboScene.enabled() && !failed;
  }

  static int integer(Object o, String name) {
    return ((Number) ItemCpuAssets.field(o, name)).intValue();
  }

  static boolean flag(Object o, String name) {
    return (boolean) ItemCpuAssets.field(o, name);
  }

  static Object invoke(Object o, String name) {
    return ItemCpuAssets.call(o, name, new Class<?>[0]);
  }

  static void boundary(String reason) {
    ActorBatchSession.boundary("body " + reason);
  }

  static void drain() {
    WorldBodyPair p;
    while ((p = retired.poll()) != null) {
      boundary("retire");
      p.close();
    }
  }

  static void start() {
    boundary("source preparation");
    LiveActorMaterials.start();
    drain();
    if (!LiveActorMaterials.gpu.nativeClipDepth)
      throw new IllegalArgumentException("Body native depth clip unavailable");
    if (bitmap == null)
      bitmap = new WorldBodyPair(LiveActorMaterials.host, LiveActorMaterials.gpu, 1024, 1024);
    if (export == null) {
      export = new WorldBodyExport(LiveActorMaterials.host, 6L * 1024 * 1024);
      export.initializeCycle();
    }
  }

  public static void begin(Object job) {
    if (!enabled()) return;
    if (scope != null) throw new IllegalStateException("Nested body job");
    boundary("job begin");
    drain();
    scope = new Scope(job);
  }

  public static void end(Throwable error) {
    if (scope == null) return;
    try {
      if (error != null && scope.produced) {
        failed = true;
        throw new IllegalStateException("Body producer failed after ownership", error);
      }
      if (scope.produced && !scope.packed) {
        failed = true;
        throw new IllegalStateException("Owned body bitmap was not packed");
      }
    } finally {
      scope = null;
    }
  }

  static boolean reject(Throwable e) {
    String key = e.getMessage();
    if (key == null) key = e.getClass().getSimpleName();
    if (reasons.size() >= 16 && !reasons.containsKey(key)) key = "other";
    reasons.merge(key, 1L, Long::sum);
    return false;
  }

  static synchronized Page existing(Object atlas) {
    return pages.get(atlas);
  }

  static Page page(Object atlas) {
    Page found = existing(atlas);
    if (found != null) return found;
    synchronized (OwnedBodyAtlas.class) {
      if (pages.size() >= MAX_PAGES) throw new IllegalArgumentException("Body atlas page budget");
    }
    Texture color = (Texture) ItemCpuAssets.field(atlas, "tex"),
        depth = (Texture) ItemCpuAssets.field(atlas, "depth");
    if (color == null
        || depth == null
        || color.getWidth() != 1024
        || color.getHeight() != 1024
        || depth.getWidth() != 1024
        || depth.getHeight() != 1024)
      throw new IllegalArgumentException("Body atlas canvas contract");
    var created =
        new Page(
            atlas,
            color.getTextureId(),
            depth.getTextureId(),
            new WorldBodyPair(LiveActorMaterials.host, LiveActorMaterials.gpu, 1024, 1024),
            flag(atlas, "clear"));
    synchronized (OwnedBodyAtlas.class) {
      pages.put(atlas, created);
      planes.put(created.color, new Plane(created, false));
      planes.put(created.depth, new Plane(created, true));
    }
    return created;
  }

  static void validateDestination() {
    if (glGetInteger(GL_POLYGON_MODE) != GL_FILL
        || glIsEnabled(GL_POLYGON_OFFSET_FILL)
        || glIsEnabled(GL_COLOR_LOGIC_OP)
        || WorldStencil.read() != null
        || glGetInteger(GL_SAMPLES) > 1
        || glIsEnabled(GL_FRAMEBUFFER_SRGB))
      throw new IllegalArgumentException(
          "Body inherited raster contract poly="
              + glGetInteger(GL_POLYGON_MODE)
              + " offset="
              + glIsEnabled(GL_POLYGON_OFFSET_FILL)
              + " logic="
              + glIsEnabled(GL_COLOR_LOGIC_OP)
              + " stencil="
              + (WorldStencil.read() != null)
              + " samples="
              + glGetInteger(GL_SAMPLES)
              + " srgb="
              + glIsEnabled(GL_FRAMEBUFFER_SRGB));
    if (glGetDouble(GL_DEPTH_CLEAR_VALUE) != 1.0)
      throw new IllegalArgumentException("Body clear depth contract");
    var target = ModelManager.instance.bitmap;
    if (target == null
        || target.getWidth() != 1024
        || target.getHeight() != 1024
        || target.getDepthTexture() == null)
      throw new IllegalArgumentException("Body bitmap contract");
    var depth = DirectModels.depthTarget(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING));
    if (depth.width() != 1024 || depth.height() != 1024 || depth.format() != GL_DEPTH_COMPONENT16)
      throw new IllegalArgumentException("Body native bitmap D16 contract");
  }

  static ActorSceneImage appearance(Texture texture) throws Exception {
    Texture actual = texture instanceof SmartTexture smart ? smart.result : texture;
    if (actual == null) throw new IllegalArgumentException("Body appearance not ready");
    var id = actual.getTextureId();
    int min = integer(id, "glMinFilter"), mag = integer(id, "glMagFilter");
    if ((min != GL_NEAREST && min != GL_LINEAR) || (mag != GL_NEAREST && mag != GL_LINEAR))
      throw new IllegalArgumentException("Body appearance mip sampler requires adapter");
    var source = OwnedActorScene.image(texture);
    if (source == null) throw new IllegalArgumentException("Body appearance source retired");
    return new ActorSceneImage(
        source, mag == GL_LINEAR, !(texture instanceof SmartTexture), min == GL_LINEAR, false, 1);
  }

  public static boolean render(AnimatedModel model) {
    if (scope == null || !enabled() || ItemCpuAssets.field(scope.job, "animatedModel") != model)
      return false;
    if (scope.produced) throw new IllegalStateException("Repeated private body render");
    ByteBuffer mesh = null;
    boolean committed = false;
    try {
      if (!flag(model, "ready")) throw new IllegalArgumentException("Body model not ready");
      if (Core.debug
          && (zombie.debug.DebugOptions.instance.model.render.axis.getValue()
              || zombie.debug.DebugOptions.instance.model.render.wireframe.getValue()
              || zombie.debug.DebugOptions.instance.model.render.bones.getValue()
              || zombie.debug.DebugOptions.instance.model.render.lights.getValue()))
        throw new IllegalArgumentException("Body debug geometry unsupported");
      if (flag(model, "showBip01"))
        throw new IllegalArgumentException("Body Bip01 debug geometry unsupported");
      validateDestination();
      WorldBodyPacking.stockContract();
      var vbor = zombie.core.opengl.VBORenderer.getInstance();
      var queued = (java.nio.ByteBuffer) ItemCpuAssets.field(vbor, "elements");
      if (ItemCpuAssets.field(vbor, "runInProgress") != null
          || !((List<?>) ItemCpuAssets.field(vbor, "runs")).isEmpty()
          || queued != null && queued.position() != 0)
        throw new IllegalArgumentException("Body requires quiescent native VBO queue");
      Object state = invoke(model, "stateInfoRender");
      var data = (List<?>) ItemCpuAssets.field(state, "instData");
      if (ItemCpuAssets.field(state, "modelInstance") == null || data.isEmpty() || data.size() > 64)
        throw new IllegalArgumentException("Body layer count/readiness");
      var actors = new ArrayList<ActorCpuFrame>();
      var images = new ArrayList<ActorSceneImage>();
      int bytes = 0;
      start();
      for (int i = 0; i < data.size(); i++) {
        var d = (AnimatedModel.AnimatedModelInstanceRenderData) data.get(i);
        if (d.modelInstance != null
            && d.modelInstance.model != null
            && d.modelInstance.model.effect == null) d.modelInstance.model.EnsureEffect();
        var actor = AnimatedBodyFrame.capture(model, d);
        if (!d.modelInstance.animPlayer.hasSkinningData())
          throw new IllegalArgumentException("Body missing skinning data");
        actors.add(actor);
        images.add(
            appearance(
                d.modelInstance.tex != null ? d.modelInstance.tex : d.modelInstance.model.tex));
        bytes = Math.addExact(bytes, actor.geometry().mesh().bytes());
      }
      if (bytes < 1 || bytes > 16 * 1024 * 1024)
        throw new IllegalArgumentException("Body geometry budget");
      mesh = MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
      try (var frame = new SceneFrame(1024, 1024, mesh)) {
        int first = 0;
        for (int i = 0; i < actors.size(); i++) {
          var actor = actors.get(i);
          actor.geometry().mesh().copyTo(mesh);
          var image = images.get(i);
          Object key = image.key();
          frame.textures.put(key, image);
          var m = new SceneFrame.Material();
          var tmp =
              ByteBuffer.allocate(FoundationFrame.PARAM_FLOATS * 4).order(ByteOrder.nativeOrder());
          actor.material().copyTo(tmp, 0);
          tmp.asFloatBuffer().get(m.values);
          var blend =
              new TileFrame.State(
                  true,
                  GL_SRC_ALPHA,
                  GL_ONE_MINUS_SRC_ALPHA,
                  zombie.ui.UIManager.useUiFbo ? GL_ONE : GL_SRC_ALPHA,
                  GL_ONE_MINUS_SRC_ALPHA,
                  GL_FUNC_ADD,
                  15,
                  true,
                  true,
                  GL_LESS);
          frame.draws.add(
              new SceneFrame.Draw(
                  first,
                  actor.geometry().mesh().vertices,
                  key,
                  blend,
                  m,
                  actor.state().cull() == FoundationFrame.Cull.FRONT ? 1 : 2,
                  glGetInteger(GL_FRONT_FACE) == GL_CCW ? 1 : 0));
          first += actor.geometry().mesh().vertices;
        }
        mesh.flip();
        bitmap.prepare(frame);
        // CPU-only bounds calculation and idempotent assignment reserve capacity before
        // suppressing a single native layer. Original render's later assignment is a no-op.
        invoke(scope.job, "calcEntrySize");
        Object entry = ItemCpuAssets.field(scope.job, "entry");
        if (ItemCpuAssets.field(entry, "atlas") == null) {
          synchronized (OwnedBodyAtlas.class) {
            if (pages.size() >= MAX_PAGES)
              throw new IllegalArgumentException("Body atlas page budget");
          }
          ItemCpuAssets.call(
              DeadBodyAtlas.instance,
              "assignEntryToAtlas",
              new Class<?>[] {entry.getClass(), int.class, int.class},
              entry,
              integer(scope.job, "entryW"),
              integer(scope.job, "entryH"));
        }
        scope.page = page(ItemCpuAssets.field(entry, "atlas"));

        committed = true;
        bitmap.render(frame, 0, 0, 1024, 1024, true, null);
        scope.produced = true;
        producers++;
        layers += actors.size();
        zombie.core.DefaultShader.isActive = false;
        zombie.core.ShaderHelper.forgetCurrentlyBound();
        zombie.core.ShaderHelper.glUseProgramObjectARB(0);
        return true;
      }
    } catch (IllegalArgumentException | UnsupportedOperationException | java.io.IOException e) {
      if (committed) {
        failed = true;
        throw new IllegalStateException("Body raster failed after ownership", e);
      }
      return reject(e);
    } catch (Throwable e) {
      failed = true;
      throw new IllegalStateException("Body producer failure", e);
    } finally {
      if (mesh != null) MemoryUtil.memFree(mesh);
    }
  }

  static TileFrame.State packingState() {
    try (var s = MemoryStack.stackPush()) {
      int equation = glGetInteger(GL_BLEND_EQUATION_RGB);
      if (equation != glGetInteger(GL_BLEND_EQUATION_ALPHA)
          || WorldStencil.read() != null
          || glIsEnabled(GL_COLOR_LOGIC_OP))
        throw new IllegalArgumentException("Body packing raster contract");
      var mask = s.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, mask);
      int bits = 0;
      for (int i = 0; i < 4; i++) if (mask.get(i) != 0) bits |= 1 << i;
      if (bits != 15) throw new IllegalArgumentException("Body packing color mask");
      return new TileFrame.State(
          glIsEnabled(GL_BLEND),
          glGetInteger(GL_BLEND_SRC_RGB),
          glGetInteger(GL_BLEND_DST_RGB),
          glGetInteger(GL_BLEND_SRC_ALPHA),
          glGetInteger(GL_BLEND_DST_ALPHA),
          equation,
          bits,
          true,
          true,
          GL_ALWAYS);
    }
  }

  public static boolean pack(Object owner, Object job) {
    if (!enabled()) return false;
    Object entry = ItemCpuAssets.field(job, "entry"), atlas = ItemCpuAssets.field(entry, "atlas");
    if (scope == null || scope.job != job || !scope.produced) {
      boundary("native packing");
      Page p = existing(atlas);
      if (p != null) p.fullyOwned = false;
      nativeJobs++;
      return false;
    }
    try {
      boundary("pack");
      Page p = scope.page;
      if (p.atlas != atlas) throw new IllegalStateException("Body atlas changed after reservation");
      var blend = packingState();
      int x = integer(entry, "x"),
          y = integer(entry, "y"),
          w = integer(entry, "w"),
          h = integer(entry, "h"),
          sy = 1024 - y - h;
      int scaled = 1024 / 8 * Core.tileScale,
          px = x - (scaled - integer(atlas, "entryWidth")) / 2,
          py = y - (scaled - integer(atlas, "entryHeight")) / 2;
      boolean clear = flag(atlas, "clear"), slot = flag(job, "clearThisSlotOnly");

      try (var frame =
          WorldBodyPacking.frame(bitmap, 1024, 1024, px, py, scaled, scaled, x, sy, w, h, blend)) {
        int cull =
            !glIsEnabled(GL_CULL_FACE)
                ? 0
                : glGetInteger(GL_CULL_FACE_MODE) == GL_FRONT
                    ? 1
                    : glGetInteger(GL_CULL_FACE_MODE) == GL_BACK ? 2 : 3;
        var draw = frame.draws.get(0);
        frame.draws.set(
            0,
            new SceneFrame.Draw(
                draw.first(),
                draw.count(),
                draw.texture(),
                draw.state(),
                draw.material(),
                cull,
                glGetInteger(GL_FRONT_FACE) == GL_CCW ? 1 : 0));
        p.pair.render(
            frame,
            0,
            0,
            1024,
            1024,
            clear || !p.pair.initialized,
            slot && !clear ? new WorldBodyPair.Rect(x, sy, w, h) : null);
      }
      if (clear) p.fullyOwned = true;
      // Copy only this cell unless the native page was actually cleared. Incomplete
      // owned pages must never erase slots that still belong to a native producer.
      export.export(
          p.pair,
          p.color.getID(),
          p.depth.getID(),
          clear ? 0 : x,
          clear ? 0 : sy,
          clear ? 1024 : w,
          clear ? 1024 : h);
      exports++;
      ItemCpuAssets.set(atlas, "clear", false);
      ItemCpuAssets.set(entry, "ready", true);
      ItemCpuAssets.set(job, "done", 1);
      scope.packed = true;
      packs++;
      nativePackPoststate(clear || slot);
      return true;
    } catch (Throwable e) {
      failed = true;
      throw new IllegalStateException("Body atlas failed after bitmap ownership", e);
    }
  }

  static void nativePackPoststate(boolean cleared) {
    // toBodyAtlas pushes VIEWPORT_BIT only: these native effects survive its return.
    glEnable(GL_DEPTH_TEST);
    glDepthFunc(GL_ALWAYS);
    glDepthMask(true);
    if (cleared) glClearColor(0, 0, 0, 1);
    glActiveTexture(GL_TEXTURE1);
    glBindTexture(GL_TEXTURE_2D, 0);
    glDisable(GL_TEXTURE_2D);
    glActiveTexture(GL_TEXTURE0);
    glEnable(GL_TEXTURE_2D);
    glBindTexture(GL_TEXTURE_2D, 0);
    int player = zombie.core.SpriteRenderer.instance.getRenderingPlayerIndex();
    int width = Core.getInstance().getOffscreenTrueWidth(),
        height = Core.getInstance().getOffscreenTrueHeight();
    int x = player == 0 || player == 2 ? 0 : width / 2,
        y = player == 0 || player == 1 ? 0 : height / 2;
    if (zombie.characters.IsoPlayer.numPlayers > 1) width /= 2;
    if (zombie.characters.IsoPlayer.numPlayers > 2) height /= 2;
    glScissor(x, y, width, height);
    glEnable(GL_SCISSOR_TEST);
    glDisable(GL_LINE_SMOOTH);
    glLineWidth(1);
    glBindBuffer(GL_ARRAY_BUFFER, 0);
    glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0);
    glDisableClientState(GL_VERTEX_ARRAY);
    glDisableClientState(GL_COLOR_ARRAY);
    glDisableClientState(GL_TEXTURE_COORD_ARRAY);
    for (int i = 0; i < 5; i++) glEnableVertexAttribArray(i);
    var vbor = zombie.core.opengl.VBORenderer.getInstance();
    ItemCpuAssets.set(vbor, "currentShaderProgram", null);
    ItemCpuAssets.set(vbor, "formatUsedByVertexAttribArray", null);
    Texture.lastTextureID = 0;
    zombie.core.SpriteRenderer.ringBuffer.restoreVbos = true;
    zombie.core.SpriteRenderer.ringBuffer.restoreBoundTextures = true;
  }

  public static boolean clear(Object drawer) {
    if (!enabled()) return false;
    Object atlas = ItemCpuAssets.field(drawer, "atlas");
    if (!flag(atlas, "clear")) return true;
    try {
      boolean mask = true;
      try (var stack = MemoryStack.stackPush()) {
        var bits = stack.malloc(4);
        glGetBooleanv(GL_COLOR_WRITEMASK, bits);
        for (int i = 0; i < 4; i++) mask &= bits.get(i) != 0;
      }
      if (!mask || !glGetBoolean(GL_DEPTH_WRITEMASK) || glGetDouble(GL_DEPTH_CLEAR_VALUE) != 1.0) {
        boundary("native masked clear");
        Page old = existing(atlas);
        if (old != null) old.fullyOwned = false;
        throw new IllegalArgumentException("Body clear inherited write mask/depth");
      }
      start();
      Page p = page(atlas);
      boundary("clear");
      p.pair.clear();
      export.export(p.pair, p.color.getID(), p.depth.getID(), 0, 0, 1024, 1024);
      p.fullyOwned = true;
      ItemCpuAssets.set(atlas, "clear", false);
      glClearColor(0, 0, 0, 1);
      glEnable(GL_SCISSOR_TEST);
      clears++;
      return true;
    } catch (IllegalArgumentException | UnsupportedOperationException e) {
      return reject(e);
    }
  }

  public static synchronized void reset(Object atlas) {
    Page p = pages.remove(atlas);
    if (p != null) {
      planes.remove(p.color);
      planes.remove(p.depth);
      retired.add(p.pair);
    }
  }

  static synchronized TextureID find(int id) {
    for (var e : planes.entrySet()) if (e.getKey().getID() == id) return e.getKey();
    return null;
  }

  static synchronized ActorSceneImage image(TextureID id, NativeModelTexture shape) {
    Plane plane = planes.get(id);
    if (plane == null) return null;
    Page p = plane.page();
    if (!enabled()
        || !p.fullyOwned
        || !p.pair.initialized
        || id.getID() != shape.id()
        || LiveActorMaterials.gpu == null
        || p.pair.device.device.address() != LiveActorMaterials.gpu.device.address()
        || p.pair.host.queue.address() != LiveActorMaterials.gpu.queue.address())
      throw new IllegalArgumentException("Body atlas page incomplete/revised");
    if (plane.depth() && (shape.magLinear() || shape.minLinear() || shape.mipLinear()))
      throw new IllegalArgumentException("Body depth filtering");
    sourceHits++;
    return new ActorSceneImage(p.pair, plane.depth(), shape);
  }

  /** Capture only the bound depth sampler's metadata; never read its source pixels. */
  static NativeModelTexture captureDepth(int program, String sampler) {
    int location = glGetUniformLocation(program, sampler);
    if (location < 0) return null;
    int unit = glGetUniformi(program, location), active = glGetInteger(GL_ACTIVE_TEXTURE);
    if (unit < 0 || unit >= glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS))
      throw new IllegalArgumentException("Body depth sampler unit");
    try {
      glActiveTexture(GL_TEXTURE0 + unit);
      int id = glGetInteger(GL_TEXTURE_BINDING_2D),
          w = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH),
          h = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
      int wrap = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S);
      if (find(id) == null
          || glGetInteger(GL_SAMPLER_BINDING) != 0
          || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT)
              != GL_DEPTH_COMPONENT16
          || w != 1024
          || h != 1024
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_COMPARE_MODE) != GL_NONE
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER) != GL_NEAREST
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER) != GL_NEAREST
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL) != 0
          || glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_LOD_BIAS) != 0
          || glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_MIN_LOD) > 0
          || (wrap != GL_REPEAT && wrap != GL_CLAMP_TO_EDGE)
          || wrap != glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T))
        throw new IllegalArgumentException("Body depth sampler contract");
      return new NativeModelTexture(id, w, h, 1, false, false, false, wrap == GL_REPEAT);
    } finally {
      glActiveTexture(active);
    }
  }

  public static String stats() {
    return "bodyProducers="
        + producers
        + " bodyLayers="
        + layers
        + " bodyPacks="
        + packs
        + " bodyExports="
        + exports
        + " bodyNativeJobs="
        + nativeJobs
        + " bodyClears="
        + clears
        + " bodySourceHits="
        + sourceHits
        + " bodyPages="
        + pages.size()
        + " bodyFailed="
        + failed
        + " bodyReasons="
        + reasons;
  }

  static void close() {
    boundary("close");
    drain();
    synchronized (OwnedBodyAtlas.class) {
      for (var p : pages.values()) p.pair.close();
      pages.clear();
      planes.clear();
    }
    if (bitmap != null) {
      bitmap.close();
      bitmap = null;
    }
    if (export != null) {
      export.await();
      export.close();
      export = null;
    }
    scope = null;
  }
}
