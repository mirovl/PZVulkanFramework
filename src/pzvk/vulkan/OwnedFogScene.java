// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.nio.ByteBuffer;
import java.util.*;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;
import zombie.iso.weather.fog.ImprovedFog;
import zombie.iso.weather.fog.ImprovedFogDrawer;

/**
 * CPU identity/admission scope for the stock fog drawer's ordinary VBO runs. The drawer still
 * prepares every real shader uniform and native poststate. OwnedVboScene alone suppresses a draw,
 * after its complete source/state preflight. No legacy fog target, GL source pixels, copied texture
 * or GPU allocation here.
 */
public final class OwnedFogScene {
  static final int RECORD_BYTES = 60, MAX_RECTANGLES = 256, MAX_DEPTH = 4;

  private static final class Scope {
    final Object drawer;
    final TextureID noise;
    final int rectangles;
    final String rejection;
    int formatTexture, sourceFormat;

    Scope(Object drawer, TextureID noise, int rectangles, String rejection) {
      this.drawer = drawer;
      this.noise = noise;
      this.rectangles = rectangles;
      this.rejection = rejection;
    }
  }

  private static final ThreadLocal<ArrayDeque<Scope>> scopes =
      ThreadLocal.withInitial(ArrayDeque::new);
  private static final Map<String, Long> reasons = new LinkedHashMap<>();
  private static long drawers,
      eligibleDrawers,
      nativeDrawers,
      legacyBypasses,
      bridgeBegins,
      bridgeEnds,
      textureChecks;

  private OwnedFogScene() {}

  /** Independent guarded mode; uses the already qualified common world consumer. */
  public static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.worldFog")
        && OwnedVboScene.enabled()
        && !Boolean.getBoolean("pz.vulkan.effectsOff")
        && !Boolean.getBoolean("pz.vulkan.fogOff");
  }

  private static boolean routeNativeShell() {
    return enabled();
  }

  /**
   * Legacy bootstrap.PatchFog enters its bridge before calling FogEffects.draw. Advice ordering
   * against our drawer scope is unspecified, so these routing decisions depend on the guarded mode
   * rather than a scope already existing. Skipping boolean FogEffects.draw returns false to legacy
   * PatchFog.enter; the original ImprovedFogDrawer.render body consequently executes exactly once.
   */
  public static boolean bypassLegacy(Object drawer) {
    if (!routeNativeShell()) return false;
    legacyBypasses++;
    return true;
  }

  public static boolean bypassBridge(String family, boolean begin) {
    if (!"fog".equals(family) || !routeNativeShell()) return false;
    if (begin) bridgeBegins++;
    else bridgeEnds++;
    return true;
  }

  /** Called at the original drawer boundary; never consumes its mutable buffer. */
  public static void begin(Object drawer) {
    if (!routeNativeShell()) return;
    var stack = scopes.get();
    TextureID noise = null;
    int count = 0;
    String rejection = null;
    {
      drawers++;
      try {
        if (stack.size() >= MAX_DEPTH)
          throw new IllegalArgumentException("Fog scope nesting budget");
        if (!(drawer instanceof ImprovedFogDrawer))
          throw new IllegalArgumentException("Fog drawer identity");
        var rectangles = (ByteBuffer) ItemCpuAssets.field(drawer, "rectangleBuffer");
        if (rectangles == null
            || rectangles.position() != 0
            || rectangles.limit() < RECORD_BYTES
            || rectangles.limit() % RECORD_BYTES != 0)
          throw new IllegalArgumentException("Fog rectangle buffer not prepared");
        count = rectangles.limit() / RECORD_BYTES;
        if (count > MAX_RECTANGLES)
          throw new IllegalArgumentException("Fog rectangle count budget");
        // Stock addRectangle uses this buffer's own byte order (normally BIG_ENDIAN).
        // A duplicate with nativeOrder would misread valid CPU drawer parameters.
        var input = rectangles.duplicate().order(rectangles.order());
        for (int record = 0; record < count; record++) {
          for (int value = 0; value < 14; value++)
            if (!Float.isFinite(input.getFloat()))
              throw new IllegalArgumentException("Fog rectangle nonfinite value");
          input.getInt(); // z layer is an integer, not a fifteenth float.
        }
        Texture texture = ImprovedFog.getNoiseTexture();
        noise = texture == null ? null : texture.getTextureId();
        if (noise == null) throw new IllegalArgumentException("Fog CPU noise identity unavailable");
        eligibleDrawers++;
      } catch (IllegalArgumentException | UnsupportedOperationException e) {
        rejection = e.getMessage();
        nativeDrawers++;
        reason(rejection);
      }
    }
    // Even rejected scopes retain an identity marker so nested end calls stay balanced.
    stack.push(new Scope(drawer, noise, count, rejection));
  }

  public static void end(Object drawer) {
    var stack = scopes.get();
    if (stack.isEmpty()) {
      scopes.remove();
      return;
    }
    Scope scope = stack.peek();
    if (scope.drawer != drawer) throw new IllegalStateException("Fog drawer scope order changed");
    stack.pop();
    if (stack.isEmpty()) scopes.remove();
  }

  public static boolean active() {
    if (!enabled()) return false;
    Scope scope = scopes.get().peek();
    return scope != null && scope.rejection == null && scope.noise != null;
  }

  /**
   * Expected CPU owner, never a GL-id search or substitute for the bound sampler. The caller MUST
   * compare this id to NativeModelTexture.capture(NoiseTexture), then resolve WorldSources.image
   * before returning true from draw admission.
   */
  public static TextureID texture() {
    if (!active()) throw new IllegalArgumentException("Fog drawer scope unavailable");
    Scope scope = scopes.get().peek();
    Texture current = ImprovedFog.getNoiseTexture();
    if (current == null || current.getTextureId() != scope.noise) {
      reason("Fog noise identity changed");
      throw new IllegalArgumentException("Fog noise identity changed");
    }
    if (scope.noise.getID() <= 0) throw new IllegalArgumentException("Fog noise texture not ready");
    textureChecks++;
    return scope.noise;
  }

  /**
   * Metadata-only guard for the exact native NoiseTexture binding. A CPU PNG cannot reproduce
   * driver-compressed source texels. Cache only within this drawer/id lifetime; identity/readiness
   * and binding are checked on every call. No source pixels are read, and the caller's active unit
   * is restored.
   */
  public static int sourceFormat(int program) {
    TextureID expected = texture();
    int expectedId = expected.getID();
    Scope scope = scopes.get().peek();
    if (program <= 0) throw new IllegalArgumentException("Fog source program unavailable");
    int location = glGetUniformLocation(program, "NoiseTexture");
    if (location < 0) throw new IllegalArgumentException("Fog NoiseTexture uniform unavailable");
    int unit = glGetUniformi(program, location);
    if (unit < 0 || unit >= glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS))
      throw new IllegalArgumentException("Fog NoiseTexture sampler unit");
    int active = glGetInteger(GL_ACTIVE_TEXTURE);
    try {
      glActiveTexture(GL_TEXTURE0 + unit);
      if (glGetInteger(GL_TEXTURE_BINDING_2D) != expectedId)
        throw new IllegalArgumentException("Fog NoiseTexture sampler source identity");
      if (scope.formatTexture == expectedId && scope.sourceFormat != 0) return scope.sourceFormat;
      if (glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_COMPRESSED) != GL_FALSE)
        throw new IllegalArgumentException("Fog compressed noise requires an exact CPU source");
      int format = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT);
      if (format != GL_RGBA8 && format != GL_RGBA)
        throw new IllegalArgumentException("Fog noise internal format " + format);
      scope.formatTexture = expectedId;
      scope.sourceFormat = format;
      return format;
    } finally {
      glActiveTexture(active);
    }
  }

  private static void reason(String reason) {
    if (reason == null) reason = "Fog scope rejected";
    if (reasons.size() < 16 || reasons.containsKey(reason)) reasons.merge(reason, 1L, Long::sum);
  }

  public static String stats() {
    return "fogDrawers="
        + drawers
        + " fogEligibleDrawers="
        + eligibleDrawers
        + " fogNativeDrawers="
        + nativeDrawers
        + " fogLegacyBypasses="
        + legacyBypasses
        + " fogBridgeBeginsBypassed="
        + bridgeBegins
        + " fogBridgeEndsBypassed="
        + bridgeEnds
        + " fogTextureChecks="
        + textureChecks
        + " fogScopeReasons="
        + reasons;
  }

  public static void close() {
    scopes.remove();
  }
}
