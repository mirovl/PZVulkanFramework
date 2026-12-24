// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import org.lwjgl.system.Platform;

/** Pure policy used by the world presenter and its no-GPU regression. */
final class WorldSafetyPolicy {
  enum Fallback {
    PHASE_3,
    PHASE_1,
    WORLD_GL
  }

  /** In-game WORLD_GL frames before creating a world Vulkan presenter/child. */
  static final int WARMUP_FRAMES =
      Math.max(0, Integer.getInteger("pz.vulkan.worldWarmupFrames", 90));

  /** Consecutive RenderThread observations required before touching the Win32/Vulkan surface. */
  static final int PREFLIGHT_STABLE_FRAMES =
      Math.max(2, Integer.getInteger("pz.vulkan.worldPreflightStableFrames", 3));

  /** Successful Phase 1 presents required before the first WorldTarget create. */
  static final int PHASE1_STABLE_FRAMES =
      Math.max(0, Integer.getInteger("pz.vulkan.worldPhase1StableFrames", 45));

  /** Consecutive idle interop observations required after Phase 1 before WorldTarget can arm. */
  static final int TARGET_PREFLIGHT_STABLE_FRAMES =
      Math.max(2, Integer.getInteger("pz.vulkan.worldTargetPreflightStableFrames", 3));

  private WorldSafetyPolicy() {}

  /**
   * Boolean system property with an explicit default. Unlike {@link Boolean#getBoolean}, an unset
   * property returns {@code defaultValue}; explicit values follow {@link Boolean#parseBoolean}.
   */
  static boolean property(String name, boolean defaultValue) {
    String value = System.getProperty(name);
    return value == null ? defaultValue : Boolean.parseBoolean(value);
  }

  /**
   * Windows ships the Win32 external-memory/semaphore present path used by ModelInterop and
   * WorldTarget. GL capability confirmation happens at device create; non-Windows stays off. Opt
   * out with {@code -Dpz.vulkan.worldPresent=false}.
   */
  static boolean worldPresent() {
    return property("pz.vulkan.worldPresent", windowsWorldDefault());
  }

  /**
   * Full-frame external-memory ownership is still experimental on AMD. It is never inferred from
   * the platform: the user must explicitly opt in with {@code -Dpz.vulkan.worldTarget=true}.
   */
  static boolean worldTarget() {
    return property("pz.vulkan.worldTarget", false);
  }

  static boolean windowsWorldDefault() {
    return Platform.get() == Platform.WINDOWS;
  }

  /**
   * Partial SharedModelTarget draws (e.g. 1024x1024 characters) are normal DirectModels work. They
   * must not latch the whole frame to WORLD_GL / skip Phase 1 / block WorldTarget.
   */
  static boolean modelDrawIsFullFrame(int w, int h, int framebufferW, int framebufferH) {
    return w == framebufferW && h == framebufferH;
  }

  /**
   * Mid-session F10/F11/HUD clicks that force native OpenGL tiles/models crash the
   * worldPresent+worldTarget path. Lock those toggles whenever either flag is set; emergency native
   * remains startup-only via {@code pz.vulkan.modelsOff} / {@code pz.vulkan.tilesNative}.
   */
  static boolean lockRuntimeNativeSwitch() {
    return worldPresent() || worldTarget();
  }

  /** Never create the world Vulkan child while Project Zomboid is still loading. */
  static boolean startupAllowed(boolean ingame, boolean worldReady, boolean playerReady) {
    return ingame && worldReady && playerReady;
  }

  /**
   * A timer is only a settling prerequisite. Presenter activation also needs a stable render owner,
   * completed menu teardown, the single shared interop device, and a stable native window.
   */
  static boolean presenterActivationAllowed(
      int readyFrames,
      boolean renderOwner,
      boolean menuReleased,
      boolean sharedDeviceReady,
      int stableWindowFrames) {
    return readyFrames >= WARMUP_FRAMES
        && renderOwner
        && menuReleased
        && sharedDeviceReady
        && stableWindowFrames >= PREFLIGHT_STABLE_FRAMES;
  }

  /**
   * Delay WorldTarget until Phase 1 has proven the present device/swapchain path. Avoids the AMD
   * path where full-frame external images are created on the same early frames as SharedModelTarget
   * / ModelInterop semaphore traffic.
   */
  static boolean targetActivationAllowed(
      boolean presenterReady,
      int phase1OkFrames,
      boolean phase1EverOk,
      boolean targetPreflightProven,
      int stableInteropFrames) {
    return presenterReady
        && phase1EverOk
        && phase1OkFrames >= PHASE1_STABLE_FRAMES
        && targetPreflightProven
        && stableInteropFrames >= TARGET_PREFLIGHT_STABLE_FRAMES;
  }

  static Fallback phase4Failure(boolean targetUsable, boolean presenterUsable) {
    return targetUsable ? Fallback.PHASE_3 : presenterUsable ? Fallback.PHASE_1 : Fallback.WORLD_GL;
  }

  static boolean mayDestroy(Thread owner) {
    return owner == null || owner == Thread.currentThread();
  }

  /**
   * Menu→load handoff must never destroy the present device off the owner/render thread. Off-thread
   * handoff may only force-hide the child and queue/abandon refs.
   */
  static boolean handoffMayDestroy(boolean ownsRenderThread) {
    return ownsRenderThread;
  }
}
