// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL45.*;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;

/** One proven, unrelated base-source read. No draw or mutation is internal work. */
final class WorldSourceRead {
  private WorldSourceRead() {}

  static long attempts, admitted, completed, rejected, revoked;
  // The single OwnedWorldSession bridge and its exact host.owner admit one
  // render thread. A null volatile avoids ThreadLocal work on every old guard.
  private static volatile Scope active;

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.retainIndependentSourceReads") && WorldRetention.enabled();
  }

  /** Pure facts captured for the actual pending import, never the earlier caller. */
  record Candidate(
      int glId,
      int width,
      int height,
      int target,
      int immutable,
      int compressed,
      long offset,
      long bytes,
      long capacity,
      int sourcePbo,
      int destinationPbo,
      boolean sourceOwned,
      boolean sourceReady,
      boolean stampCurrent,
      boolean assetCurrent,
      boolean sameOwner,
      boolean sameContext,
      boolean sameCapabilities,
      boolean targetCurrent,
      boolean noQueuedWork,
      boolean noAlias,
      boolean destinationMutable) {
    boolean eligible() {
      return glId > 0
          && width > 0
          && height > 0
          && width <= 8192
          && height <= 8192
          && target == GL_TEXTURE_2D
          && immutable == GL_FALSE
          && compressed == GL_FALSE
          && bytes == 4L * width * height
          && bytes <= ChunkAssets.BATCH
          && offset >= 0
          && capacity >= bytes
          && offset <= capacity - bytes
          && sourcePbo > 0
          && destinationPbo > 0
          && sourcePbo != destinationPbo
          && sourceOwned
          && sourceReady
          && stampCurrent
          && assetCurrent
          && sameOwner
          && sameContext
          && sameCapabilities
          && targetCurrent
          && noQueuedWork
          && noAlias
          && destinationMutable;
    }
  }

  record Read(int target, int level, int format, int type, long offset, int texture, int pbo) {
    boolean matches(Candidate proof) {
      return proof != null
          && proof.eligible()
          && target == GL_TEXTURE_2D
          && level == 0
          && format == GL_RGBA
          && type == GL_UNSIGNED_BYTE
          && offset == proof.offset()
          && texture == proof.glId()
          && pbo == proof.sourcePbo();
    }
  }

  static Read arguments(Object[] args, int texture, int pbo) {
    if (args == null
        || args.length != 5
        || !(args[0] instanceof Integer target)
        || !(args[1] instanceof Integer level)
        || !(args[2] instanceof Integer format)
        || !(args[3] instanceof Integer type)
        || !(args[4] instanceof Long offset)) return null;
    return new Read(target, level, format, type, offset, texture, pbo);
  }

  /** A wrapper/core delegation is one physical read; a second outer call is not. */
  static final class ReadSequence {
    final Candidate proof;
    int depth;
    String outer;
    boolean used, done, bad;

    ReadSequence(Candidate proof) {
      this.proof = proof;
    }

    boolean enter(String wrapper, Read read) {
      if (bad
          || done
          || read == null
          || !read.matches(proof)
          || !("GL11".equals(wrapper) || "GL11C".equals(wrapper))) return reject();
      if (depth == 0) {
        if (used) return reject();
        used = true;
        outer = wrapper;
        depth = 1;
        return true;
      }
      if (depth == 1 && "GL11".equals(outer) && "GL11C".equals(wrapper)) {
        depth = 2;
        return true;
      }
      return reject();
    }

    private boolean reject() {
      bad = true;
      return false;
    }

    void exit(String wrapper, boolean error) {
      if (error
          || depth < 1
          || depth == 2 && !"GL11C".equals(wrapper)
          || depth == 1 && !outer.equals(wrapper)) {
        bad = true;
        return;
      }
      if (--depth == 0) done = true;
    }

    boolean complete() {
      return used && done && depth == 0 && !bad;
    }

    boolean invalid() {
      return bad;
    }
  }

  private static final class Scope {
    final ChunkAssets bank;
    final ChunkAssets.Import imp;
    final WorldFrameBridge bridge;
    final WorldRetainedTarget.Snapshot target;
    final Object capabilities;
    final Thread owner;
    final long context, epoch;
    final Candidate proof;
    final ReadSequence sequence;
    volatile boolean invalid;

    Scope(
        ChunkAssets bank,
        ChunkAssets.Import imp,
        WorldFrameBridge bridge,
        WorldRetainedTarget.Snapshot target,
        Candidate proof) {
      this.bank = bank;
      this.imp = imp;
      this.bridge = bridge;
      this.target = target;
      this.proof = proof;
      capabilities = target.capabilities();
      context = target.context();
      epoch = WorldRetention.epoch();
      owner = Thread.currentThread();
      sequence = new ReadSequence(proof);
    }
  }

  private record Permit(Scope scope, String wrapper) {}

  /** False leaves the original Source.readToPbo call, including its lazy path, intact. */
  static boolean pack(ChunkAssets bank, ChunkAssets.Import imp) {
    if (!enabled()) return false;
    attempts++;
    Scope scope = capture(bank, imp);
    if (scope == null) {
      rejected++;
      return false;
    }
    if (active != null) {
      rejected++;
      return false;
    }
    int oldActive = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int bound = glGetInteger(GL_TEXTURE_BINDING_2D), cached = Texture.lastTextureID;
    try {
      // Ready positive identity was proved before binding: never bindalways().
      glBindTexture(GL_TEXTURE_2D, scope.proof.glId());
      if (!current(scope) || glGetInteger(GL_TEXTURE_BINDING_2D) != scope.proof.glId())
        return false;
      active = scope;
      admitted++;
      try {
        read(scope);
        if (scope.sequence.complete() && !scope.invalid) completed++;
        else revoked++;
      } finally {
        active = null;
      }
      return true;
    } finally {
      glBindTexture(GL_TEXTURE_2D, bound);
      Texture.lastTextureID = cached;
      glActiveTexture(oldActive);
    }
  }

  /** The sole token-authorized call site. Its ABI is fixed to L0/RGBA/U8/long. */
  private static void read(Scope scope) {
    glGetTexImage(GL_TEXTURE_2D, 0, GL_RGBA, GL_UNSIGNED_BYTE, scope.proof.offset());
  }

  private static Scope capture(ChunkAssets bank, ChunkAssets.Import imp) {
    if (bank == null
        || imp == null
        || bank.failed
        || bank.cpuMode
        || bank.queued
        || bank.pending == null
        || !bank.pending.contains(imp)
        || bank.transfer == null
        || WorldRetention.internal()
        || OwnedWorldSession.busy
        || ActorBatchSession.busy
        || OwnedWorldSession.pending != null
        || ActorBatchSession.pending != null) return null;
    var asset = imp.asset();
    var source = imp.source();
    var bridge = OwnedWorldSession.bridge;
    if (source == null
        || asset == null
        || asset.mipSource != null
        || asset.r8Version != 0
        || asset.directEpoch != 0
        || source.dynamic()
        || !(asset.key instanceof TextureID owner)
        || source.texture.getTextureId() != owner
        || !owner.isReady()
        || owner.getID() <= 0
        || source.texture.getID() != owner.getID()
        || !asset.pending
        || asset.ready
        || !asset.counted
        || bank.current.get(owner) != asset
        || !asset.currentSource()
        || !asset.stamp.equals(ChunkAssets.Stamp.of(source))
        || bridge == null
        || !bridge.retained()
        || bridge.retention == null
        || bridge.retention.failed
        || bridge.host != bank.context
        || bridge.transfer == null
        || bridge.retention.target == null
        || !independentTransfers(bank.transfer, bridge.transfer, bank.context)
        || Thread.currentThread() != bank.context.owner
        || OwnedWorldSession.owner != null && OwnedWorldSession.owner != Thread.currentThread())
      return null;
    var target = bridge.retention.target;
    try {
      int id = owner.getID();
      var caps = GL.getCapabilities();
      long context = GLFW.glfwGetCurrentContext();
      if (!caps.OpenGL45
          || target.capabilities() != caps
          || target.context() != context
          || context == 0
          || target.device() != bank.context.device.address()
          || target.queue() != bank.context.queue.address()
          || target.family() != bank.context.family
          || !target.matchesCurrent(bank.context)) return null;
      int sourcePbo = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
      if (sourcePbo <= 0
          || sourcePbo != bank.transfer.glBuffer
          || sourcePbo == bridge.transfer.glBuffer
          || !glIsTexture(id)) return null;
      boolean mutable =
          mutable(target.color()) && mutable(target.depth()) && mutable(target.stencilAttachment());
      long bytes = 4L * asset.stamp.w() * asset.stamp.h();
      long capacity = glGetBufferParameteri64(GL_PIXEL_PACK_BUFFER, GL_BUFFER_SIZE);
      var proof =
          new Candidate(
              id,
              glGetTextureLevelParameteri(id, 0, GL_TEXTURE_WIDTH),
              glGetTextureLevelParameteri(id, 0, GL_TEXTURE_HEIGHT),
              glGetTextureParameteri(id, GL_TEXTURE_TARGET),
              glGetTextureParameteri(id, GL_TEXTURE_IMMUTABLE_FORMAT),
              glGetTextureLevelParameteri(id, 0, GL_TEXTURE_COMPRESSED),
              imp.offset(),
              bytes,
              Math.min(capacity, bank.transfer.capacity),
              sourcePbo,
              bridge.transfer.glBuffer,
              source.texture.getTextureId() == owner,
              owner.isReady(),
              asset.stamp.equals(ChunkAssets.Stamp.of(source)),
              asset.currentSource() && bank.current.get(owner) == asset,
              Thread.currentThread() == bank.context.owner,
              context == target.context(),
              caps == target.capabilities(),
              target.matchesCurrent(bank.context),
              OwnedWorldSession.pending == null && ActorBatchSession.pending == null,
              !target.aliases(id),
              mutable);
      if (proof.width() != asset.stamp.w()
          || proof.height() != asset.stamp.h()
          || proof.sourcePbo() != bank.transfer.glBuffer
          || glGetTextureLevelParameteri(id, 0, GL_TEXTURE_DEPTH) != 1
          || !proof.eligible()
          || !packState()) return null;
      return new Scope(bank, imp, bridge, target, proof);
    } catch (RuntimeException unsupported) {
      return null;
    }
  }

  /** Texture views and their backing objects require immutable storage. */
  private static boolean mutable(WorldRetainedTarget.Attachment attachment) {
    return attachment != null
        && (attachment.absent()
            || attachment.type() == GL_RENDERBUFFER
            || attachment.type() == GL_TEXTURE
                && glGetTextureParameteri(attachment.id(), GL_TEXTURE_IMMUTABLE_FORMAT)
                    == GL_FALSE);
  }

  private static boolean packState() {
    return glGetInteger(GL_PACK_ALIGNMENT) == 1
        && glGetInteger(GL_PACK_ROW_LENGTH) == 0
        && glGetInteger(GL_PACK_SKIP_PIXELS) == 0
        && glGetInteger(GL_PACK_SKIP_ROWS) == 0
        && glGetInteger(GL_PACK_SWAP_BYTES) == 0
        && glGetInteger(GL_PACK_LSB_FIRST) == 0;
  }

  /** Both constructors own dedicated allocations; names alone are insufficient. */
  private static boolean independentTransfers(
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

  private static boolean current(Scope scope) {
    var bank = scope.bank;
    var imp = scope.imp;
    var asset = imp.asset();
    var source = imp.source();
    return enabled()
        && !scope.invalid
        && Thread.currentThread() == scope.owner
        && Thread.currentThread() == bank.context.owner
        && GLFW.glfwGetCurrentContext() == scope.context
        && GL.getCapabilities() == scope.capabilities
        && WorldRetention.epoch() == scope.epoch
        && !WorldRetention.internal()
        && !OwnedWorldSession.busy
        && !ActorBatchSession.busy
        && OwnedWorldSession.pending == null
        && ActorBatchSession.pending == null
        && OwnedWorldSession.bridge == scope.bridge
        && scope.bridge.retained()
        && scope.bridge.retention.target == scope.target
        && !scope.bridge.retention.failed
        && bank.pending != null
        && bank.pending.contains(imp)
        && !bank.queued
        && bank.transfer != null
        && bank.transfer.glBuffer == scope.proof.sourcePbo()
        && scope.bridge.transfer != null
        && scope.bridge.transfer.glBuffer == scope.proof.destinationPbo()
        && independentTransfers(bank.transfer, scope.bridge.transfer, bank.context)
        && source.texture.getTextureId() == asset.key
        && source.texture.getTextureId().isReady()
        && source.texture.getID() == scope.proof.glId()
        && asset.pending
        && asset.counted
        && !asset.ready
        && bank.current.get(asset.key) == asset
        && asset.currentSource()
        && asset.stamp.equals(ChunkAssets.Stamp.of(source))
        && scope.target.matchesCurrent(bank.context)
        && !scope.target.aliases(scope.proof.glId())
        && packState();
  }

  static Object enter(String wrapper, Object[] arguments) {
    Scope scope = active;
    if (scope == null || scope.owner != Thread.currentThread()) return null;
    try {
      Read actual =
          arguments(
              arguments,
              glGetInteger(GL_TEXTURE_BINDING_2D),
              glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING));
      boolean caller =
          StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
              .walk(
                  frames ->
                      frames
                          .dropWhile(
                              frame ->
                                  frame.getDeclaringClass() == WorldSourceRead.class
                                          && frame.getMethodName().equals("enter")
                                      || frame.getDeclaringClass() == WorldRetention.class
                                          && frame.getMethodName().equals("sourceReadEnter"))
                          .dropWhile(
                              frame ->
                                  (frame.getClassName().equals("org.lwjgl.opengl.GL11")
                                          || frame.getClassName().equals("org.lwjgl.opengl.GL11C"))
                                      && frame.getMethodName().equals("glGetTexImage")
                                      && frame.getDescriptor().equals("(IIIIJ)V"))
                          .findFirst()
                          .map(
                              frame ->
                                  frame.getDeclaringClass() == WorldSourceRead.class
                                      && frame.getMethodName().equals("read")
                                      && frame
                                          .getDescriptor()
                                          .equals("(Lpzvk/vulkan/WorldSourceRead$Scope;)V"))
                          .orElse(false));
      if (!caller || !current(scope) || !scope.sequence.enter(wrapper, actual)) {
        scope.invalid = true;
        return null;
      }
      return new Permit(scope, wrapper);
    } catch (RuntimeException unsupported) {
      scope.invalid = true;
      return null;
    }
  }

  static void exit(Object token, Throwable error) {
    if (!(token instanceof Permit permit)) return;
    Scope scope = permit.scope();
    if (active != scope || Thread.currentThread() != scope.owner) {
      scope.invalid = true;
      return;
    }
    scope.sequence.exit(permit.wrapper(), error != null);
    if (error != null) scope.invalid = true;
  }

  static void invalidate() {
    Scope scope = active;
    if (scope != null) scope.invalid = true;
  }
}
