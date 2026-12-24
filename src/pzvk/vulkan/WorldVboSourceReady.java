// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import zombie.core.textures.TextureID;

/**
 * Complete only an exact already requested cold packed VBO source. A bounded wait addresses its
 * existing source fence; the retained destination is never materialized here. Unknown, revised and
 * timed-out imports keep native fallback.
 */
final class WorldVboSourceReady {
  static final long WAIT_BUDGET_NANOS = 2_000_000L;
  static long attempts, completed, timeouts, rejected, waitCalls, requestedNanos;

  record Candidate(
      int glId,
      int width,
      int height,
      int stampId,
      int stampWidth,
      int stampHeight,
      long revision,
      long stampRevision,
      long offset,
      long bytes,
      long capacity,
      long fence,
      boolean base,
      boolean ownerReady,
      boolean sameOwner,
      boolean sameContext,
      boolean exactImport,
      boolean currentAsset,
      boolean currentSource,
      boolean independentTransfer,
      String path) {}

  static boolean eligible(Candidate p) {
    return p != null
        && p.glId > 0
        && p.width > 0
        && p.height > 0
        && (p.width & (p.width - 1)) == 0
        && (p.height & (p.height - 1)) == 0
        && (long) p.width * p.height <= 4194304
        && p.stampId == p.glId
        && p.stampWidth == p.width
        && p.stampHeight == p.height
        && p.revision >= 0
        && p.revision == p.stampRevision
        && p.offset >= 0
        && p.bytes == 4L * p.width * p.height
        && p.bytes <= ChunkAssets.BATCH
        && p.capacity >= p.bytes
        && p.offset <= p.capacity - p.bytes
        && p.fence != 0
        && p.base
        && p.ownerReady
        && p.sameOwner
        && p.sameContext
        && p.exactImport
        && p.currentAsset
        && p.currentSource
        && p.independentTransfer
        && p.path != null
        && p.path.startsWith("@pack@/");
  }

  /**
   * Arithmetic for measured fence-wait time and the sum of requested Vulkan timeouts. Metadata,
   * class loading and source polling are excluded.
   */
  static long remaining(long start, long now, long requested) {
    final long elapsed;
    try {
      elapsed = Math.subtractExact(now, start);
    } catch (ArithmeticException overflow) {
      return 0;
    }
    if (requested < 0
        || requested >= WAIT_BUDGET_NANOS
        || elapsed < 0
        || elapsed >= WAIT_BUDGET_NANOS) return 0;
    return Math.min(WAIT_BUDGET_NANOS - requested, WAIT_BUDGET_NANOS - elapsed);
  }

  /**
   * Saturate an overshooting driver/scheduler wait so no further wait is requested. The timeout
   * bounds requests, not the scheduler's return time.
   */
  static long afterWait(long measured, long started, long ended) {
    if (measured < 0 || measured >= WAIT_BUDGET_NANOS) return WAIT_BUDGET_NANOS;
    final long elapsed;
    try {
      elapsed = Math.subtractExact(ended, started);
    } catch (ArithmeticException overflow) {
      return WAIT_BUDGET_NANOS;
    }
    if (elapsed < 0 || elapsed >= WAIT_BUDGET_NANOS - measured) return WAIT_BUDGET_NANOS;
    return measured + elapsed;
  }

  static final class Budget {
    long measured, requested;

    long remaining() {
      return WorldVboSourceReady.remaining(0, measured, requested);
    }

    void completedWait(long started, long ended) {
      measured = afterWait(measured, started, ended);
    }
  }

  private record Probe(
      ChunkAssets bank,
      ChunkAssets.Import imp,
      ChunkTransfer transfer,
      TextureID owner,
      WorldFrameBridge bridge,
      WorldRetainedTarget.Snapshot target,
      Object capabilities,
      long context,
      long epoch,
      long captures,
      long exports,
      long applies,
      long packets,
      long privatePackets,
      Candidate proof) {}

  private WorldVboSourceReady() {}

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.awaitVboSourceImports") && WorldSourceRead.enabled();
  }

  private static boolean vboCaller() {
    return StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
        .walk(
            frames ->
                frames.anyMatch(
                    frame ->
                        frame.getDeclaringClass() == OwnedVboScene.class
                            && frame.getMethodName().equals("draw")
                            && frame
                                .getDescriptor()
                                .equals("(Lzombie/core/opengl/VBORenderer;Ljava/lang/Object;)Z")));
  }

  private static boolean independent(
      ChunkTransfer source, ChunkTransfer destination, ModelInterop host) {
    return source != null
        && destination != null
        && source != destination
        && source.context == host
        && destination.context == host
        && source.buffer != 0
        && destination.buffer != 0
        && source.buffer != destination.buffer
        && source.memory != 0
        && destination.memory != 0
        && source.memory != destination.memory
        && source.glMemory > 0
        && destination.glMemory > 0
        && source.glMemory != destination.glMemory
        && source.glBuffer > 0
        && destination.glBuffer > 0
        && source.glBuffer != destination.glBuffer;
  }

  private static Probe capture(ChunkRaster raster, TextureID owner, NativeModelTexture shape) {
    if (raster == null
        || owner == null
        || shape == null
        || shape.array()
        || shape.layers() != 1
        || shape.levels() != 1
        || !owner.isReady()
        || owner.getID() != shape.id()
        || shape.id() <= 0
        || OwnedWorldSession.busy
        || ActorBatchSession.busy
        || OwnedWorldSession.pending != null
        || ActorBatchSession.pending != null
        || WorldRetention.internal()) return null;
    ChunkAssets bank = raster.assets;
    WorldFrameBridge bridge = OwnedWorldSession.bridge;
    if (bank == null
        || bank.failed
        || bank.cpuMode
        || bank.pending == null
        || bank.pending.size() != 1
        || bank.transfer == null
        || bridge == null
        || !bridge.retained()
        || bridge.retention.failed
        || bridge.retention.externalPending
        || bridge.retention.target == null
        || bridge.transfer == null
        || LiveActorMaterials.host != bank.context
        || Thread.currentThread() != bank.context.owner
        || OwnedWorldSession.owner != null && OwnedWorldSession.owner != Thread.currentThread()
        || !independent(bank.transfer, bridge.transfer, bank.context)) return null;
    var imp = bank.pending.get(0);
    var asset = imp.asset();
    var source = imp.source();
    var target = bridge.retention.target;
    if (source == null
        || asset == null
        || asset.key != owner
        || source.texture.getTextureId() != owner
        || source.dynamic()
        || asset.mipSource != null
        || asset.r8Version != 0
        || asset.directEpoch != 0
        || asset.nativeFallbackEpoch != 0
        || asset.nativeCompatibilityPbo
        || asset.directNonpacked
        || asset.directRehydrated
        || asset.cpuFirstDeferred
        || !asset.pending
        || asset.ready
        || !asset.counted
        || bank.current.get(owner) != asset
        || asset.image == null
        || asset.image.context != bank.context
        || asset.image.image == 0
        || asset.image.view == 0
        || asset.image.levels != 1
        || bank.transfer.fence == 0
        || !bank.transfer.submitted
        || bank.transfer.orphanGl) return null;
    Object capabilities = GL.getCapabilities();
    long context = GLFW.glfwGetCurrentContext();
    if (context == 0
        || target.context() != context
        || target.capabilities() != capabilities
        || target.aliases(shape.id())
        || !target.matchesCurrent(bank.context)
        || target.device() != bank.context.device.address()
        || target.queue() != bank.context.queue.address()
        || target.family() != bank.context.family) return null;
    var stamp = asset.stamp;
    var cached =
        new ChunkAssets.Stamp(
            source.w,
            source.h,
            source.linear,
            source.repeat,
            source.revision(),
            source.texture.getID());
    var proof =
        new Candidate(
            shape.id(),
            shape.width(),
            shape.height(),
            stamp.glId(),
            stamp.w(),
            stamp.h(),
            WorldMipAtlas.revision(owner),
            stamp.revision(),
            imp.offset(),
            4L * shape.width() * shape.height(),
            bank.transfer.capacity,
            bank.transfer.fence,
            true,
            owner.isReady(),
            source.texture.getTextureId() == owner,
            target.context() == context && target.capabilities() == capabilities,
            stamp.equals(cached),
            bank.current.get(owner) == asset,
            asset.currentSource(),
            independent(bank.transfer, bridge.transfer, bank.context),
            WorldMipAtlas.path(owner));
    if (!eligible(proof)) return null;
    var retained = bridge.retention;
    return new Probe(
        bank,
        imp,
        bank.transfer,
        owner,
        bridge,
        target,
        capabilities,
        context,
        WorldRetention.epoch(),
        retained.captures,
        retained.exports,
        retained.applies,
        retained.packets,
        retained.privatePackets,
        proof);
  }

  private static boolean destinationCurrent(Probe p) {
    var bridge = OwnedWorldSession.bridge;
    var retained = bridge == null ? null : bridge.retention;
    return enabled()
        && bridge == p.bridge
        && bridge.transfer != null
        && bridge.retained()
        && retained != null
        && !retained.failed
        && !retained.externalPending
        && retained.target == p.target
        && retained.captures == p.captures
        && retained.exports == p.exports
        && retained.applies == p.applies
        && retained.packets == p.packets
        && retained.privatePackets == p.privatePackets
        && WorldRetention.epoch() == p.epoch
        && Thread.currentThread() == p.bank.context.owner
        && GLFW.glfwGetCurrentContext() == p.context
        && GL.getCapabilities() == p.capabilities
        && !OwnedWorldSession.busy
        && !ActorBatchSession.busy
        && OwnedWorldSession.pending == null
        && ActorBatchSession.pending == null
        && p.target.matchesCurrent(p.bank.context)
        && !p.target.aliases(p.proof.glId())
        && independent(p.transfer, bridge.transfer, p.bank.context);
  }

  private static boolean sourceCurrent(Probe p, boolean pending) {
    var bank = p.bank;
    var asset = p.imp.asset();
    var source = p.imp.source();
    return !bank.failed
        && !bank.cpuMode
        && bank.transfer == p.transfer
        && p.transfer.fence == p.proof.fence()
        && p.transfer.submitted
        && !p.transfer.orphanGl
        && bank.current.get(p.owner) == asset
        && asset.counted
        && asset.image != null
        && asset.image.image != 0
        && asset.image.view != 0
        && asset.currentSource()
        && p.owner.isReady()
        && p.owner.getID() == p.proof.glId()
        && source.texture.getTextureId() == p.owner
        && source.texture.getID() == p.proof.glId()
        && p.owner.getID() == asset.stamp.glId()
        && WorldMipAtlas.revision(p.owner) == p.proof.revision()
        && asset.stamp.equals(
            new ChunkAssets.Stamp(
                source.w,
                source.h,
                source.linear,
                source.repeat,
                source.revision(),
                source.texture.getID()))
        && (pending
            ? bank.pending != null
                && bank.pending.size() == 1
                && bank.pending.get(0) == p.imp
                && asset.pending
                && !asset.ready
            : bank.pending == null && !bank.queued && !asset.pending && asset.ready);
  }

  private static ActorSceneImage ready(Probe p, NativeModelTexture shape) {
    if (!sourceCurrent(p, false) || !destinationCurrent(p)) return null;
    ActorSceneImage image = WorldAtlas.readyBase(p.owner, shape);
    if (image != null && image.atlas == p.imp.asset()) {
      completed++;
      return image;
    }
    return null;
  }

  static ActorSceneImage await(ChunkRaster raster, TextureID owner, NativeModelTexture shape) {
    // No additional query, polling or wait when OFF, or for another consumer.
    if (!enabled() || !vboCaller()) return null;
    attempts++;
    Probe p;
    try {
      p = capture(raster, owner, shape);
    } catch (RuntimeException unsupported) {
      rejected++;
      return null;
    }
    if (p == null) {
      rejected++;
      return null;
    }
    var budget = new Budget();
    for (int phase = 0; phase < 2; phase++) {
      if (budget.remaining() == 0) {
        timeouts++;
        return null;
      }
      if (!sourceCurrent(p, true) || !destinationCurrent(p)) {
        rejected++;
        return null;
      }
      // Existing poll alone owns source submission and ready promotion.
      p.bank.poll();
      ActorSceneImage image = ready(p, shape);
      if (image != null) return image;
      if (!sourceCurrent(p, true) || !destinationCurrent(p)) {
        rejected++;
        return null;
      }
      long timeout = budget.remaining();
      // Reserve half for the copy if the initial external release is not complete.
      if (!p.bank.queued) timeout = Math.min(timeout, WAIT_BUDGET_NANOS / 2);
      if (timeout <= 0) {
        timeouts++;
        return null;
      }
      budget.requested += timeout;
      requestedNanos += timeout;
      waitCalls++;
      final int result;
      long started = System.nanoTime();
      try {
        result = vkWaitForFences(p.bank.context.device, p.transfer.fence, true, timeout);
      } finally {
        budget.completedWait(started, System.nanoTime());
      }
      if (result == VK_TIMEOUT) {
        timeouts++;
        return null;
      }
      if (result != VK_SUCCESS) {
        p.bank.failed = true;
        VulkanPresenter.check(result, "VBO source fence completion");
      }
      p.bank.poll();
      image = ready(p, shape);
      if (image != null) return image;
      if (!sourceCurrent(p, true) || !destinationCurrent(p)) {
        rejected++;
        return null;
      }
    }
    timeouts++;
    return null;
  }

  static String stats() {
    return "vboSourceWaitAttempts="
        + attempts
        + " vboSourceWaitCompleted="
        + completed
        + " vboSourceWaitTimeouts="
        + timeouts
        + " vboSourceWaitRejected="
        + rejected
        + " vboSourceFenceWaitCalls="
        + waitCalls
        + " vboSourceRequestedWaitNanos="
        + requestedNanos;
  }
}
