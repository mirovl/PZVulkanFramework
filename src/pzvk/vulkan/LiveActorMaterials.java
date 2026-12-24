// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureCombinerCommand;

/**
 * Guarded migration adapter: CPU commands -> owned Vulkan image -> explicit legacy consumer export.
 * The Vulkan owner itself never reads GL; the export is temporary until the world consumer
 * migrates.
 */
public final class LiveActorMaterials {
  static ModelInterop host;
  static FoundationQueue queue;
  static FoundationDevice gpu;
  static ActorAppearanceOwner owner;
  static ItemAtlasExport export;
  static ActorMaterialSources sources;
  static int nesting;
  static boolean failed;
  static long accepted, fallbacks, nativeInScope;
  static final Map<Texture, Ref> outputs = Collections.synchronizedMap(new IdentityHashMap<>());
  static final ConcurrentLinkedQueue<Ref> pendingRelease = new ConcurrentLinkedQueue<>();
  static ActorMaterialSources.Node prepared;
  static Ref preparedRef;
  static final Map<String, Long> fallbackReasons = new LinkedHashMap<>();

  static void noteFallback(Throwable e) {
    fallbacks++;
    reason = e.toString();
    String key = e.getMessage();
    if (key == null) key = e.getClass().getSimpleName();
    if (fallbackReasons.size() >= 16 && !fallbackReasons.containsKey(key)) key = "other";
    fallbackReasons.merge(key, 1L, Long::sum);
  }

  static String reason = "not started";
  public static volatile String diagnostics = "not started";
  static long startupDeferrals;

  public static boolean enabled() {
    return Stage3Runtime.appearanceAllowed() || Boolean.getBoolean("pz.vulkan.liveActorMaterials");
  }

  public static String stats() {
    return "accepted="
        + accepted
        + " fallbacks="
        + fallbacks
        + " nativeInScope="
        + nativeInScope
        + " exports="
        + accepted
        + " "
        + (owner == null ? "" : owner.stats())
        + " "
        + AppearancePngCache.stats()
        + " failed="
        + failed
        + " fallbackReasons="
        + fallbackReasons
        + " startupDeferrals="
        + startupDeferrals
        + " reason="
        + reason;
  }

  static void start() {
    if (owner != null) return;
    ItemMigrationSafety.requireGpuAllowed();
    host = ModelInterop.acquireShared();
    if (host == null) throw new IllegalStateException("Shared Vulkan device unavailable");
    queue = new FoundationQueue();
    gpu =
        new FoundationDevice(
            queue,
            host.physical,
            host.device,
            host.queue,
            host.family,
            OwnedActorScene.enabled()
                ? org.lwjgl.vulkan.VK10.VK_FORMAT_D32_SFLOAT
                : org.lwjgl.vulkan.VK10.VK_FORMAT_D16_UNORM);
    owner = new ActorAppearanceOwner(queue, gpu, true, 32L * 1024 * 1024);
    export = new ItemAtlasExport(host, 16L * 1024 * 1024);
    export.initializeCycle();
  }

  public static void begin() {
    ActorBatchSession.boundary("appearance begin");
    if (!enabled() || failed) return;
    if (nesting++ != 0) return;
    try {
      start();
      drain();
      sources = new ActorMaterialSources();
      owner.begin();
    } catch (Throwable e) {
      reason = e.toString();
      if (host == null && e instanceof UnsupportedOperationException) {
        startupDeferrals++;
        sources = null;
        diagnostics = stats();
        return;
      }
      failed = true;
      throw e;
    }
  }

  public static void end() {
    if (!enabled() || nesting == 0) return;
    if (--nesting != 0) return;
    try {
      if (owner != null) {
        export.await();
        owner.end();
        drain();
      }
    } finally {
      diagnostics = stats();
      sources = null;
    }
  }

  public static Texture replace(ArrayList<TextureCombinerCommand> commands) {
    if (sources == null || failed) return null;
    ActorMaterialSources.Node node;
    try {
      node = sources.snapshot(commands);
    } catch (Exception e) {
      noteFallback(e);
      return null;
    }
    try {
      Ref r = owner.build(node.plan());
      if (Boolean.getBoolean("pz.vulkan.liveActorMaterialsVerify")) {
        prepared = node;
        preparedRef = r;
        reason = "owned Vulkan appearance; native comparison";
        return null;
      }
      int w = node.recipe().width(), h = node.recipe().height();
      // Only the still-native consumers receive a GPU-only copy. Source images never come from GL.
      // Stock TextureCombiner clamps both axes; allocation flag16 alone repeats at UV seams.
      Texture result = new Texture(w, h, 16 | 32);
      export.exportColor((FoundationResources.Target) gpu.resources.get(r.key()), result.getID());
      owner.retain(r);
      outputs.put(result, r);
      sources.bind(result, node);
      accepted++;
      reason = "owned Vulkan appearance; legacy color export";
      Texture.lastTextureID = -1;
      zombie.core.SpriteRenderer.ringBuffer.restoreBoundTextures = true;
      return result;
    } catch (ActorAppearanceOwner.CapacityUnavailable e) {
      noteFallback(e);
      return null;
    } catch (Throwable e) {
      failed = true;
      reason = e.toString();
      throw e;
    }
  }

  public static void nativeResult(ArrayList<TextureCombinerCommand> commands, Texture result) {
    if (sources == null || outputs.containsKey(result)) return;
    nativeInScope++;
    if (prepared != null) {
      owner.retain(preparedRef);
      outputs.put(result, preparedRef);
      sources.bind(result, prepared);
      prepared = null;
      preparedRef = null;
    } else sources.bind(result, null);
  }

  public static Ref owned(Texture texture) {
    if (texture instanceof zombie.core.textures.SmartTexture s) texture = s.result;
    return outputs.get(texture);
  }

  public static void release(Texture texture) {
    Ref r = outputs.remove(texture);
    if (r != null) pendingRelease.add(r);
  }

  static void drain() {
    if (!pendingRelease.isEmpty()) ActorBatchSession.boundary("appearance retire");
    Ref r;
    while ((r = pendingRelease.poll()) != null) owner.release(r);
  }

  public static void close() {
    OwnedActorScene.close();
    prepared = null;
    preparedRef = null;
    sources = null;
    nesting = 0;
    if (export != null) {
      export.await();
      export.close();
      export = null;
    }
    if (owner != null) {
      owner.close();
      owner = null;
    }
    if (gpu != null) {
      gpu.close();
      gpu = null;
    }
    if (host != null) {
      host.close();
      host = null;
    }
    outputs.clear();
    pendingRelease.clear();
    queue = null;
    AppearancePngCache.clear();
  }
}
