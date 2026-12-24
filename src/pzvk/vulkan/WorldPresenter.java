// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL21.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.opengl.GL32.*;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashSet;
import java.util.Set;
import org.lwjgl.glfw.GLFWNativeWin32;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.MemoryUtil;
import org.lwjgl.system.Platform;
import org.lwjglx.opengl.Display;
import zombie.GameWindow;
import zombie.characters.IsoPlayer;
import zombie.core.Core;
import zombie.iso.IsoWorld;
import zombie.ui.TextManager;
import zombie.ui.UIFont;

/**
 * World present owner. Phase 1 uploads a PBO capture. Phase 2/3 owns color/depth in Vulkan. Phase 4
 * brackets native-only families with revision-safe GPU overlay segments and appends a
 * load-preserving Vulkan HUD pass before the target-to-swapchain copy.
 */
public final class WorldPresenter {
  private static final boolean FLAG = WorldSafetyPolicy.worldPresent();
  private static final boolean TARGET_FLAG = WorldSafetyPolicy.worldTarget();
  private static final boolean TARGET_TILES_FLAG =
      WorldSafetyPolicy.property("pz.vulkan.worldTargetTiles", true);
  private static final boolean TARGET_EFFECTS_FLAG =
      WorldSafetyPolicy.property("pz.vulkan.worldTargetEffects", false);
  private static final boolean TARGET_UI_FLAG =
      WorldSafetyPolicy.property("pz.vulkan.worldTargetUi", false);

  private enum ActivationStage {
    WARMUP,
    OWNER,
    DEVICE,
    WINDOW,
    PRESENTER,
    SWAPCHAIN,
    READY,
    BLOCKED
  }

  private enum TargetStage {
    DISABLED,
    PHASE1,
    QUIESCE,
    PROVEN,
    ARMED,
    BLOCKED
  }

  private static WindowsSurface window;
  private static VulkanPresenter presenter;

  /** Menu present resources awaiting owner-thread teardown after loading WORLD_GL is visible. */
  private static WindowsSurface pendingMenuSurface;

  private static VulkanPresenter pendingMenuDevice;
  private static WorldTarget target;
  private static WorldTileRenderer tileRenderer;
  private static boolean failed,
      targetFailed,
      tileTargetFailed,
      phase4Failed,
      frameFallback,
      forceGlPresent,
      targetCurrent,
      nativeBridge,
      tileBatchOpen,
      overlayOpen,
      overlayIncludesDepth;
  private static boolean startupDeferredLogged, warmupLogged, phase1EverOk;
  private static ActivationStage activationStage = ActivationStage.WARMUP;
  private static TargetStage targetStage = TARGET_FLAG ? TargetStage.PHASE1 : TargetStage.DISABLED;
  private static Thread renderOwner;
  private static ModelInterop preflightContext;
  private static int tileBatchFbo = -1, tileBatchDepth;
  private static int nativeFbo = -1,
      nativeDepth,
      expectedWorldTexture,
      expectedWorldW,
      expectedWorldH;
  private static int nativeBridgeDepth, overlayFbo = -1, overlayDepth = -1;
  private static int readyFrames,
      phase1OkFrames,
      stableWindowFrames,
      targetPreflightFrames,
      preflightW,
      preflightH;
  private static long preflightParent;
  private static boolean targetPreflightProven;
  private static String phaseDiagnostic = "";
  private static long nativeBridgeEpoch = -1,
      overlayEpoch = -1,
      overlayBaseRevision = -1,
      targetRevision;
  private static String nativeFamily = "", overlayFamily = "";
  private static volatile String status = "world present idle", lastLatchReason = "";
  private static volatile long frames,
      fallbacks,
      targetFrames,
      targetFallbacks,
      targetImports,
      targetExports,
      modelRoutes,
      compositionRoutes,
      unsupportedModelSkips,
      unsupportedModelOverlays;
  private static volatile long frameRevision,
      directTileApplies,
      tileTransitionalImports,
      tileFallbacks;
  private static volatile long directPasses,
      overlayImports,
      overlayExports,
      staleOverlayDrops,
      directUiPasses;
  private static final Set<String> reasons = new HashSet<>();
  private static final Set<String> targetReasons = new HashSet<>();
  private static int pbo, pboBytes;
  private static ByteBuffer host;
  private static long fence;
  private static Thread captureOwner;

  private WorldPresenter() {}

  public static boolean enabled() {
    return FLAG && !failed && Platform.get() == Platform.WINDOWS && MenuBridge.ownsRenderer();
  }

  public static boolean targetRequested() {
    return enabled() && TARGET_FLAG && !targetFailed && !Boolean.getBoolean("pz.vulkan.modelAudit");
  }

  static boolean targetTilesRequested() {
    return targetRequested() && TARGET_TILES_FLAG && !tileTargetFailed && targetActivationAllowed();
  }

  public static boolean targetEffectsConfigured() {
    return FLAG && TARGET_FLAG && TARGET_EFFECTS_FLAG && !phase4Failed;
  }

  public static boolean targetUiConfigured() {
    return targetEffectsConfigured()
        && TARGET_UI_FLAG
        && !Boolean.getBoolean("pz.vulkan.worldUiOff");
  }

  public static boolean targetEffectsRequested() {
    return targetRequested() && TARGET_EFFECTS_FLAG && !phase4Failed && targetActivationAllowed();
  }

  public static boolean targetUiRequested() {
    return targetEffectsRequested()
        && TARGET_UI_FLAG
        && !Boolean.getBoolean("pz.vulkan.worldUiOff");
  }

  static boolean phase4OptIn() {
    return TARGET_EFFECTS_FLAG;
  }

  static boolean directUiOptIn() {
    return TARGET_UI_FLAG;
  }

  static boolean worldReady() {
    try {
      return WorldSafetyPolicy.startupAllowed(
          GameWindow.isIngameState(),
          IsoWorld.instance != null && IsoWorld.instance.currentCell != null,
          IsoPlayer.getInstance() != null);
    } catch (Throwable ignored) {
      return false;
    }
  }

  static boolean presenterActivationAllowed() {
    return activationStage == ActivationStage.READY && presenter != null && window != null;
  }

  static boolean targetActivationAllowed() {
    return targetRequested()
        && targetStage == TargetStage.ARMED
        && WorldSafetyPolicy.targetActivationAllowed(
            presenterActivationAllowed(),
            phase1OkFrames,
            phase1EverOk,
            targetPreflightProven,
            targetPreflightFrames);
  }

  /**
   * Prevent any new render-thread external-semaphore device while the menu device awaits
   * owner-thread teardown.
   */
  static boolean sharedDeviceCreationAllowed() {
    return !MenuBridge.ownsRenderer()
        || MenuBridge.isMainMenu()
        || (pendingMenuDevice == null && pendingMenuSurface == null);
  }

  /**
   * Preserve native GL draws while presenter/target preflight drains shared interop for
   * observation.
   */
  static boolean sharedInteropSubmissionsAllowed() {
    if (activationStage != ActivationStage.READY)
      return activationStage == ActivationStage.WARMUP
          || activationStage == ActivationStage.OWNER
          || activationStage == ActivationStage.BLOCKED;
    return !TARGET_FLAG || targetStage != TargetStage.QUIESCE && targetStage != TargetStage.PROVEN;
  }

  static long frameRevision() {
    return frameRevision;
  }

  static boolean exclusiveModels() {
    return targetActivationAllowed()
        && !frameFallback
        && target != null
        && target.owner == Thread.currentThread();
  }

  public static String status() {
    return status;
  }

  public static long frames() {
    return frames;
  }

  public static long targetFrames() {
    return targetFrames;
  }

  public static long unsupportedModelSkips() {
    return unsupportedModelSkips;
  }

  /**
   * World handoff from the main menu. Loading must keep a working native GL swap path: force {@link
   * PresentBridge#worldGl()}, force-hide the Vulkan child (any thread), and never call {@code
   * close()}/{@code waitIdle} here — {@code MainScreenState.exit} is often off the render thread
   * and sync teardown stalls or fails while the child still covers LoadGameScreen. Heavy
   * menu-device destroy is deferred to the owner/render thread after WORLD_GL load frames (before
   * DirectModels flush / Phase 1). A fresh presenter is created only after {@link
   * WorldSafetyPolicy#presenterActivationAllowed}.
   */
  public static void adopt(WindowsSurface surface, VulkanPresenter device) {
    PresentBridge.worldGl();
    if (surface != null)
      try {
        surface.forceHide();
      } catch (Throwable ignored) {
      }
    // Menu exit must never waitIdle/close. If a live world surface already exists, abandon it
    // without destroy — LoadGameScreen must keep ticking on WORLD_GL.
    if ((window != null && window != surface) || (presenter != null && presenter != device)) {
      abandonSurface("menu handoff replaced live world surface without destroy");
    }
    window = null;
    presenter = null;
    // Retaining the menu VkDevice across first SharedModelTarget init correlated with AMD ntdll
    // heap corruption (0xc0000374). Queue destroy for the render thread — do not block handoff.
    queueMenuRelease(device, surface);
    resetActivation();
    status =
        "released menu surface for staged world Vulkan preflight"
            + (surfaceEnabled()
                ? (TARGET_FLAG
                    ? "; WorldTarget waits for Phase 1 + interop proof"
                    : "; Phase 1 surface opted in")
                : "; world surface disabled")
            + "; child force-hidden for WORLD_GL load; menu teardown deferred; "
            + PresentBridge.status();
    MenuBridge.log(status);
  }

  /** Return surface to menu ownership when re-entering MainScreenState. */
  public static Owned releaseSurface() {
    drainPendingMenuRelease();
    if (window == null && presenter == null) return null;
    if (presenter != null && !presenter.ownsCurrentThread()) {
      abandonSurface("menu ownership transfer requested off render thread");
      return null;
    }
    closeTarget();
    Owned owned = new Owned(window, presenter);
    window = null;
    presenter = null;
    status = "released surface to menu; " + PresentBridge.status();
    return owned;
  }

  public record Owned(WindowsSurface window, VulkanPresenter presenter) {}

  /** RenderThread frame boundary. UIManager.render is not allowed to flush model Vulkan work. */
  public static void beforeSwap() {
    // Loading screens stay on WORLD_GL; skip model/tile flush (and any fence waits) until the world
    // is ready.
    if (!worldReady()) {
      PresentBridge.worldGl();
      hideForGlPresent();
      return;
    }
    if (renderOwner == null) renderOwner = Thread.currentThread();
    else if (renderOwner != Thread.currentThread()) {
      blockActivation("RenderThread changed during world activation");
      return;
    }
    // This is the first owner-thread boundary after loading. Drain the hidden menu device before
    // DirectModels/Fog/Composition may create the one shared external-semaphore device.
    drainPendingMenuRelease();
    DirectModels.flushPending();
    flushTiles();
  }

  public static void afterSwap() {
    DirectModels.onFrame();
    WorldUi.afterFrame();
    frameRevision++;
    frameFallback = false;
    forceGlPresent = false;
    targetCurrent = false;
    nativeBridge = false;
    nativeBridgeDepth = 0;
    nativeFbo = -1;
    tileBatchOpen = false;
    tileBatchFbo = -1;
    closeOverlay();
    if (worldReady()) readyFrames++;
    else if (readyFrames != 0 || phase1OkFrames != 0 || phase1EverOk || warmupLogged) {
      // Left the in-game world; drop any half-activated present path and restart staged preflight.
      closeTarget();
      destroySurface();
      PresentBridge.worldGl();
      resetActivation();
    }
  }

  public static boolean present() {
    if (!enabled()) {
      PresentBridge.worldGl();
      return false;
    }
    if (!worldReady()) {
      // Never leave MENU_/WORLD_VULKAN_* (skipNativeSwap) active during load, and never leave the
      // child surface covering native GL progress / LoadGameScreen draws.
      PresentBridge.worldGl();
      hideForGlPresent();
      status = "WORLD_GL / world Vulkan deferred until in-game world/cell/player";
      lastLatchReason = "deferred-load";
      if (!startupDeferredLogged) {
        startupDeferredLogged = true;
        MenuBridge.log(
            "World Vulkan present deferred until in-game world/cell/player; loading screens remain"
                + " WORLD_GL; Vulkan child force-hidden; skipNativeSwap=false");
      }
      return false;
    }
    try {
      int w = Display.getFramebufferWidth(), h = Display.getFramebufferHeight();
      if (w < 1 || h < 1 || !Display.isVisible()) {
        preflightWait("WINDOW", "framebuffer not visible/ready");
        return false;
      }
      if (!advancePresenterPreflight(w, h)) return false;
      // forceGlPresent is only for pre-Phase-1 disableTarget; never permanently skip proven Phase
      // 1.
      forceGlPresent = false;
      ensure(w, h);
      window.resize(w, h);
      if (!presenter.resize(w, h, Core.getInstance().getOptionVSync())) {
        soft("swapchain size mismatch " + w + "x" + h);
        return false;
      }
      advanceTargetPreflight();
      if (targetActivationAllowed() && !frameFallback) {
        UiFrame ui = null;
        boolean uiPresented = false;
        try {
          int nativeDepth = DirectModels.defaultFramebufferDepthFormat();
          int sharedDepth = DirectModels.sharedDepthFormat(0, nativeDepth);
          WorldTarget world = ensureTarget(w, h, sharedDepth);
          if (overlayOpen) syncOverlay("frame-final");
          else if (!targetCurrent) initialImport(world, 0, nativeDepth, "frame-final");
          ui = WorldUi.committed(frameRevision);
          if (!presenter.present(world, ui)) {
            soft("Phase 2 Vulkan present out of date");
            return false;
          }
          uiPresented = true;
          if (ui != null) {
            directUiPasses++;
            markDirect("world-ui");
          }
          window.show();
          PresentBridge.worldVulkanTarget();
          frames = presenter.frames();
          targetFrames++;
          phase1OkFrames++;
          lastLatchReason = "";
          status =
              "WORLD_VULKAN_TARGET / "
                  + presenter.presentationMode()
                  + "; frames="
                  + frames
                  + "; target=VK color+depth direct; GL bridge imports="
                  + targetImports
                  + " exports="
                  + targetExports
                  + "; tileDirect="
                  + directTileApplies
                  + " tileBridge="
                  + tileTransitionalImports
                  + " targetGen="
                  + world.generation
                  + "; directPass="
                  + directPasses
                  + " nativePass="
                  + WorldEffects.nativePassCount()
                  + " overlayImport="
                  + overlayImports
                  + " overlayExport="
                  + overlayExports
                  + " staleOverlay="
                  + staleOverlayDrops
                  + "; uiDirect="
                  + directUiPasses
                  + " rev="
                  + targetRevision
                  + " modelRoutes="
                  + modelRoutes
                  + " compositionRoutes="
                  + compositionRoutes
                  + " unsupportedModelOverlay="
                  + unsupportedModelOverlays
                  + " unsupportedModelsSkipped="
                  + unsupportedModelSkips
                  + "; "
                  + PresentBridge.status();
          if (targetFrames == 1 || targetFrames % 1800 == 0)
            MenuBridge.log(
                "WORLD TARGET PRESENT frame="
                    + targetFrames
                    + " "
                    + w
                    + "x"
                    + h
                    + " "
                    + presenter.presentationMode()
                    + "; Vulkan-owned image → swapchain; host frame copies=0; transitional GL"
                    + " imports="
                    + targetImports
                    + " directPass="
                    + directPasses
                    + " nativePass="
                    + WorldEffects.nativePassCount()
                    + " overlayImport="
                    + overlayImports
                    + " overlayExport="
                    + overlayExports
                    + " uiDirect="
                    + directUiPasses
                    + " tileDirect="
                    + directTileApplies
                    + " tileBridge="
                    + tileTransitionalImports
                    + " targetGen="
                    + world.generation
                    + " modelRoutes="
                    + modelRoutes
                    + " modelOverlay="
                    + unsupportedModelOverlays
                    + " skippedModels="
                    + unsupportedModelSkips);
          return true;
        } catch (UnsupportedOperationException e) {
          disableTarget("unsupported: " + e.getMessage(), e);
        } catch (Throwable e) {
          disableTarget("device/interop error: " + e, e);
        } finally {
          if (ui != null && !uiPresented) WorldUi.restoreSidecar();
          WorldUi.finish(ui, uiPresented);
        }
      }
      // Safe whole-frame fallback / Phase 1 probe. Any routed content is restored before capture.
      restoreTarget();
      int transferred = presenter.presentBackBuffer(w, h);
      if (transferred < 0) {
        phase1OkFrames = 0;
        soft("Vulkan GPU transfer out of date");
        return false;
      }
      if (transferred == 0) {
        ByteBuffer pixels = capture(w, h);
        if (pixels == null) {
          phase1OkFrames = 0;
          soft("GL color capture failed");
          return false;
        }
        if (!presenter.present(pixels, true)) {
          phase1OkFrames = 0;
          soft("Vulkan present out of date");
          return false;
        }
      }
      // Arm skipNativeSwap only after a successful present + child show.
      window.show();
      PresentBridge.worldVulkanSurface();
      frames = presenter.frames();
      phase1EverOk = true;
      phase1OkFrames++;
      if (!TARGET_FLAG || targetFailed) lastLatchReason = "";
      status =
          "WORLD_VULKAN_SURFACE / "
              + presenter.presentationMode()
              + "; frames="
              + frames
              + "; "
              + presenter.frameTransferStatus()
              + ""
              + (TARGET_FLAG
                  ? "; targetPreflight="
                      + targetStage
                      + " "
                      + targetPreflightFrames
                      + "/"
                      + WorldSafetyPolicy.TARGET_PREFLIGHT_STABLE_FRAMES
                      + "; Phase 2 fallback="
                      + targetReasons
                      + "; targetGate="
                      + phase1OkFrames
                      + "/"
                      + WorldSafetyPolicy.PHASE1_STABLE_FRAMES
                  : "")
              + "; "
              + PresentBridge.status();
      if (frames == 1 || frames % 1800 == 0)
        MenuBridge.log(
            "WORLD VULKAN PRESENT frame="
                + frames
                + " "
                + w
                + "x"
                + h
                + " "
                + presenter.presentationMode()
                + "; "
                + presenter.frameTransferStatus()
                + "; GL swap skipped"
                + (TARGET_FLAG && !targetActivationAllowed()
                    ? "; WorldTarget gated until "
                        + WorldSafetyPolicy.PHASE1_STABLE_FRAMES
                        + " stable Phase 1 frames"
                    : ""));
      return true;
    } catch (UnsupportedOperationException e) {
      if (activationStage != ActivationStage.READY)
        blockActivation(
            "preflight-" + activationStage.toString().toLowerCase() + ": " + e.getMessage());
      else soft(e.getMessage());
      return false;
    } catch (Throwable e) {
      // Never call a possibly-corrupted driver again after an unexpected native/Vulkan failure.
      failed = true;
      phase1OkFrames = 0;
      PresentBridge.worldGl();
      lastLatchReason = "disabled: " + e;
      status = "world present disabled → WORLD_GL: " + e;
      MenuBridge.log(status);
      e.printStackTrace();
      abandonSurface("unexpected world-present failure");
      return false;
    }
  }

  private static boolean surfaceEnabled() {
    return WorldSafetyPolicy.property("pz.vulkan.worldPresentSurface", true);
  }

  public static boolean pauseSurfaceSubmissions() {
    return SurfaceDrain.active(activationStage.name());
  }

  private static boolean advancePresenterPreflight(int w, int h) {
    if (!surfaceEnabled()) {
      preflightWait("SURFACE_DISABLED", "Native window presentation selected");
      return false;
    }
    // Once visible, never enqueue another asynchronous hide before the next present.
    if (activationStage == ActivationStage.READY) return true;
    PresentBridge.worldGl();
    hideForGlPresent();
    if (activationStage == ActivationStage.BLOCKED) {
      if (lastLatchReason.isEmpty())
        lastLatchReason = "preflight-blocked: activation safety proof failed";
      status = "WORLD_GL / " + lastLatchReason;
      return false;
    }
    switch (activationStage) {
      case WARMUP -> {
        if (readyFrames < WorldSafetyPolicy.WARMUP_FRAMES) {
          status =
              "WORLD_GL / settle "
                  + readyFrames
                  + "/"
                  + WorldSafetyPolicy.WARMUP_FRAMES
                  + " before staged preflight";
          lastLatchReason = "settle " + readyFrames + "/" + WorldSafetyPolicy.WARMUP_FRAMES;
          if (!warmupLogged) {
            warmupLogged = true;
            MenuBridge.log(
                "phase=WARMUP WORLD_GL settle "
                    + WorldSafetyPolicy.WARMUP_FRAMES
                    + " frames; timer alone cannot activate Vulkan");
          }
          return false;
        }
        activationStage = ActivationStage.OWNER;
        preflightWait("OWNER", "warmup complete; proving RenderThread and deferred menu teardown");
        return false;
      }
      case OWNER -> {
        if (renderOwner == null || renderOwner != Thread.currentThread()) {
          blockActivation("preflight-owner: Display.swapBuffers is not the recorded RenderThread");
          return false;
        }
        drainPendingMenuRelease();
        if (pendingMenuDevice != null || pendingMenuSurface != null) {
          preflightWait("OWNER", "deferred menu Vulkan teardown not owner-safe yet");
          return false;
        }
        activationStage = ActivationStage.DEVICE;
        preflightWait(
            "DEVICE", "menu teardown proven; waiting for the shared GL-matched Vulkan owner");
        return false;
      }
      case DEVICE -> {
        ModelInterop context = ModelInterop.sharedContext();
        if (context == null) {
          preflightWait(
              "DEVICE",
              "shared GL-matched Vulkan owner unavailable; no second device will be created");
          return false;
        }
        String reason = context.presentPreflightReason();
        if (reason != null) {
          preflightWait("DEVICE", reason);
          return false;
        }
        if (TARGET_FLAG && !context.targetInteropProven()) {
          blockActivation(
              "preflight-device: explicit WorldTarget requested but external interop is not"
                  + " proven");
          return false;
        }
        preflightContext = context;
        stableWindowFrames = 0;
        preflightParent = 0;
        preflightW = preflightH = 0;
        activationStage = ActivationStage.WINDOW;
        preflightWait(
            "WINDOW",
            "single shared Vulkan device proven ("
                + context.name
                + "); sampling stable Win32 framebuffer");
        return false;
      }
      case WINDOW -> {
        if (preflightContext == null || preflightContext != ModelInterop.sharedContext()) {
          activationStage = ActivationStage.DEVICE;
          preflightWait("DEVICE", "shared Vulkan owner changed before window proof");
          return false;
        }
        long parent = GLFWNativeWin32.glfwGetWin32Window(Display.getWindow());
        if (parent == 0) {
          stableWindowFrames = 0;
          preflightWait("WINDOW", "Win32 parent unavailable");
          return false;
        }
        if (parent != preflightParent || w != preflightW || h != preflightH) {
          preflightParent = parent;
          preflightW = w;
          preflightH = h;
          stableWindowFrames = 1;
        } else stableWindowFrames++;
        boolean allowed =
            WorldSafetyPolicy.presenterActivationAllowed(
                readyFrames,
                renderOwner == Thread.currentThread(),
                pendingMenuDevice == null && pendingMenuSurface == null,
                preflightContext != null && preflightContext.presentPreflightReason() == null,
                stableWindowFrames);
        if (!allowed) {
          preflightWait(
              "WINDOW",
              "stable framebuffer "
                  + stableWindowFrames
                  + "/"
                  + WorldSafetyPolicy.PREFLIGHT_STABLE_FRAMES);
          return false;
        }
        activationStage = ActivationStage.PRESENTER;
        preflightWait("PRESENTER", "window stable; creating child surface on the shared device");
        return false;
      }
      case PRESENTER -> {
        long parent = GLFWNativeWin32.glfwGetWin32Window(Display.getWindow());
        if (parent != preflightParent || w != preflightW || h != preflightH) {
          activationStage = ActivationStage.WINDOW;
          stableWindowFrames = 0;
          preflightWait("WINDOW", "framebuffer changed after stability proof; restarting sample");
          return false;
        }
        if (preflightContext == null || preflightContext != ModelInterop.sharedContext()) {
          blockActivation("preflight-presenter: shared device owner changed");
          return false;
        }
        String reason = preflightContext.presentPreflightReason();
        if (reason != null) {
          preflightWait("PRESENTER", reason);
          return false;
        }
        ensure(w, h);
        if (TARGET_FLAG && !presenter.worldTargetCapable()) {
          destroySurface();
          blockActivation("preflight-presenter: target-capable shared present device not proven");
          return false;
        }
        activationStage = ActivationStage.SWAPCHAIN;
        preflightWait("SWAPCHAIN", "shared presenter created; validating hidden swapchain");
        return false;
      }
      case SWAPCHAIN -> {
        if (w != preflightW || h != preflightH) {
          destroySurface();
          activationStage = ActivationStage.WINDOW;
          stableWindowFrames = 0;
          preflightWait("WINDOW", "framebuffer changed before swapchain proof; restarting sample");
          return false;
        }
        window.resize(w, h);
        if (!presenter.resize(w, h, Core.getInstance().getOptionVSync())) {
          blockActivation("preflight-swapchain: framebuffer extent mismatch " + w + "x" + h);
          return false;
        }
        activationStage = ActivationStage.READY;
        phaseDiagnostic = "";
        lastLatchReason = "";
        MenuBridge.log(
            "phase=PHASE1_READY shared-device presenter/surface/swapchain proven on RenderThread;"
                + " next frame may arm WORLD_VULKAN_SURFACE");
        status = "WORLD_GL / Phase 1 preflight proven; activation staged for next frame";
        return false;
      }
      case READY -> {
        return true;
      }
      default -> {
        return false;
      }
    }
  }

  private static void advanceTargetPreflight() {
    if (!TARGET_FLAG || targetFailed) {
      targetStage = TargetStage.DISABLED;
      targetPreflightFrames = 0;
      targetPreflightProven = false;
      return;
    }
    if (targetStage == TargetStage.ARMED || targetStage == TargetStage.BLOCKED) return;
    if (!phase1EverOk || phase1OkFrames < WorldSafetyPolicy.PHASE1_STABLE_FRAMES) {
      targetStage = TargetStage.PHASE1;
      targetPreflightFrames = 0;
      targetPreflightProven = false;
      return;
    }
    ModelInterop context = ModelInterop.sharedContext();
    if (context == null
        || preflightContext != context
        || presenter == null
        || !presenter.usesSharedContext(context)) {
      targetStage = TargetStage.BLOCKED;
      targetPreflightProven = false;
      lastLatchReason = "target-blocked: shared device identity changed";
      MenuBridge.log("phase=TARGET_BLOCKED " + lastLatchReason + "; retaining safe Phase 1");
      return;
    }
    String reason = context.presentPreflightReason();
    if (targetStage == TargetStage.PROVEN) {
      if (reason != null) {
        targetStage = TargetStage.QUIESCE;
        targetPreflightFrames = 0;
        targetPreflightProven = false;
        lastLatchReason = "target-preflight: " + reason;
        return;
      }
      targetStage = TargetStage.ARMED;
      lastLatchReason = "";
      MenuBridge.log(
          "phase=TARGET_ARMED proof survived a RenderThread boundary; WorldTarget may initialize");
      return;
    }
    if (reason != null) {
      targetStage = TargetStage.QUIESCE;
      targetPreflightFrames = 0;
      targetPreflightProven = false;
      lastLatchReason = "target-preflight: " + reason;
      return;
    }
    targetStage = TargetStage.QUIESCE;
    targetPreflightFrames++;
    lastLatchReason =
        "target-preflight "
            + targetPreflightFrames
            + "/"
            + WorldSafetyPolicy.TARGET_PREFLIGHT_STABLE_FRAMES;
    if (targetPreflightFrames == 1)
      MenuBridge.log(
          "phase=TARGET_QUIESCE Phase 1 stable; proving same-device external interop across "
              + WorldSafetyPolicy.TARGET_PREFLIGHT_STABLE_FRAMES
              + " RenderThread frames");
    if (targetPreflightFrames < WorldSafetyPolicy.TARGET_PREFLIGHT_STABLE_FRAMES) return;
    targetPreflightProven = context.targetInteropProven() && presenter.worldTargetCapable();
    if (!targetPreflightProven) {
      targetStage = TargetStage.BLOCKED;
      lastLatchReason = "target-blocked: capability proof changed";
      MenuBridge.log("phase=TARGET_BLOCKED capability proof changed; retaining safe Phase 1");
      return;
    }
    targetStage = TargetStage.PROVEN;
    lastLatchReason = "target-preflight proven; activation staged";
    MenuBridge.log(
        "phase=TARGET_PROVEN same logical device + GL UUID + external memory/semaphores + Phase 1"
            + " stability proven ("
            + context.name
            + "); revalidating after one RenderThread boundary");
  }

  private static void preflightWait(String phase, String detail) {
    PresentBridge.worldGl();
    hideForGlPresent();
    String message = "preflight-" + phase.toLowerCase() + ": " + detail;
    status = "WORLD_GL / " + message;
    lastLatchReason = message;
    if (!message.equals(phaseDiagnostic)) {
      phaseDiagnostic = message;
      MenuBridge.log("phase=" + phase + " " + detail + "; present=WORLD_GL");
    }
  }

  private static void blockActivation(String reason) {
    activationStage = ActivationStage.BLOCKED;
    phase1OkFrames = 0;
    PresentBridge.worldGl();
    if (presenter != null || window != null) destroySurface();
    preflightWait("BLOCKED", reason);
  }

  public static void hud() {
    if (!FLAG || zombie.characters.IsoPlayer.getInstance() == null) return;
    // Full Frame reports its own presentation and native fallback counters.
    if (FullFrameMode.ownsPresentation()) return;
    String body =
        enabled()
            ? "; worldVK="
                + frames
                + (TARGET_FLAG
                    ? "; target="
                        + targetFrames
                        + " gen="
                        + (target == null ? 0 : target.generation)
                        + " tileDirect="
                        + directTileApplies
                        + " tileImport="
                        + tileTransitionalImports
                        + " direct="
                        + directPasses
                        + " native="
                        + WorldEffects.nativePassCount()
                        + " overlay="
                        + overlayImports
                        + "/"
                        + overlayExports
                        + " ui="
                        + directUiPasses
                        + " epoch="
                        + frameRevision
                        + " rev="
                        + targetRevision
                        + " stale="
                        + (DirectTiles.status().staleResultDrops() + staleOverlayDrops)
                        + " fallback="
                        + targetFallbacks
                        + " modelOverlay="
                        + unsupportedModelOverlays
                        + " modelSkip="
                        + unsupportedModelSkips
                    : "; Phase1")
            : " (flag on, inactive)";
    String latch = hudLatch();
    if (!latch.isEmpty()) body += " | latch=" + latch;
    TextManager.instance.DrawString(
        UIFont.Small, 16, 188, SurfaceDrain.hudStatus(status) + body, 0.75f, 0.95f, 1f, 1f);
  }

  /** Visible reason when flags are on but present stays WORLD_GL / target never arms. */
  private static String hudLatch() {
    if (!surfaceEnabled()) return "native window output (Vulkan world surface disabled)";
    if (failed) return lastLatchReason.isEmpty() ? "disabled" : lastLatchReason;
    if (!worldReady()) return "deferred-load";
    if (activationStage == ActivationStage.BLOCKED)
      return lastLatchReason.isEmpty() ? "preflight-blocked" : lastLatchReason;
    if (!presenterActivationAllowed())
      return activationStage == ActivationStage.WARMUP
          ? "warmup " + readyFrames + "/" + WorldSafetyPolicy.WARMUP_FRAMES
          : "preflight-" + activationStage.toString().toLowerCase();
    if (PresentBridge.mode() == PresentBridge.Mode.WORLD_GL) {
      if (!lastLatchReason.isEmpty()) return lastLatchReason;
      if (!reasons.isEmpty()) return reasons.iterator().next();
      return status == null || status.isEmpty() ? "WORLD_GL" : status;
    }
    if (TARGET_FLAG && !targetFailed && targetFrames == 0 && phase1EverOk) {
      if (targetStage == TargetStage.BLOCKED)
        return lastLatchReason.isEmpty() ? "target-blocked" : lastLatchReason;
      if (phase1OkFrames < WorldSafetyPolicy.PHASE1_STABLE_FRAMES)
        return "phase1-gate " + phase1OkFrames + "/" + WorldSafetyPolicy.PHASE1_STABLE_FRAMES;
      if (!targetActivationAllowed())
        return "target-preflight "
            + targetPreflightFrames
            + "/"
            + WorldSafetyPolicy.TARGET_PREFLIGHT_STABLE_FRAMES;
      if (!targetReasons.isEmpty()) return "target-skip: " + targetReasons.iterator().next();
      return "target-pending";
    }
    if (targetFailed && !targetReasons.isEmpty())
      return "target-off: " + targetReasons.iterator().next();
    return "";
  }

  public static void close() {
    drainPendingMenuRelease();
    closeTarget();
    destroySurface();
    releaseCapture();
    failed = false;
    targetFailed = false;
    tileTargetFailed = false;
    phase4Failed = false;
    frameFallback = false;
    forceGlPresent = false;
    resetActivation();
    status = "world present closed";
  }

  static void prepareWorldUi(UiFrame frame) {
    if (!targetUiRequested() || frameFallback || presenter == null || target == null)
      throw new UnsupportedOperationException("world target UI unavailable");
    DirectModels.flushPending();
    flushTiles();
    if (frameRevision < 0 || target.owner != Thread.currentThread())
      throw new UnsupportedOperationException("world target UI thread/epoch");
    presenter.prepareWorldUi(target, frame);
  }

  /** Resolve a supported full-frame model batch to the imported Vulkan target. */
  static int modelDestination(int destination, int w, int h, int depthFormat) {
    // Never construct WorldTarget from model draws until Phase 1 has proven the present path.
    if (!targetActivationAllowed() || frameFallback || presenter == null) return destination;
    int fw = Display.getFramebufferWidth(), fh = Display.getFramebufferHeight();
    // Partial SharedModelTarget sizes (1024x1024 characters, etc.) stay on DirectModels.
    // Do not frameFallback — that previously latched WORLD_GL via forceGlPresent and blocked
    // Phase 1 recovery / WorldTarget forever once soft() reset phase1OkFrames.
    if (!WorldSafetyPolicy.modelDrawIsFullFrame(w, h, fw, fh)) return destination;
    try {
      WorldTarget world = ensureTarget(w, h, depthFormat);
      syncOverlayBeforeDirect("models");
      if (!targetCurrent || world.trackedFbo != destination)
        initialImport(world, destination, depthFormat, "models");
      if (expectedWorldTexture == 0
          || expectedWorldW != w
          || expectedWorldH != h
          || world.trackedColor != expectedWorldTexture) {
        frameFallback("model destination is not the known composition source texture");
        return destination;
      }
      modelRoutes++;
      return world.framebuffer();
    } catch (Throwable e) {
      disableTarget("model route: " + e, e);
      return destination;
    }
  }

  static void modelWritten(int requested, int resolved) {
    if (target != null && resolved == target.fbo && requested != resolved) {
      target.modelWritten();
      targetCurrent = true;
      markDirect("models");
    }
  }

  /**
   * Render-thread Phase 3 route. True means the matching native chunk composite must be skipped.
   */
  static boolean applyTile(
      SharedTileOutput output,
      zombie.core.textures.TextureDraw command,
      zombie.core.textures.Texture cacheColor,
      long expectedFrameRevision) {
    if (!targetTilesRequested())
      return tileFallback(
          TARGET_TILES_FLAG
              ? "world target tiles unavailable"
              : "disabled by pz.vulkan.worldTargetTiles=false");
    if (expectedFrameRevision != frameRevision)
      return tileFallback("tile command crossed frame revision");
    int destination = -1, nativeDepth = -1;
    try (MemoryStack s = MemoryStack.stackPush()) {
      DirectModels.flushPending();
      var shader = zombie.core.SceneShaderStore.chunkRenderShader;
      if (shader == null || glGetInteger(GL_CURRENT_PROGRAM) != shader.getID())
        throw new UnsupportedOperationException("native chunk shader/state");
      if (command.tex1 == null || command.tex2 != null || command.useAttribArray != -1)
        throw new UnsupportedOperationException("chunk composite texture layout");
      if (glIsEnabled(GL_STENCIL_TEST)
          || glIsEnabled(GL_COLOR_LOGIC_OP)
          || glIsEnabled(GL_CULL_FACE)
          || glIsEnabled(GL_FRAMEBUFFER_SRGB)
          || glGetInteger(GL_SAMPLES) > 1)
        throw new UnsupportedOperationException("chunk composite raster state");
      if (glIsEnabled(GL_ALPHA_TEST) && glGetInteger(GL_ALPHA_TEST_FUNC) != GL_ALWAYS)
        throw new UnsupportedOperationException("chunk composite alpha test");
      if (glIsEnabled(GL_POLYGON_OFFSET_FILL))
        throw new UnsupportedOperationException("chunk composite polygon offset");
      var range = s.mallocFloat(2);
      glGetFloatv(GL_DEPTH_RANGE, range);
      if (range.get(0) != 0 || range.get(1) != 1)
        throw new UnsupportedOperationException("chunk composite depth range");
      destination = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
      var depth = DirectModels.depthTarget(destination);
      nativeDepth = depth.format();
      int w = depth.width(),
          h = depth.height(),
          fw = Display.getFramebufferWidth(),
          fh = Display.getFramebufferHeight();
      if (w != fw || h != fh)
        throw new UnsupportedOperationException(
            "chunk destination is transitional " + w + "x" + h + " vs " + fw + "x" + fh);
      int sharedDepth = DirectModels.sharedDepthFormat(destination, nativeDepth);
      if (sharedDepth != nativeDepth)
        throw new UnsupportedOperationException("chunk depth needs transitional format bridge");
      var viewport = s.mallocInt(4);
      glGetIntegerv(GL_VIEWPORT, viewport);
      if (viewport.get(0) != 0
          || viewport.get(1) != 0
          || viewport.get(2) != w
          || viewport.get(3) != h)
        throw new UnsupportedOperationException("chunk composite viewport");
      int sx = 0, sy = 0, sw = w, sh = h;
      if (glIsEnabled(GL_SCISSOR_TEST)) {
        var scissor = s.mallocInt(4);
        glGetIntegerv(GL_SCISSOR_BOX, scissor);
        sx = Math.max(0, scissor.get(0));
        sy = Math.max(0, scissor.get(1));
        int ex = Math.min(w, scissor.get(0) + scissor.get(2)),
            ey = Math.min(h, scissor.get(1) + scissor.get(3));
        sw = ex - sx;
        sh = ey - sy;
        if (sw <= 0 || sh <= 0) return true;
      }
      int equation = glGetInteger(GL_BLEND_EQUATION_RGB);
      if (equation != glGetInteger(GL_BLEND_EQUATION_ALPHA))
        throw new UnsupportedOperationException("chunk separate blend equations");
      int mask = 0;
      var colorMask = s.malloc(4);
      glGetBooleanv(GL_COLOR_WRITEMASK, colorMask);
      for (int i = 0; i < 4; i++) if (colorMask.get(i) != 0) mask |= 1 << i;
      var state =
          new TileFrame.State(
              glIsEnabled(GL_BLEND),
              glGetInteger(GL_BLEND_SRC_RGB),
              glGetInteger(GL_BLEND_DST_RGB),
              glGetInteger(GL_BLEND_SRC_ALPHA),
              glGetInteger(GL_BLEND_DST_ALPHA),
              equation,
              mask,
              glIsEnabled(GL_DEPTH_TEST),
              glGetBoolean(GL_DEPTH_WRITEMASK),
              glGetInteger(GL_DEPTH_FUNC),
              false);
      Sampling sampling = sampling(cacheColor, output.w, output.h);
      var draw =
          WorldTileDraw.capture(
              command,
              state,
              sx,
              sy,
              sw,
              sh,
              sampling.minLinear,
              sampling.magLinear,
              sampling.mipLinear);
      WorldTarget world = ensureTarget(w, h, sharedDepth);
      if (tileBatchOpen && tileBatchFbo != destination) flushTiles();
      syncOverlayBeforeDirect("tiles");
      if (targetCurrent && world.trackedFbo != destination)
        throw new UnsupportedOperationException("chunk target ordering changed");
      if (!targetCurrent) {
        initialImport(world, destination, nativeDepth, "tiles");
        tileTransitionalImports++;
      }
      if (tileRenderer == null) tileRenderer = new WorldTileRenderer(presenter);
      tileRenderer.draw(world, output, draw);
      directTileApplies++;
      targetCurrent = true;
      markDirect("tiles");
      tileBatchOpen = true;
      tileBatchFbo = destination;
      tileBatchDepth = nativeDepth;
      return true;
    } catch (UnsupportedOperationException e) {
      flushTiles();
      return tileFallback(e.getMessage());
    } catch (Throwable e) {
      flushTiles();
      tileTargetFailed = true;
      targetCurrent = false;
      tileFallback("direct tile device/interop error: " + e);
      if (VulkanPresenter.isDeviceLost(e)) {
        disableTarget("direct tile device loss: " + e, e);
        return false;
      }
      if (tileRenderer != null) {
        tileRenderer = null;
        MenuBridge.log("World tile renderer resources abandoned after unexpected failure");
      }
      if (!isExpected(e)) e.printStackTrace();
      return false;
    }
  }

  private record Sampling(boolean minLinear, boolean magLinear, boolean mipLinear) {}

  private static Sampling sampling(zombie.core.textures.Texture texture, int w, int h) {
    if (texture == null || texture.getID() <= 0)
      throw new UnsupportedOperationException("chunk cache texture unavailable");
    int active = glGetInteger(org.lwjgl.opengl.GL13.GL_ACTIVE_TEXTURE),
        bound = glGetInteger(GL_TEXTURE_BINDING_2D),
        cached = zombie.core.textures.Texture.lastTextureID;
    try {
      org.lwjgl.opengl.GL13.glActiveTexture(org.lwjgl.opengl.GL13.GL_TEXTURE0);
      glBindTexture(GL_TEXTURE_2D, texture.getID());
      if (glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH) != w
          || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT) != h)
        throw new UnsupportedOperationException("chunk cache dimensions changed");
      int min = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER),
          mag = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER);
      boolean mipped = min >= GL_NEAREST_MIPMAP_NEAREST && min <= GL_LINEAR_MIPMAP_LINEAR;
      if ((!mipped && min != GL_NEAREST && min != GL_LINEAR)
          || (mag != GL_NEAREST && mag != GL_LINEAR))
        throw new UnsupportedOperationException("chunk cache sampling " + min + "/" + mag);
      int ws = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S),
          wt = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T);
      if ((ws != GL_CLAMP && ws != org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE)
          || (wt != GL_CLAMP && wt != org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE))
        throw new UnsupportedOperationException("chunk cache wrap " + ws + "/" + wt);
      return new Sampling(
          min == GL_LINEAR || min == GL_LINEAR_MIPMAP_NEAREST || min == GL_LINEAR_MIPMAP_LINEAR,
          mag == GL_LINEAR,
          min == GL_NEAREST_MIPMAP_LINEAR || min == GL_LINEAR_MIPMAP_LINEAR);
    } finally {
      glBindTexture(GL_TEXTURE_2D, bound);
      zombie.core.textures.Texture.lastTextureID = cached;
      org.lwjgl.opengl.GL13.glActiveTexture(active);
    }
  }

  private static boolean tileFallback(String reason) {
    tileFallbacks++;
    String why = reason == null ? "unknown" : reason;
    if (targetReasons.add("tile: " + why))
      MenuBridge.log("World target tile transitional fallback: " + why);
    return false;
  }

  /**
   * Deterministic boundary before the next native draw family; batches full-frame bridge copies.
   */
  static void flushTiles() {
    if (!tileBatchOpen) return;
    int destination = tileBatchFbo, depthFormat = tileBatchDepth;
    tileBatchOpen = false;
    tileBatchFbo = -1;
    if (target == null || !targetCurrent) return;
    try {
      exportTarget(destination, depthFormat, true, "tile-fallback");
      tileTransitionalImports++;
      targetCurrent = false;
    } catch (Throwable e) {
      tileTargetFailed = true;
      targetCurrent = false;
      tileFallback("tile batch export: " + e);
      if (!isExpected(e)) e.printStackTrace();
    }
  }

  /** Phase 4 unsupported-model policy: append native draws to an ordered overlay segment. */
  static boolean skipUnsupportedModel(String reason) {
    if (!exclusiveModels()) return false;
    String why = reason == null ? "unknown" : reason;
    if (targetEffectsRequested())
      try {
        DirectModels.flushPending();
        flushTiles();
        int destination = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
        var depth = DirectModels.depthTarget(destination);
        if ((targetCurrent || overlayOpen) && depth.format() != target.depthGlFormat) {
          unsupportedModelSkips++;
          if (targetReasons.add("model depth skip: " + why))
            MenuBridge.log(
                "World target cannot safely overlay unsupported model across depth formats "
                    + target.depthGlFormat
                    + "→"
                    + depth.format()
                    + ": "
                    + why);
          return true;
        }
        if (depth.width() != target.width || depth.height() != target.height) {
          frameFallback(
              "unsupported model target "
                  + depth.width()
                  + "x"
                  + depth.height()
                  + " vs "
                  + target.width
                  + "x"
                  + target.height);
          return false;
        }
        if (overlayOpen && overlayFbo != destination)
          syncOverlay("unsupported-model-target-change");
        if (!overlayOpen && targetCurrent) {
          if (target.trackedFbo != destination) {
            frameFallback(
                "unsupported model destination changed " + target.trackedFbo + "→" + destination);
            return false;
          }
          exportTarget(destination, depth.format(), true, "unsupported-model");
          targetCurrent = false;
        }
        unsupportedModelOverlays++;
        WorldEffects.nativePass("unsupported-model", why);
        if (targetReasons.add("model overlay: " + why))
          MenuBridge.log(
              "World target routed unsupported model through ordered GPU overlay: " + why);
        return false;
      } catch (Throwable e) {
        disablePhase4("unsupported model bridge: " + why + " / " + e, e);
        return false;
      }
    // Preserve the Phase 2/3 exclusive policy for the explicit Phase 4 bisect.
    unsupportedModelSkips++;
    if (targetReasons.add("model skip: " + why))
      MenuBridge.log(
          "World target skipped unsupported model draw while Phase 4 effects are disabled: " + why);
    return true;
  }

  static int compositionSource(int source, int w, int h) {
    expectedWorldTexture = source;
    expectedWorldW = w;
    expectedWorldH = h;
    if (!targetRequested() || frameFallback || target == null) return source;
    try {
      syncOverlayBeforeDirect("composition");
      if (!targetCurrent) return source;
      if (target.tracksTexture(source, w, h)) return target.colorTexture();
      compositionFallback("composition source changed");
      return source;
    } catch (Throwable e) {
      disableTarget("composition source: " + e, e);
      return source;
    }
  }

  static int compositionDestination(int destination, int w, int h) {
    if (!targetRequested()
        || frameFallback
        || target == null
        || target.width != w
        || target.height != h) return destination;
    try {
      tileBatchOpen = false;
      tileBatchFbo = -1;
      if (!targetCurrent) target.clearDepth();
      return target.framebuffer();
    } catch (Throwable e) {
      disableTarget("composition destination: " + e, e);
      return destination;
    }
  }

  static void compositionWritten(int requested, int resolved) {
    if (target == null || resolved != target.fbo || requested == resolved) return;
    try {
      target.compositionWritten();
      targetCurrent = true;
      compositionRoutes++;
      markDirect("composition");
      // Seed one ordered GPU-only GL overlay for post-composition effects and fallback UI.
      exportTarget(requested, -1, false, "post-composition");
      tileBatchOpen = false;
      tileBatchFbo = -1;
    } catch (Throwable e) {
      disableTarget("composition export bridge: " + e, e);
    }
  }

  static void compositionFallback(String reason) {
    if (!targetRequested() || frameFallback || target == null || target.trackedFbo < 0) return;
    try {
      tileBatchOpen = false;
      tileBatchFbo = -1;
      if (overlayOpen) {
        targetCurrent = false;
      } else if (targetCurrent) {
        exportTarget(target.trackedFbo, target.depthGlFormat, true, "composition-fallback");
        targetCurrent = false;
      }
      if (reason != null && targetReasons.add("composition bridge: " + reason))
        MenuBridge.log("World target restored for native composition: " + reason);
    } catch (Throwable e) {
      disableTarget("native composition bridge: " + e, e);
    }
  }

  /** Flush routed models into the tracked GL world FBO before a native transitional pass. */
  public static void beginNativeBridge(String family) {
    if (!targetEffectsRequested()) return;
    DirectModels.flushPending();
    flushTiles();
    if (!exclusiveModels() || target == null || target.trackedFbo < 0) return;
    if (nativeBridgeDepth > 0) {
      nativeBridgeDepth++;
      return;
    }
    try {
      if (overlayOpen) {
        if (overlayEpoch != frameRevision)
          throw new UnsupportedOperationException("native overlay crossed frame epoch");
        nativeFbo = overlayFbo;
        nativeDepth = overlayDepth;
      } else {
        if (!targetCurrent) return;
        nativeFbo = target.trackedFbo;
        nativeDepth = target.depthGlFormat;
        exportTarget(nativeFbo, nativeDepth, true, family);
      }
      targetCurrent = false;
      nativeBridge = true;
      nativeBridgeDepth = 1;
      nativeBridgeEpoch = frameRevision;
      nativeFamily = family == null ? "native" : family;
    } catch (Throwable e) {
      disablePhase4(family + " pre-bridge: " + e, e);
    }
  }

  /** Re-import a native transitional pass so later Vulkan models/composition retain order. */
  public static void endNativeBridge(String family) {
    if (!targetEffectsRequested()) return;
    if (nativeBridgeDepth > 1) {
      nativeBridgeDepth--;
      return;
    }
    if (!nativeBridge || nativeBridgeDepth == 0 || target == null) return;
    String completed = nativeFamily.isEmpty() ? (family == null ? "native" : family) : nativeFamily;
    nativeBridge = false;
    nativeBridgeDepth = 0;
    nativeFbo = -1;
    nativeFamily = "";
    try {
      if (nativeBridgeEpoch != frameRevision)
        throw new UnsupportedOperationException("native bridge crossed frame epoch");
      syncOverlay(completed);
    } catch (Throwable e) {
      disablePhase4(family + " post-bridge: " + e, e);
    }
  }

  private static void initialImport(WorldTarget world, int source, int depthFormat, String family) {
    if (overlayOpen) throw new IllegalStateException("initial import while overlay is open");
    if (depthFormat < 0) world.importColorFromGl(source);
    else world.importFromGl(source, depthFormat);
    targetImports++;
    targetRevision++;
    targetCurrent = true;
  }

  private static void exportTarget(
      int destination, int depthFormat, boolean includeDepth, String family) {
    if (target == null || !targetCurrent)
      throw new IllegalStateException("export without a current world target");
    if (overlayOpen) throw new IllegalStateException("overlay already open: " + overlayFamily);
    target.exportToGl(destination, includeDepth ? depthFormat : -1);
    targetExports++;
    overlayExports++;
    overlayOpen = true;
    overlayIncludesDepth = includeDepth;
    overlayFbo = destination;
    overlayDepth = depthFormat;
    overlayEpoch = frameRevision;
    overlayBaseRevision = targetRevision;
    overlayFamily = family == null ? "native" : family;
    WorldEffects.overlayExported(overlayFamily);
  }

  private static void syncOverlayBeforeDirect(String family) {
    if (overlayOpen) syncOverlay(family == null ? "direct-boundary" : family);
  }

  private static void syncOverlay(String family) {
    if (!overlayOpen) return;
    if (target == null) throw new IllegalStateException("overlay import without target");
    String opened = overlayFamily;
    int source = overlayFbo, depthFormat = overlayDepth;
    boolean withDepth = overlayIncludesDepth;
    long epoch = overlayEpoch, base = overlayBaseRevision;
    if (epoch != frameRevision || base != targetRevision) {
      staleOverlayDrops++;
      closeOverlay();
      throw new UnsupportedOperationException(
          "stale overlay "
              + opened
              + " epoch="
              + epoch
              + "/"
              + frameRevision
              + " revision="
              + base
              + "/"
              + targetRevision);
    }
    if (withDepth) target.importFromGl(source, depthFormat);
    else target.importColorFromGl(source);
    targetImports++;
    overlayImports++;
    targetRevision++;
    targetCurrent = true;
    WorldEffects.overlayImported(
        opened + (family == null || family.equals(opened) ? "" : "→" + family));
    closeOverlay();
  }

  private static void markDirect(String family) {
    if (overlayOpen)
      throw new IllegalStateException(
          "direct " + family + " would overwrite open overlay " + overlayFamily);
    targetRevision++;
    directPasses++;
    WorldEffects.direct(family);
  }

  private static void closeOverlay() {
    overlayOpen = false;
    overlayIncludesDepth = false;
    overlayFbo = -1;
    overlayDepth = -1;
    overlayEpoch = -1;
    overlayBaseRevision = -1;
    overlayFamily = "";
  }

  private static void ensure(int w, int h) {
    if (presenter != null && window != null) return;
    if (renderOwner == null || renderOwner != Thread.currentThread())
      throw new UnsupportedOperationException(
          "presenter creation is not on the recorded RenderThread");
    if (pendingMenuDevice != null || pendingMenuSurface != null)
      throw new UnsupportedOperationException("deferred menu release pending");
    if (preflightContext == null || preflightContext != ModelInterop.sharedContext())
      throw new UnsupportedOperationException("shared GL-matched Vulkan device unavailable");
    String reason = preflightContext.presentPreflightReason();
    if (reason != null) throw new UnsupportedOperationException(reason);
    long parent = GLFWNativeWin32.glfwGetWin32Window(Display.getWindow());
    if (parent == 0 || parent != preflightParent)
      throw new UnsupportedOperationException("Win32 parent changed after preflight");
    WindowsSurface candidate = new WindowsSurface(parent, w, h);
    try {
      presenter = new VulkanPresenter(candidate, preflightContext, TARGET_FLAG);
      window = candidate;
    } catch (RuntimeException | Error t) {
      try {
        candidate.close();
      } catch (Throwable ignored) {
      }
      throw t;
    }
    MenuBridge.log("World Vulkan present device: " + presenter.deviceName());
  }

  private static WorldTarget ensureTarget(int w, int h, int depthFormat) {
    if (presenter == null)
      throw new UnsupportedOperationException("world presenter not initialized");
    if (!targetActivationAllowed() && target == null)
      throw new UnsupportedOperationException(
          "world target activation gated until Phase 1 is stable");
    if (target != null && target.matches(w, h, depthFormat)) return target;
    restoreTarget();
    closeTarget();
    // Serialize against model GL↔VK traffic before the first full-frame external image create.
    DirectModels.flushPending();
    try {
      org.lwjgl.opengl.GL11.glFinish();
    } catch (Throwable ignored) {
    }
    target = new WorldTarget(presenter, w, h, depthFormat);
    targetCurrent = false;
    targetRevision++;
    closeOverlay();
    MenuBridge.log(
        (targetEffectsRequested() ? "Phase 4" : "Phase 3")
            + " world target generation "
            + target.generation
            + ": "
            + w
            + "x"
            + h
            + " RGBA8 + depth "
            + depthFormat
            + " on "
            + presenter.deviceName());
    return target;
  }

  private static ByteBuffer capture(int w, int h) {
    if (captureOwner == null) captureOwner = Thread.currentThread();
    if (!WorldSafetyPolicy.mayDestroy(captureOwner))
      throw new UnsupportedOperationException("world present capture used off render thread");
    int bytes = Math.multiplyExact(Math.multiplyExact(w, h), 4);
    if (bytes > 256 * 1024 * 1024)
      throw new UnsupportedOperationException("world present frame exceeds 256 MiB");
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        pack = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
    int[] names = {
      GL_PACK_ALIGNMENT,
      GL_PACK_ROW_LENGTH,
      GL_PACK_SKIP_PIXELS,
      GL_PACK_SKIP_ROWS,
      GL_PACK_SWAP_BYTES
    };
    int[] saved = new int[names.length];
    for (int i = 0; i < names.length; i++) saved[i] = glGetInteger(names[i]);
    try {
      if (pbo == 0 || pboBytes != bytes) {
        if (pbo != 0) glDeleteBuffers(pbo);
        pbo = glGenBuffers();
        pboBytes = bytes;
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        glBufferData(GL_PIXEL_PACK_BUFFER, bytes, GL_STREAM_READ);
      } else glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], i == 0 ? 4 : 0);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, 0);
      int format = presenter.bgra() ? org.lwjgl.opengl.GL12.GL_BGRA : GL_RGBA;
      WorldFrameCapture.readPixels(0, 0, w, h, format, GL_UNSIGNED_BYTE, 0L);
      if (fence != 0) {
        glDeleteSync(fence);
        fence = 0;
      }
      fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
      glFlush();
      int wait = glClientWaitSync(fence, GL_SYNC_FLUSH_COMMANDS_BIT, 2_000_000_000L);
      if (wait == GL_WAIT_FAILED || wait == GL_TIMEOUT_EXPIRED)
        throw new UnsupportedOperationException("world present PBO fence " + wait);
      glDeleteSync(fence);
      fence = 0;
      ByteBuffer mapped = glMapBuffer(GL_PIXEL_PACK_BUFFER, GL_READ_ONLY, bytes, null);
      if (mapped == null) throw new UnsupportedOperationException("world present PBO map failed");
      try {
        if (host == null || host.capacity() != bytes) {
          if (host != null) MemoryUtil.memFree(host);
          host = MemoryUtil.memAlloc(bytes).order(ByteOrder.nativeOrder());
        }
        host.clear();
        MemoryUtil.memCopy(MemoryUtil.memAddress(mapped), MemoryUtil.memAddress(host), bytes);
        host.limit(bytes);
      } finally {
        if (!glUnmapBuffer(GL_PIXEL_PACK_BUFFER))
          throw new UnsupportedOperationException("world present PBO unmap lost");
      }
      return host;
    } finally {
      glBindBuffer(GL_PIXEL_PACK_BUFFER, pack);
      for (int i = 0; i < names.length; i++) glPixelStorei(names[i], saved[i]);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
    }
  }

  /** Hide the Win32 Vulkan child so native GL swap is visible (loading UI / WORLD_GL fallback). */
  private static void hideForGlPresent() {
    if (window != null)
      try {
        window.forceHide();
      } catch (Throwable ignored) {
      }
    if (pendingMenuSurface != null)
      try {
        pendingMenuSurface.forceHide();
      } catch (Throwable ignored) {
      }
  }

  private static void queueMenuRelease(VulkanPresenter device, WindowsSurface surface) {
    if (pendingMenuDevice != null || pendingMenuSurface != null) {
      // Handoff must stay non-blocking: never waitIdle/close a prior pending device here, even on
      // the owner thread (MainScreenState.exit can share that thread and must not stall LoadGame).
      VulkanPresenter priorDevice = pendingMenuDevice;
      WindowsSurface priorSurface = pendingMenuSurface;
      pendingMenuDevice = null;
      pendingMenuSurface = null;
      if (priorSurface != null)
        try {
          priorSurface.forceHide();
        } catch (Throwable ignored) {
        }
      if (priorDevice != null || priorSurface != null) {
        MenuBridge.log(
            "Prior menu present resources abandoned without destruction (handoff must not"
                + " waitIdle)");
      }
    }
    pendingMenuDevice = device;
    pendingMenuSurface = surface;
    if (surface != null)
      try {
        surface.forceHide();
      } catch (Throwable ignored) {
      }
  }

  /** Owner-thread destroy of the menu present device queued at handoff. Safe no-op off-thread. */
  private static void drainPendingMenuRelease() {
    VulkanPresenter device = pendingMenuDevice;
    WindowsSurface surface = pendingMenuSurface;
    if (device == null && surface == null) return;
    boolean owns = device != null ? device.ownsCurrentThread() : surface.ownsCurrentThread();
    if (!WorldSafetyPolicy.handoffMayDestroy(owns)) {
      if (surface != null)
        try {
          surface.forceHide();
        } catch (Throwable ignored) {
        }
      return;
    }
    pendingMenuDevice = null;
    pendingMenuSurface = null;
    try {
      if (device != null) device.close();
    } catch (Throwable e) {
      MenuBridge.log("Deferred menu presenter cleanup (abandoned): " + e);
    }
    try {
      if (surface != null) surface.close();
    } catch (Throwable e) {
      MenuBridge.log("Deferred menu surface cleanup (abandoned): " + e);
    }
    MenuBridge.log("Deferred menu Vulkan teardown completed on render thread");
  }

  private static void soft(String reason) {
    // Never leave skipNativeSwap armed without a successful presenter frame.
    PresentBridge.worldGl();
    fallbacks++;
    phase1OkFrames = 0;
    if (reason != null) lastLatchReason = reason;
    if (reason != null && reasons.add(reason)) {
      status = "fallback WORLD_GL: " + reason;
      MenuBridge.log("World Vulkan present fallback: " + reason);
    } else status = "fallback WORLD_GL; " + PresentBridge.status();
    hideForGlPresent();
  }

  private static void frameFallback(String reason) {
    frameFallback = true;
    targetFallbacks++;
    // Before WorldTarget is armed, skip only the target route for this frame. Do not force
    // WORLD_GL / hide the child — that blocked Phase 1 after soft() reset phase1OkFrames and
    // left HUD stuck at present=WORLD_GL with a frozen worldVK counter.
    if (!targetActivationAllowed()) {
      if (reason != null && targetReasons.add(reason))
        MenuBridge.log(
            "World target frame skipped (activation gated; Phase 1 continues): " + reason);
      restoreTarget();
      return;
    }
    if (reason != null && targetReasons.add(reason))
      MenuBridge.log("World target frame fallback to Phase 1: " + reason);
    restoreTarget();
  }

  private static void disableTarget(String reason, Throwable error) {
    targetFailed = true;
    frameFallback = true;
    forceGlPresent = !phase1EverOk;
    targetFallbacks++;
    if (targetReasons.add(reason))
      MenuBridge.log(
          "World target disabled; safe "
              + (phase1EverOk ? "Phase 1" : "WORLD_GL")
              + " fallback: "
              + reason);
    if (VulkanPresenter.isDeviceLost(error)) {
      failed = true;
      PresentBridge.worldGl();
      abandonSurface("Vulkan device lost while disabling target");
    } else if (error != null && !isExpected(error)) {
      abandonTarget("unexpected target/interop failure");
      if (!phase1EverOk) {
        failed = true;
        PresentBridge.worldGl();
        abandonSurface("unsafe WorldTarget init before Phase 1 proof");
      }
    } else {
      restoreTarget();
      closeTarget();
      if (!phase1EverOk) {
        PresentBridge.worldGl();
        hideForGlPresent();
      }
    }
    if (error != null && !isExpected(error)) error.printStackTrace();
  }

  private static void resetActivation() {
    readyFrames = 0;
    phase1OkFrames = 0;
    phase1EverOk = false;
    warmupLogged = false;
    startupDeferredLogged = false;
    forceGlPresent = false;
    activationStage = ActivationStage.WARMUP;
    targetStage = TARGET_FLAG && !targetFailed ? TargetStage.PHASE1 : TargetStage.DISABLED;
    renderOwner = null;
    preflightContext = null;
    stableWindowFrames = 0;
    preflightParent = 0;
    preflightW = 0;
    preflightH = 0;
    targetPreflightFrames = 0;
    targetPreflightProven = false;
    phaseDiagnostic = "";
    lastLatchReason = "";
  }

  private static void disablePhase4(String reason, Throwable error) {
    if (!TARGET_EFFECTS_FLAG) {
      disableTarget(reason, error);
      return;
    }
    phase4Failed = true;
    frameFallback = true;
    targetFallbacks++;
    if (VulkanPresenter.isDeviceLost(error)) {
      WorldUi.phase4Fallback(reason);
      disableTarget("Phase 4 device loss: " + reason, error);
      return;
    }
    boolean usable =
        target != null
            && presenter != null
            && target.owner == Thread.currentThread()
            && presenter.ownsCurrentThread();
    if (overlayOpen) {
      targetCurrent = false;
      closeOverlay();
    } else if (error != null && !isExpected(error)) {
      targetFailed = true;
      abandonTarget("unexpected Phase 4 failure");
      usable = false;
    } else if (usable) restoreTarget();
    nativeBridge = false;
    nativeBridgeDepth = 0;
    nativeFbo = -1;
    nativeFamily = "";
    WorldUi.phase4Fallback(reason);
    WorldSafetyPolicy.Fallback fallback =
        WorldSafetyPolicy.phase4Failure(usable, presenter != null);
    String message =
        "Phase 4 disabled; soft fallback to "
            + (fallback == WorldSafetyPolicy.Fallback.PHASE_3
                ? "Phase 3"
                : fallback == WorldSafetyPolicy.Fallback.PHASE_1 ? "Phase 1" : "WORLD_GL")
            + ": "
            + reason;
    if (targetReasons.add("phase4: " + reason)) MenuBridge.log(message);
    status = message;
    if (error != null && !isExpected(error)) error.printStackTrace();
  }

  private static boolean isExpected(Throwable e) {
    return e instanceof UnsupportedOperationException || e instanceof IllegalArgumentException;
  }

  private static void restoreTarget() {
    tileBatchOpen = false;
    tileBatchFbo = -1;
    if (target == null) return;
    if (overlayOpen) {
      // The GL side is the complete whole-frame fallback for this ordered segment.
      targetCurrent = false;
      closeOverlay();
      return;
    }
    if (!targetCurrent) return;
    try {
      int destination = target.trackedFbo >= 0 ? target.trackedFbo : 0;
      int depthFormat =
          destination == 0 ? DirectModels.defaultFramebufferDepthFormat() : target.depthGlFormat;
      target.exportToGl(destination, depthFormat);
      targetExports++;
      targetCurrent = false;
    } catch (Throwable e) {
      if (targetReasons.add("restore failed: " + e))
        MenuBridge.log("World target restore failed: " + e);
    }
  }

  private static void closeTarget() {
    WorldTileRenderer tiles = tileRenderer;
    tileRenderer = null;
    WorldTarget old = target;
    target = null;
    targetCurrent = false;
    nativeBridge = false;
    nativeBridgeDepth = 0;
    nativeFbo = -1;
    tileBatchOpen = false;
    tileBatchFbo = -1;
    closeOverlay();
    Thread owner = old != null ? old.owner : presenter == null ? null : presenter.ownerThread();
    if (!WorldSafetyPolicy.mayDestroy(owner)) {
      if (old != null || tiles != null)
        MenuBridge.log("World target cleanup abandoned off render thread");
      return;
    }
    if (tiles != null)
      try {
        tiles.close();
      } catch (Throwable e) {
        MenuBridge.log("World tile renderer cleanup (abandoned): " + e);
      }
    if (old != null && presenter != null)
      try {
        presenter.releaseWorldUi();
      } catch (Throwable e) {
        MenuBridge.log("World UI target cleanup (abandoned): " + e);
      }
    if (old != null)
      try {
        old.close();
      } catch (Throwable e) {
        MenuBridge.log("World target cleanup (abandoned): " + e);
      }
  }

  private static void abandonTarget(String reason) {
    boolean had = target != null || tileRenderer != null;
    tileRenderer = null;
    target = null;
    targetCurrent = false;
    nativeBridge = false;
    nativeBridgeDepth = 0;
    nativeFbo = -1;
    tileBatchOpen = false;
    tileBatchFbo = -1;
    closeOverlay();
    if (had) MenuBridge.log("World target resources abandoned without destruction: " + reason);
  }

  private static void destroySurface() {
    closeTarget();
    VulkanPresenter device = presenter;
    WindowsSurface surface = window;
    presenter = null;
    window = null;
    if ((device != null && !device.ownsCurrentThread())
        || (device == null && surface != null && !surface.ownsCurrentThread())) {
      MenuBridge.log("World present cleanup abandoned off render thread");
      return;
    }
    try {
      if (device != null) device.close();
    } catch (Throwable e) {
      MenuBridge.log("World present cleanup (abandoned): " + e);
    }
    try {
      if (surface != null) surface.close();
    } catch (Throwable e) {
      MenuBridge.log("World present window cleanup (abandoned): " + e);
    }
  }

  private static void abandonSurface(String reason) {
    abandonTarget(reason);
    presenter = null;
    window = null;
    if (pendingMenuSurface != null)
      try {
        pendingMenuSurface.forceHide();
      } catch (Throwable ignored) {
      }
    pendingMenuDevice = null;
    pendingMenuSurface = null;
    fence = 0;
    pbo = 0;
    pboBytes = 0;
    host = null;
    captureOwner = null;
    MenuBridge.log("World present resources abandoned without destruction: " + reason);
  }

  private static void releaseCapture() {
    Thread owner = captureOwner;
    captureOwner = null;
    if (!WorldSafetyPolicy.mayDestroy(owner)) {
      fence = 0;
      pbo = 0;
      pboBytes = 0;
      host = null;
      MenuBridge.log("World capture cleanup abandoned off render thread");
      return;
    }
    if (fence != 0) {
      try {
        glDeleteSync(fence);
      } catch (Throwable ignored) {
      }
      fence = 0;
    }
    if (pbo != 0) {
      try {
        glDeleteBuffers(pbo);
      } catch (Throwable ignored) {
      }
      pbo = 0;
      pboBytes = 0;
    }
    if (host != null) {
      MemoryUtil.memFree(host);
      host = null;
    }
  }
}
