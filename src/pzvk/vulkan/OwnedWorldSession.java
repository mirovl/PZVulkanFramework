// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.util.*;

/**
 * Guarded ordered intervals, always materialized before native work. Not a whole-frame takeover.
 */
public final class OwnedWorldSession {
  static WorldFramePacket pending;
  static WorldFrameBridge bridge;
  static Thread owner;
  static boolean busy, failed;
  static long chunks,
      actors,
      windows,
      mixed,
      maxOps,
      vehicles,
      vbo,
      stencilWindows,
      stencilLayers,
      worldClippedChunks;
  static final Set<String> traces = new HashSet<>();
  static final Map<String, Long> boundaries = new LinkedHashMap<>();
  static String chunkRejection = "not admitted";
  private static boolean pendingFullFrame;

  /** Menu and loading keep native drawing when the requested full-frame route is not ready. */
  static boolean routeAvailable() {
    return !FullFrameMode.requested() || FullFrameMode.enabled();
  }

  static boolean admitsCanvas(int w, int h, boolean fullFrame) {
    return (fullFrame || !FullFrameMode.requested())
        && FullFrameMode.roundedCanvasBudget(w, h, fullFrame);
  }

  public static boolean faulted() {
    return failed;
  }

  public static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.ownedWorld") && ActorBatchSession.enabled() && !failed;
  }

  public enum ResourceBoundary {
    SHARED_MIP_ADMISSION("shared mip source admission"),
    RESIDENT_ATLAS_ADMISSION("resident atlas source admission"),
    SOURCE_REVISION("world source revision");
    final String reason;

    ResourceBoundary(String reason) {
      this.reason = reason;
    }
  }

  public static boolean hasPending() {
    return pending != null;
  }

  public static boolean hasWork() {
    return pending != null || bridge != null && bridge.retained();
  }

  static void sourceRead(int glId) {
    if ((!WorldRetention.enabled() && !hasRetained()) || glId <= 0 || busy) return;
    if (bridge != null && bridge.aliases(glId)) {
      ActorBatchSession.boundary("retained source feedback");
      return;
    }
    WorldFramePacket.Contract c = pending == null ? null : pending.contract;
    if (c == null && ActorBatchSession.pending != null) {
      var a = ActorBatchSession.pending.contract;
      c = new WorldFramePacket.Contract(a.framebuffer(), a.depthFormat(), a.canvasW(), a.canvasH());
    }
    if (c != null && LiveActorMaterials.host != null) {
      var t =
          WorldRetainedTarget.capture(
              c,
              LiveActorMaterials.host,
              WorldD24Transfer.enabled() || WorldD24FloatProfile.enabled());
      if (t != null && t.aliases(glId)) ActorBatchSession.boundary("queued destination feedback");
    }
  }

  public static void resourceBoundary(ResourceBoundary kind) {
    java.util.Objects.requireNonNull(kind);
    flush("resource " + kind, true);
  }

  public static void boundary(String why) {
    flush(why, false);
  }

  static boolean hasRetained() {
    return bridge != null && bridge.retained();
  }

  private static void flush(String why, boolean resourceOnly) {
    if (busy) return;
    // Ownership was committed when the draw was skipped, even if readiness changed since then.
    if (pending != null && pendingFullFrame) {
      finishFullFrame(why);
      return;
    }
    if (!resourceOnly && !WorldRetention.enabled() && !hasRetained()) {
      legacyBoundary(why);
      return;
    }
    finishLegacy(why, resourceOnly);
  }

  private static WorldFramePacket takePending() {
    var frame = pending;
    pending = null;
    pendingFullFrame = false;
    return frame;
  }

  private static void finishLegacy(String why, boolean resourceOnly) {
    if (busy || !hasWork()) return;
    thread();
    busy = true;
    var frame = takePending();
    try {
      if (boundaries.size() < 24 || boundaries.containsKey(why))
        boundaries.merge(why, 1L, Long::sum);
      if (frame != null && !frame.ops.isEmpty()) {
        if (bridge == null)
          bridge = new WorldFrameBridge(LiveActorMaterials.host, LiveActorMaterials.gpu);
        boolean held =
            WorldRetention.enabled() && (resourceOnly || bridge.retained()) && bridge.retain(frame);
        if (!held) {
          bridge.prepare(frame);
          bridge.draw(frame);
          bridge.await();
        }
        windows++;
        if (frame.usesStencil()) stencilWindows++;
        if (frame.mixed()) mixed++;
        maxOps = Math.max(maxOps, frame.ops.size());
      }
      if (!resourceOnly && bridge != null) bridge.materialize();
    } catch (Throwable error) {
      failed = true;
      throw new IllegalStateException(
          "World interval failed after ownership; native replay forbidden", error);
    } finally {
      if (frame != null && (bridge == null || bridge.pinsSafe(frame))) frame.close();
      busy = false;
    }
  }

  private static void finishFullFrame(String why) {
    if (busy || pending == null) return;
    thread();
    busy = true;
    var frame = takePending();
    try {
      if (!frame.ops.isEmpty()) {
        FullFrameMode.submit(frame);
        windows++;
        if (frame.mixed()) mixed++;
        maxOps = Math.max(maxOps, frame.ops.size());
      }
    } catch (Throwable error) {
      failed = true;
      throw new IllegalStateException(
          "Full-frame packet failed after ownership; native replay forbidden", error);
    } finally {
      if (FullFrameMode.pinsSafe(frame)) frame.close();
      busy = false;
    }
  }

  static void thread() {
    if (owner == null) owner = Thread.currentThread();
    if (owner != Thread.currentThread())
      throw new IllegalStateException("World render owner changed");
  }

  private static boolean matches(WorldFramePacket.Contract c, boolean fullFrame) {
    return pending == null || pendingFullFrame == fullFrame && pending.contract.equals(c);
  }

  private static void begin(WorldFramePacket.Contract c, boolean fullFrame) {
    thread();
    if (!matches(c, fullFrame) || fullFrame && hasRetained())
      boundary("destination contract or route");
    if (pending == null) {
      pending = new WorldFramePacket(c);
      pendingFullFrame = fullFrame;
    }
  }

  static boolean actors(ActorBatchPacket packet) {
    var c = packet.contract;
    if (!enabled() || busy) return false;
    boolean fullFrame = FullFrameMode.enabled();
    if (!admitsCanvas(c.canvasW(), c.canvasH(), fullFrame)) return false;
    return queueActors(packet, fullFrame);
  }

  /** The actor scope already suppressed native draws and must hand off on its admitted route. */
  static boolean queuedActors(ActorBatchPacket packet, boolean fullFrame) {
    if (busy || failed || !Boolean.getBoolean("pz.vulkan.ownedWorld")) {
      if (fullFrame)
        throw new IllegalStateException("Committed full-frame actor batch has no world owner");
      return false;
    }
    return queueActors(packet, fullFrame);
  }

  private static boolean queueActors(ActorBatchPacket packet, boolean fullFrame) {
    var c = packet.contract;
    var contract =
        new WorldFramePacket.Contract(c.framebuffer(), c.depthFormat(), c.canvasW(), c.canvasH());
    if (!matches(contract, fullFrame) || pending != null && !pending.fitsActors(packet))
      boundary("actor capacity/contract");
    begin(contract, fullFrame);
    pending.addActors(packet);
    actors += packet.layers.size();
    stencilLayers +=
        packet.layers.stream()
            .filter(l -> l.draws.stream().anyMatch(d -> d.stencil() != null))
            .count();
    return true;
  }

  static boolean geometry(ActorBatchPacket packet, String kind) {
    if (!enabled() || busy) return false;
    LiveActorMaterials.start();
    if (!LiveActorMaterials.gpu.nativeClipDepth) return false;
    ActorBatchSession.flush();
    if (!actors(packet)) return false;
    int layers = packet.layers.size();
    switch (kind) {
      case "vehicle", "vehiclewheel" -> {
        pending.vehicleLayers += layers;
        vehicles += layers;
      }
      case "vbo" -> vbo += layers;
    }
    if (kind.equals("vehiclewheel")) pending.wheelLayers += layers;
    return true;
  }

  public static boolean chunks(
      Object opaque, List<ChunkSceneGpu.Draw> draws, int x, int y, ChunkSceneRegion region) {
    if (!enabled() || busy) return false;
    thread();
    if (region.empty()) return true;
    var slot = (ChunkScene.Slot) opaque;
    return chunksAt(draws, x, y, slot.w, slot.h, region);
  }

  /** Same resident source/contract admission, without a legacy transport Slot. */
  public static boolean alphaChunks(
      List<ChunkSceneGpu.Draw> draws,
      int x,
      int y,
      int viewportW,
      int viewportH,
      ChunkSceneRegion region) {
    if (!ChunkScene.alphaCompositionEnabled()) {
      chunkRejection = "alpha composition disabled";
      return false;
    }
    return chunksAt(draws, x, y, viewportW, viewportH, region);
  }

  private static boolean chunksAt(
      List<ChunkSceneGpu.Draw> draws,
      int x,
      int y,
      int viewportW,
      int viewportH,
      ChunkSceneRegion region) {
    if (!enabled() || busy) {
      chunkRejection = busy ? "world session busy" : "world session disabled";
      return false;
    }
    thread();
    if (region.empty()) return true;
    try {
      if (x != 0 || y != 0) throw new IllegalArgumentException("World offset chunk viewport");
      var depth = DirectModels.depthTarget(glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING));
      if (depth.format() != GL_DEPTH24_STENCIL8
          && depth.format() != GL_DEPTH32F_STENCIL8
          && depth.format() != GL_DEPTH_COMPONENT32F)
        throw new IllegalArgumentException("World depth format");
      var c =
          new WorldFramePacket.Contract(
              glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),
              depth.format(),
              depth.width(),
              depth.height());
      boolean fullFrame = FullFrameMode.enabled();
      if (!admitsCanvas(c.width(), c.height(), fullFrame))
        throw new IllegalArgumentException("World allocation budget or route");
      ActorBatchSession.flush();
      LiveActorMaterials.start();
      for (var d : draws) WorldFramePacket.valid(d.entry(), LiveActorMaterials.gpu);
      if (WorldChunkVisibility.culled(draws, viewportW, viewportH, c.width(), c.height())) {
        worldClippedChunks += draws.size();
        return true;
      }
      if (!matches(c, fullFrame) || pending != null && !pending.fitsChunks(draws.size()))
        boundary("chunk capacity/contract");
      begin(c, fullFrame);
      pending.addChunks(draws, viewportW, viewportH, region, LiveActorMaterials.gpu);
      chunks += draws.size();
      chunkRejection = "";
      return true;
    } catch (IllegalArgumentException e) {
      chunkRejection = String.valueOf(e.getMessage());
      boundary("chunk admission");
      return false;
    }
  }

  private static void legacyBoundary(String why) {
    if (pending == null || busy) return;
    thread();
    if (Boolean.getBoolean("pz.vulkan.worldBoundaryTrace")) {
      String key =
          why
              + " program="
              + glGetInteger(GL_CURRENT_PROGRAM)
              + " fbo="
              + glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
      if (traces.size() < 16 && traces.add(key))
        System.out.println(
            "WORLD BOUNDARY TRACE "
                + key
                + " "
                + StackWalker.getInstance()
                    .walk(s -> s.limit(8).map(StackWalker.StackFrame::toString).toList()));
    }
    if (boundaries.size() < 24 || boundaries.containsKey(why)) boundaries.merge(why, 1L, Long::sum);
    var frame = takePending();
    busy = true;
    try {
      if (frame.ops.isEmpty()) return;
      if (bridge == null)
        bridge = new WorldFrameBridge(LiveActorMaterials.host, LiveActorMaterials.gpu);
      bridge.prepare(frame);
      bridge.draw(frame);
      bridge.await();
      windows++;
      if (frame.usesStencil()) stencilWindows++;
      if (frame.mixed()) mixed++;
      maxOps = Math.max(maxOps, frame.ops.size());
    } catch (Throwable e) {
      failed = true;
      throw new IllegalStateException(
          "World interval failed after ownership; native replay forbidden", e);
    } finally {
      frame.close();
      busy = false;
    }
  }

  public static String stats() {
    return "worldChunks="
        + chunks
        + " worldClippedChunks="
        + worldClippedChunks
        + " worldActorLayers="
        + actors
        + " worldStencilWindows="
        + stencilWindows
        + " worldStencilLayers="
        + stencilLayers
        + " worldStencilCaptured="
        + WorldStencil.captured
        + " worldWindows="
        + windows
        + " worldMixed="
        + mixed
        + " worldMaxOps="
        + maxOps
        + " worldPending="
        + (pending == null ? 0 : pending.ops.size())
        + " worldFailed="
        + failed
        + " worldBoundaries="
        + boundaries
        + " "
        + OwnedVehicleScene.stats()
        + " "
        + OwnedVboScene.stats()
        + " "
        + OwnedSpriteScene.stats()
        + " "
        + WorldSources.stats()
        + " "
        + WorldSky.stats()
        + " "
        + OwnedBodyAtlas.stats()
        + " "
        + OwnedFogScene.stats()
        + " "
        + OwnedWaterScene.stats()
        + " "
        + WorldSpriteDepth.stats()
        + " "
        + WorldMipAtlas.stats();
  }

  public static void close() {
    boundary("close");
    if (bridge != null) {
      bridge.close();
      bridge = null;
    }
    OwnedBodyAtlas.close();
    OwnedFogScene.close();
    OwnedWaterScene.close();
    WorldSpriteDepth.close();
    WorldMipAtlas.close();
    WorldSky.close();
    WorldAtlas.close();
    owner = null;
    WorldSources.close();
    WorldPrograms.close();
  }
}
