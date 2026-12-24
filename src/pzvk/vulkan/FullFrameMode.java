// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.nio.file.*;
import java.util.*;
import org.lwjglx.opengl.Display;
import zombie.core.Core;
import zombie.core.sprite.SpriteRenderState;
import zombie.ui.*;

/**
 * Opt-in own Vulkan frame. Original asset producers may still use GL. Unsupported passes remain
 * visible omissions instead of a finished GL image.
 */
public final class FullFrameMode {
  private static final int MAX_OUTPUT_WIDTH = 1920, MAX_OUTPUT_HEIGHT = 1080;
  private static volatile boolean configured, faulted, closeRequested;
  private static volatile String state = "OFF", failure = "";
  private static Thread owner;
  private static long epoch, sequence;
  private static volatile long frames,
      packets,
      chunks,
      actors,
      hudFrames,
      hudDrawn,
      omittedHud,
      nativePresentFallbacks,
      resolutionFallbacks;
  private static volatile long vehicleFramesShown, vehicleLayersShown, wheelLayersShown;
  private static final LinkedHashMap<Integer, Canvas> canvases = new LinkedHashMap<>(4, .75f, true);
  private static final Set<WorldFramePacket> uncertain =
      Collections.newSetFromMap(new IdentityHashMap<>());
  private static final Map<String, Long> missing = new LinkedHashMap<>();
  private static UiFrame hud;
  private static long hudEpoch = -1;
  private static boolean uiRouted, presentedWorld;
  private static final long MAX_TOTAL_PIXELS = 50_331_648L;

  private static final class Canvas {
    final FullFrameCanvas gpu;
    long epoch = -1, touched;
    boolean chunks;
    int viewW, viewH, vehicleLayers, wheelLayers;

    Canvas(FullFrameCanvas gpu) {
      this.gpu = gpu;
    }
  }

  private FullFrameMode() {}

  public static boolean selected(Path file, String override) throws java.io.IOException {
    if (override != null) return Boolean.parseBoolean(override);
    boolean result = false;
    if (Files.isRegularFile(file))
      try (var lines = Files.lines(file)) {
        for (String line : (Iterable<String>) lines::iterator) {
          String prefix = "tickbox|PZVKShaders|fullFrameAlpha|";
          if (line.startsWith(prefix)) result = line.substring(prefix.length()).equals("true");
        }
      }
    return result;
  }

  public static void configure(boolean value) {
    configured = value;
    state = value ? "FULL FRAME ALPHA: waiting for world" : "OFF";
  }

  public static boolean requested() {
    return configured || Boolean.getBoolean("pz.vulkan.fullFrameAlpha");
  }

  public static boolean ownsPresentation() {
    return requested()
        && MenuBridge.ownsRenderer()
        && !MenuBridge.isMainMenu()
        && WorldPresenter.worldReady();
  }

  static boolean outputTooLarge(int width, int height) {
    return width > MAX_OUTPUT_WIDTH || height > MAX_OUTPUT_HEIGHT;
  }

  public static boolean enabled() {
    return !faulted
        && !OwnedWorldSession.faulted()
        && ownsPresentation()
        && !outputTooLarge(Display.getFramebufferWidth(), Display.getFramebufferHeight());
  }

  static boolean canvasBudget(int w, int h) {
    return w > 0
        && h > 0
        && w <= 8192
        && h <= 8192
        && (long) w * h <= (requested() ? FullFrameCanvas.MAX_PIXELS : 4_194_304L);
  }

  static boolean roundedCanvasBudget(int w, int h) {
    return roundedCanvasBudget(w, h, enabled());
  }

  static boolean roundedCanvasBudget(int w, int h, boolean fullFrame) {
    return fullFrame
        ? canvasBudget(w, h)
        : (long) SharedModelTarget.allocationExtent(w) * SharedModelTarget.allocationExtent(h)
            <= 4_194_304L;
  }

  private static void thread() {
    if (owner == null) owner = Thread.currentThread();
    if (owner != Thread.currentThread())
      throw new IllegalStateException("Full-frame render owner changed");
  }

  private static Canvas canvas(int fbo, int w, int h) {
    thread();
    Canvas found = canvases.get(fbo);
    if (found != null && (found.gpu.width != w || found.gpu.height != h)) {
      FullFramePresent.await();
      found.gpu.close();
      canvases.remove(fbo);
      found = null;
    }
    if (found != null) return found;
    while (!canvases.isEmpty()
        && (canvases.size() >= 3
            || (long) w * h
                    + canvases.values().stream()
                        .mapToLong(c -> (long) c.gpu.width * c.gpu.height)
                        .sum()
                > MAX_TOTAL_PIXELS)) {
      var first = canvases.entrySet().iterator().next();
      FullFramePresent.await();
      first.getValue().gpu.close();
      canvases.remove(first.getKey());
      noteMissing("canvas capacity: retired intermediate target");
    }
    LiveActorMaterials.start();
    found = new Canvas(new FullFrameCanvas(LiveActorMaterials.host, LiveActorMaterials.gpu, w, h));
    canvases.put(fbo, found);
    return found;
  }

  static void submit(WorldFramePacket packet) {
    if (faulted) throw new IllegalStateException("Full-frame suspended: " + failure);
    Canvas target = null;
    try {
      target =
          canvas(packet.contract.framebuffer(), packet.contract.width(), packet.contract.height());
      if (target.epoch != epoch) {
        target.chunks = false;
        target.viewW = target.viewH = target.vehicleLayers = target.wheelLayers = 0;
      }
      for (var op : packet.ops) {
        target.viewW = Math.max(target.viewW, Math.min(target.gpu.width, op.vx() + op.vw()));
        target.viewH = Math.max(target.viewH, Math.min(target.gpu.height, op.vy() + op.vh()));
      }
      target.gpu.submit(packet, epoch);
      target.epoch = epoch;
      target.touched = ++sequence;
      target.chunks |= !packet.chunks.isEmpty();
      target.vehicleLayers += packet.vehicleLayers;
      target.wheelLayers += packet.wheelLayers;
      packets++;
      chunks += packet.chunks.size();
      actors += packet.actors.layers.size();
      state = "FULL FRAME ALPHA: Vulkan canvas";
    } catch (Throwable error) {
      if (target != null && !target.gpu.pinsSafe()) uncertain.add(packet);
      suspend(error);
      throw error;
    }
  }

  static boolean pinsSafe(WorldFramePacket frame) {
    return !uncertain.contains(frame);
  }

  public static void beginUi() {
    // Route vanilla UI geometry into its separate batch without changing the saved option.
    // Native UI raster is skipped by captureHud; Vulkan owns the final overlay.
    if (enabled()) {
      UIManager.useUiFbo = true;
      uiRouted = true;
    } else if (uiRouted) {
      UIManager.useUiFbo = Core.getInstance().supportsFBO() && Core.getInstance().getOptionUIFBO();
      uiRouted = false;
    }
  }

  public static boolean captureHud(SpriteRenderState frame) {
    if (!enabled()) return false;
    thread();
    if (frame == null || frame.stateUi == null || frame.stateUi.numSprites == 0) return true;
    closeHud();
    try {
      hud = captureUiBatch(frame);
      hudEpoch = epoch;
      hudFrames++;
    } catch (Throwable error) {
      omittedHud++;
      noteMissing("HUD: " + error.getMessage());
    }
    return true;
  }

  // PZ records the UI before all of the world's packets are ready. Keep its native
  // copy while loading, during presenter warmup and after a native fallback.
  public static boolean replacesNativeHud() {
    return presentedWorld;
  }

  private static UiFrame captureUiBatch(SpriteRenderState frame) {
    var batch = frame.stateUi;
    var styles = batch.style.clone();
    var models = new java.util.ArrayList<zombie.core.textures.TextureDraw>();
    try {
      // UI-FBO uses the same textured geometry with blend state explicitly recorded.
      // Normalize only during snapshot; restore the original recording before return.
      for (int i = 0; i < batch.numSprites; i++) {
        if (batch.style[i] instanceof zombie.core.Styles.UIFBOStyle)
          batch.style[i] = zombie.core.Styles.TransparentStyle.instance;
        if (batch.sprite[i].type == zombie.core.textures.TextureDraw.Type.DrawModel) {
          models.add(batch.sprite[i]);
          batch.sprite[i].type = zombie.core.textures.TextureDraw.Type.BeginProfile;
          noteMissing("HUD: model preview omitted");
        }
      }
      return PzUiAdapter.captureHud(
          batch, Core.getInstance().getScreenWidth(), Core.getInstance().getScreenHeight());
    } finally {
      System.arraycopy(styles, 0, batch.style, 0, styles.length);
      for (var draw : models) draw.type = zombie.core.textures.TextureDraw.Type.DrawModel;
    }
  }

  private static Canvas primary() {
    Canvas chosen = null;
    for (var c : canvases.values())
      if (c.epoch == epoch
          && (chosen == null
              || c.chunks && !chosen.chunks
              || c.chunks == chosen.chunks
                  && ((long) c.gpu.width * c.gpu.height
                          > (long) chosen.gpu.width * chosen.gpu.height
                      || (long) c.gpu.width * c.gpu.height
                              == (long) chosen.gpu.width * chosen.gpu.height
                          && c.touched > chosen.touched))) chosen = c;
    return chosen;
  }

  public static boolean present() {
    if (!ownsPresentation()) return false;
    thread();
    if (faulted || OwnedWorldSession.faulted()) {
      presentedWorld = false;
      FullFramePresent.hideSuspended();
      return false;
    }
    if (closeRequested) {
      FullFramePresent.hideSuspended();
      close();
      return false;
    }
    int displayW = Display.getFramebufferWidth(), displayH = Display.getFramebufferHeight();
    if (outputTooLarge(displayW, displayH)) {
      presentedWorld = false;
      FullFramePresent.hideSuspended();
      resolutionFallbacks++;
      String limited =
          "FULL FRAME ALPHA: native present at " + displayW + "x" + displayH + " (max 1920x1080)";
      if (!limited.equals(state)) {
        state = limited;
        MenuBridge.log(stats());
      }
      return false;
    }
    try {
      ActorBatchSession.boundary("full-frame final submission");
      Canvas chosen = primary();
      if (chosen == null) {
        presentedWorld = false;
        FullFramePresent.hideSuspended();
        state = "FULL FRAME ALPHA: native present while waiting for a world frame";
        if (++nativePresentFallbacks == 1 || nativePresentFallbacks % 300 == 0)
          MenuBridge.log(stats());
        return false;
      }
      chosen.gpu.await();
      int viewW = chosen.viewW > 0 ? chosen.viewW : chosen.gpu.width,
          viewH = chosen.viewH > 0 ? chosen.viewH : chosen.gpu.height;
      try (var ui = markedHud(hud, viewW, viewH)) {
        boolean shown, usedHud = hud != null;
        try {
          shown = FullFramePresent.present(chosen.gpu.raster.actors, viewW, viewH, ui);
        } catch (FullFramePresent.HudUnsupported unsupported) {
          omittedHud++;
          usedHud = false;
          noteMissing(unsupported.getMessage());
          try (var marker = markedHud(null, viewW, viewH)) {
            shown = FullFramePresent.present(chosen.gpu.raster.actors, viewW, viewH, marker);
          }
        }
        presentedWorld = shown;
        if (shown) {
          if (usedHud) hudDrawn++;
          if (chosen.vehicleLayers > 0) {
            vehicleFramesShown++;
            vehicleLayersShown += chosen.vehicleLayers;
          }
          wheelLayersShown += chosen.wheelLayers;
          frames++;
          state = "FULL FRAME ALPHA: direct Vulkan present";
          if (frames == 1 || frames % 300 == 0) MenuBridge.log(stats());
        }
        return shown;
      }
    } catch (Throwable error) {
      suspend(error);
      return false;
    }
  }

  private static void suspend(Throwable error) {
    presentedWorld = false;
    faulted = true;
    failure = String.valueOf(error);
    state = "FULL FRAME ALPHA suspended: native resource error; restart required";
    WorldRuntime.suspendAlpha();
    MenuBridge.log(state + ": " + error);
    PresentBridge.worldGl();
  }

  /** A Vulkan-drawn corner marker remains even if the normal HUD is unsupported. */
  static UiFrame markedHud(UiFrame original, int width, int height) {
    int bytes = original == null ? 0 : original.vertices.remaining();
    UiFrame result =
        new UiFrame(
            original == null ? width : original.width,
            original == null ? height : original.height,
            (bytes + 119) / 120 + 1);
    if (original != null) {
      result.vertices.put(original.vertices.duplicate());
      result.draws.addAll(original.draws);
      result.textures.putAll(original.textures);
    }
    int first = result.vertices.position() / 20, color;
    synchronized (missing) {
      color = missing.isEmpty() ? 0xffe8cf20 : 0xff20b5ff;
    }
    for (float[] p : new float[][] {{8, 8}, {40, 8}, {40, 16}, {8, 8}, {40, 16}, {8, 16}})
      result.vertex(p[0], p[1], 0, 0, color);
    var state =
        new UiFrame.State(
            false,
            GL_ONE,
            GL_ZERO,
            GL_ONE,
            GL_ZERO,
            GL_FUNC_ADD,
            15,
            false,
            GL_ALWAYS,
            GL_KEEP,
            GL_KEEP,
            GL_KEEP,
            0,
            255,
            255,
            GL_ALWAYS,
            0);
    result.draws.add(new UiFrame.Draw(first, 6, null, state, 0, 0, 0, 0, 0));
    result.vertices.flip();
    return result;
  }

  public static void noteMissing(String reason) {
    String key = reason == null ? "unknown" : reason;
    if (key.length() > 160) key = key.substring(0, 160);
    synchronized (missing) {
      if (missing.size() < 24 || missing.containsKey(key)) missing.merge(key, 1L, Long::sum);
      else missing.merge("other", 1L, Long::sum);
    }
  }

  public static String stats() {
    String omitted;
    synchronized (missing) {
      omitted = missing.toString();
    }
    return state
        + " | frames="
        + frames
        + " packets="
        + packets
        + " chunks="
        + chunks
        + " actors="
        + actors
        + " HUD="
        + hudFrames
        + " HUDdrawn="
        + hudDrawn
        + " omittedHUD="
        + omittedHud
        + " nativePresentFallbacks="
        + nativePresentFallbacks
        + " resolutionFallbacks="
        + resolutionFallbacks
        + " GL-final-frame-copies=0 | vehicleFramesShown="
        + vehicleFramesShown
        + " vehicleLayersShown="
        + vehicleLayersShown
        + " wheelLayersShown="
        + wheelLayersShown
        + " "
        + OwnedVehicleScene.stats()
        + " | "
        + TileAlphaState.stats()
        + " | "
        + TileStencilTarget.stats()
        + " | "
        + CutawayProfileDiagnostics.stats()
        + " | missing="
        + omitted
        + (failure.isEmpty() ? "" : " | " + failure);
  }

  public static void drawStatus() {
    if (requested() && MenuBridge.ownsRenderer() && !MenuBridge.isMainMenu()) {
      TextManager.instance.DrawString(
          UIFont.Small,
          16,
          260,
          "Vulkan 0.23.11 FULL FRAME | Vulkan frames "
              + frames
              + " | chunks "
              + chunks
              + " | actors "
              + actors,
          0.2,
          1.0,
          0.85,
          1.0);
      var circle = CutawayProfileDiagnostics.snapshot("CircleStencil");
      var attached = CutawayProfileDiagnostics.snapshot("CutawayAttached");
      if (circle.rejected() + attached.rejected() > 0)
        TextManager.instance.DrawString(
            UIFont.Small,
            16,
            296,
            "Cutaway profile rejected: "
                + circle.rejected()
                + " / "
                + attached.rejected()
                + " | "
                + (attached.rejected() > 0 ? attached.lastReason() : circle.lastReason()),
            1.0,
            0.35,
            0.2,
            1.0);
      long count;
      synchronized (missing) {
        count = missing.values().stream().mapToLong(Long::longValue).sum();
      }
      TextManager.instance.DrawString(
          UIFont.Small,
          16,
          278,
          "Missing passes: " + count + " | final GL frame copies: 0 | " + state,
          1.0,
          0.8,
          0.3,
          1.0);
    }
  }

  public static void afterFrame() {
    if (!requested()) return;
    if (owner != null && owner != Thread.currentThread()) return;
    epoch++;
    if (closeRequested || !WorldPresenter.worldReady()) close();
  }

  private static void closeHud() {
    UiFrame old = hud;
    hud = null;
    hudEpoch = -1;
    if (old != null) old.close();
  }

  public static void close() {
    if (owner != null && owner != Thread.currentThread()) {
      closeRequested = true;
      return;
    }
    if (owner == null && canvases.isEmpty() && hud == null) return;
    presentedWorld = false;
    FullFramePresent.close();
    closeHud();
    for (var c : canvases.values()) c.gpu.await();
    for (var frame : uncertain) frame.close();
    uncertain.clear();
    for (var c : canvases.values()) c.gpu.close();
    canvases.clear();
    owner = null;
    closeRequested = false;
  }
}
