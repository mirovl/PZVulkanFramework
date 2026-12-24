// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.fullframealpha;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.FullFrameMode;
import pzvk.vulkan.MixedChunkCapture;
import zombie.core.skinnedmodel.model.ModelInstanceRenderData;
import zombie.core.skinnedmodel.model.ModelSlotRenderData;
import zombie.core.skinnedmodel.shader.Shader;
import zombie.core.sprite.SpriteRenderState;

/**
 * Opt-in frame ownership and diagnostics. The default renderer is untouched while the alpha mode is
 * not selected or the world is not ready.
 */
public final class PatchFullFrameAlpha {
  private PatchFullFrameAlpha() {}

  /**
   * Preview/loading draws and the mixed chunk observation use the stock GL draw. They do not pass
   * through the legacy Vulkan-to-GL model bridge.
   */
  @Patch(className = "pzvk.vulkan.DirectModels", methodName = "draw", strictMatch = true)
  public static final class LegacyPreviewGuard {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.Argument(0) zombie.core.skinnedmodel.model.VertexBufferObject model,
        @Patch.Argument(1) Shader shader,
        @Patch.Local("nativePreview") boolean nativePreview) {
      nativePreview =
          MixedChunkCapture.active() || FullFrameMode.requested() && !FullFrameMode.enabled();
      return nativePreview;
    }

    @Patch.OnExit
    public static void exit(
        @Patch.Local("nativePreview") boolean nativePreview,
        @Patch.Return(readOnly = false) boolean handled) {
      if (nativePreview) handled = false;
    }
  }

  @Patch(className = "pzvk.vulkan.WorldPresenter", methodName = "present", strictMatch = true)
  public static final class Present {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.Local("fullFrameActive") boolean active,
        @Patch.Local("fullFramePresented") boolean presented) {
      active = FullFrameMode.ownsPresentation();
      if (!active) return false;
      presented = FullFrameMode.present();
      return true;
    }

    @Patch.OnExit
    public static void exit(
        @Patch.Local("fullFrameActive") boolean active,
        @Patch.Local("fullFramePresented") boolean presented,
        @Patch.Return(readOnly = false) boolean result) {
      if (active) result = presented;
    }
  }

  @Patch(className = "zombie.core.Core", methodName = "StartFrameUI", strictMatch = true)
  public static final class UiBegin {
    @Patch.OnEnter
    public static void enter() {
      FullFrameMode.beginUi();
    }
  }

  @Patch(className = "pzvk.vulkan.WorldUi", methodName = "draw", strictMatch = true)
  public static final class Hud {
    @Patch.OnEnter(skipOn = true)
    public static boolean enter(
        @Patch.Argument(0) SpriteRenderState state,
        @Patch.Local("fullFrameHudHandled") boolean handled) {
      if (!FullFrameMode.ownsPresentation()) return false;
      handled = FullFrameMode.captureHud(state) && FullFrameMode.replacesNativeHud();
      // A false return from the patched WorldUi leaves the stock HUD batch to SpriteRenderer.
      return true;
    }

    @Patch.OnExit
    public static void exit(
        @Patch.Local("fullFrameHudHandled") boolean handled,
        @Patch.Return(readOnly = false) boolean result) {
      if (handled) result = true;
    }
  }

  @Patch(className = "pzvk.vulkan.WorldPresenter", methodName = "afterSwap", strictMatch = true)
  public static final class FrameEnd {
    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit() {
      FullFrameMode.afterFrame();
    }
  }

  @Patch(
      className = "pzvk.vulkan.WorldPresenter",
      methodName = "destroySurface",
      strictMatch = true)
  public static final class SurfaceClose {
    @Patch.OnEnter
    public static void enter() {
      FullFrameMode.close();
    }
  }

  @Patch(className = "pzvk.vulkan.Stage3Runtime", methodName = "close", strictMatch = true)
  public static final class Close {
    @Patch.OnEnter
    public static void enter() {
      FullFrameMode.close();
    }
  }

  @Patch(className = "pzvk.vulkan.OwnedSpriteScene", methodName = "reject", strictMatch = true)
  public static final class SpriteRejected {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) String reason) {
      if (FullFrameMode.enabled()) FullFrameMode.noteMissing("sprite: " + reason);
    }
  }

  @Patch(className = "pzvk.vulkan.OwnedVboScene", methodName = "reject", strictMatch = true)
  public static final class VboRejected {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) String reason) {
      if (FullFrameMode.enabled()) FullFrameMode.noteMissing("VBO: " + reason);
    }
  }

  @Patch(className = "pzvk.vulkan.WorldSpecialSprites", methodName = "rejected", strictMatch = true)
  public static final class SpecialSpriteRejected {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) String shader, @Patch.Argument(2) String reason) {
      if (FullFrameMode.enabled())
        FullFrameMode.noteMissing("special sprite " + shader + ": " + reason);
    }
  }

  @Patch(className = "pzvk.vulkan.OwnedActorScene", methodName = "draw", strictMatch = true)
  public static final class ActorRejected {
    @Patch.OnExit
    public static void exit(
        @Patch.Argument(0) ModelSlotRenderData slot,
        @Patch.Argument(1) ModelInstanceRenderData data,
        @Patch.Return boolean handled) {
      if (!handled && FullFrameMode.enabled())
        FullFrameMode.noteMissing("actor: native draw not captured");
    }
  }
}
