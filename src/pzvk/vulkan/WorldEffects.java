// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.*;
import zombie.core.SpriteRenderer;
import zombie.core.textures.TextureDraw;

/** Phase 4 effect-family routing and direct-vs-ordered-overlay diagnostics. */
public final class WorldEffects {
  private static final Map<String, Long> nativeReasons = new TreeMap<>();
  private static final Map<String, Long> direct = new TreeMap<>(),
      nativePasses = new TreeMap<>(),
      overlayImports = new TreeMap<>(),
      overlayExports = new TreeMap<>();
  private static volatile long nativePassCount;
  private static long fogVk, fogNative, waterNative, fireNative, particlesNative;

  private WorldEffects() {}

  public static String status() {
    return "effects direct="
        + direct
        + " nativePass="
        + nativePassCount
        + " overlayImport="
        + overlayImports
        + " overlayExport="
        + overlayExports
        + " native="
        + nativePasses
        + " fogVk="
        + fogVk
        + " fogNative="
        + fogNative
        + " leave="
        + nativeReasons;
  }

  public static long nativePassCount() {
    return nativePassCount;
  }

  static void fogSuccess() {
    fogVk++;
    direct.merge("fog-vulkan-adapter", 1L, Long::sum);
  }

  static void fogNative(String reason) {
    fogNative++;
    nativeReasons.merge("fog:" + reason, 1L, Long::sum);
  }

  /**
   * Water: procedural HQ GLSL, multi-texture reflection, shore geometry and per-chunk render data —
   * leave-native until a dedicated adapter exists.
   */
  public static boolean water() {
    if (!WorldPresenter.targetEffectsRequested() || Boolean.getBoolean("pz.vulkan.effectsOff"))
      return false;
    waterNative++;
    nativePass("water", "procedural multi-texture shore");
    return false;
  }

  /** Puddles use the same native geometry/material family as water. */
  public static void puddles() {
    if (WorldPresenter.targetEffectsRequested() && !Boolean.getBoolean("pz.vulkan.effectsOff"))
      nativePass("puddles", "procedural terrain geometry");
  }

  /**
   * Fire/smoke/vape: instanced particle buffers + procedural fire.vert animation — leave-native
   * until instanced particle transport exists.
   */
  public static boolean particles() {
    if (!WorldPresenter.targetEffectsRequested() || Boolean.getBoolean("pz.vulkan.effectsOff"))
      return false;
    particlesNative++;
    fireNative++;
    nativePass("fire-smoke-vape", "instanced procedural buffers");
    return false;
  }

  /**
   * WeatherShader screen pass is already handled by WorldComposition (0.9); this records the family
   * as covered.
   */
  public static String weatherShaderNote() {
    return "WeatherShader/screen covered by WorldComposition; not re-drawn here";
  }

  public static void queueBegin(String family) {
    if (!WorldPresenter.targetEffectsRequested() || MenuBridge.isMainMenu()) return;
    SpriteRenderer.instance.drawGeneric(new Boundary(family, true));
  }

  public static void queueEnd(String family) {
    if (!WorldPresenter.targetEffectsRequested() || MenuBridge.isMainMenu()) return;
    SpriteRenderer.instance.drawGeneric(new Boundary(family, false));
  }

  public static void nativePass(String family, String reason) {
    nativePassCount++;
    nativePasses.merge(family, 1L, Long::sum);
    nativeReasons.merge(family + ":" + reason, 1L, Long::sum);
    report();
  }

  static void overlayImported(String family) {
    overlayImports.merge(family, 1L, Long::sum);
  }

  static void overlayExported(String family) {
    overlayExports.merge(family, 1L, Long::sum);
  }

  static void direct(String family) {
    direct.merge(family, 1L, Long::sum);
  }

  private static final class Boundary extends TextureDraw.GenericDrawer {
    final String family;
    final boolean begin;

    Boundary(String family, boolean begin) {
      this.family = family;
      this.begin = begin;
    }

    public void render() {
      if (begin) {
        nativePass(family, "ordered GPU overlay");
        WorldPresenter.beginNativeBridge(family);
      } else WorldPresenter.endNativeBridge(family);
    }
  }

  private static long nextReport;

  private static void report() {
    if (System.nanoTime() > nextReport) {
      nextReport = System.nanoTime() + 10_000_000_000L;
      MenuBridge.log(status());
    }
  }

  public static void close() {
    try {
      FogEffects.close();
    } catch (Throwable e) {
      MenuBridge.log("Fog cleanup abandoned: " + e);
    }
    MenuBridge.log(status());
  }
}
