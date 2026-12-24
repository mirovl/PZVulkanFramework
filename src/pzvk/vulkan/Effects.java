// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;
import org.lwjgl.system.MemoryStack;
import zombie.core.SpriteRenderer;
import zombie.core.textures.TextureDraw;

/** Queues exactly after world composition; Lua never executes on the render thread. */
public final class Effects {
  public static final EffectRegistry REGISTRY = new EffectRegistry();
  public static final ResourceRegistry RESOURCES = new ResourceRegistry();
  private static EffectGpu gpu;
  private static volatile String status = "waiting for an enabled effect", failure = "";
  private static final long start = System.nanoTime();
  private static long draws;

  public static String status() {
    return status;
  }

  public static boolean historyReady() {
    return gpu != null && gpu.historyReady();
  }

  public static void enqueue() {
    if (MenuBridge.ownsRenderer() && !REGISTRY.snapshot().isEmpty())
      SpriteRenderer.instance.drawGeneric(new Draw());
  }

  public static void poll() {
    if (gpu != null && REGISTRY.snapshot().isEmpty()) {
      gpu.close();
      gpu = null;
      status = "effects disabled; GPU resources released";
    }
  }

  public static final class Draw extends TextureDraw.GenericDrawer {
    public void render() {
      var passes = REGISTRY.snapshot();
      if (passes.isEmpty() || !MenuBridge.ownsRenderer()) return;
      if (!WorldPresenter.sharedInteropSubmissionsAllowed()) {
        status = "Effects paused for shared-device preflight";
        return;
      }
      if (!failure.isEmpty()) {
        status = failure;
        return;
      }
      try (MemoryStack s = MemoryStack.stackPush()) {
        if (!ModelInterop.supported()) {
          status = "Effects need Windows GPU sharing; current platform keeps native output";
          return;
        }
        var viewport = s.mallocInt(4);
        GL11.glGetIntegerv(GL11.GL_VIEWPORT, viewport);
        int w = viewport.get(2), h = viewport.get(3);
        if (w < 1 || h < 1 || w > 4096 || h > 4096 || (long) w * h > 4096L * 2160) {
          status = "Effects skipped: viewport exceeds 4096 x 2160 pixel budget";
          return;
        }
        if (gpu == null) gpu = new EffectGpu(RESOURCES);
        if (gpu.draw(
            passes,
            GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING),
            viewport.get(0),
            viewport.get(1),
            viewport.get(2),
            viewport.get(3),
            (System.nanoTime() - start) / 1e9f,
            REGISTRY)) {
          draws++;
          WorldEffects.direct("lua-effects-vulkan-adapter");
          status = "Vulkan effects: " + passes.size() + " passes / " + draws + " frames";
          if (draws == 1 || draws % 1800 == 0)
            MenuBridge.log(status + " " + passes.stream().map(EffectRegistry.Pass::key).toList());
        }
      } catch (Throwable e) {
        failure = "Effects disabled: " + e;
        status = failure;
        MenuBridge.log(failure);
        e.printStackTrace();
        if (gpu != null) {
          gpu.close();
          gpu = null;
        }
      }
    }

    public void postRender() {}
  }

  public static void close() {
    if (gpu != null) {
      gpu.close();
      gpu = null;
    }
    REGISTRY.close();
    RESOURCES.reset();
  }

  private Effects() {}
}
