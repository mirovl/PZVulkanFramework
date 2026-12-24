// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL45.*;

import java.util.List;
import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;
import zombie.core.textures.Texture;
import zombie.core.textures.TextureID;

/**
 * One exact unrelated mutable packed mip chain may cross a retained destination. Original
 * glGetTexImage reads, full warm validation and external ownership stay. This is boundary
 * avoidance, not pixel-read avoidance or sampler equivalence.
 */
final class WorldMipRead {
  private WorldMipRead() {}

  static long attempts,
      admitted,
      completed,
      rejected,
      revoked,
      physicalReads,
      completedLevels,
      wrapperEntries;
  private static volatile Scope active;

  static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.retainIndependentMipReads")
        && WorldRetention.enabled()
        && WorldAtlas.sharedEnabled();
  }

  /** Immutable CPU-checkable proof. owner/context facts are supplied only by capture. */
  record Candidate(
      int glId,
      int width,
      int height,
      int levels,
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
      boolean destinationMutable,
      boolean transfersIndependent) {
    boolean eligible() {
      long expected = chainBytes(width, height, levels);
      return glId > 0
          && expected > 0
          && target == GL_TEXTURE_2D
          && immutable == GL_FALSE
          && compressed == GL_FALSE
          && bytes == expected
          && offset >= 0
          && (offset & 3) == 0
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
          && destinationMutable
          && transfersIndependent;
    }

    long levelOffset(int level) {
      if (level < 0 || level >= levels || chainBytes(width, height, levels) <= 0) return -1;
      long result = offset;
      for (int n = 0; n < level; n++) {
        long size = 4L * Math.max(1, width >> n) * Math.max(1, height >> n);
        if (result > Long.MAX_VALUE - size) return -1;
        result += size;
      }
      return result;
    }
  }

  static long chainBytes(int width, int height, int levels) {
    if (width < 1
        || height < 1
        || width > 8192
        || height > 8192
        || (width & (width - 1)) != 0
        || (height & (height - 1)) != 0
        || (long) width * height > 4194304
        || levels < 2
        || levels > 32 - Integer.numberOfLeadingZeros(Math.max(width, height))) return -1;
    long bytes = 0;
    for (int n = 0; n < levels; n++)
      bytes += 4L * Math.max(1, width >> n) * Math.max(1, height >> n);
    return bytes <= WorldMipAtlas.MAX_SOURCE && bytes <= ChunkAssets.BATCH ? bytes : -1;
  }

  record Read(int target, int level, int format, int type, long offset, int texture, int pbo) {
    boolean matches(Candidate proof, int expectedLevel) {
      return proof != null
          && proof.eligible()
          && expectedLevel >= 0
          && expectedLevel < proof.levels()
          && level == expectedLevel
          && target == GL_TEXTURE_2D
          && format == GL_RGBA
          && type == GL_UNSIGNED_BYTE
          && offset == proof.levelOffset(level)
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

  /** Ordered physical levels; one GL11 primary may delegate once to GL11C. */
  static final class ReadSequence {
    final Candidate proof;
    int next, depth;
    String outer;
    boolean bad;

    ReadSequence(Candidate proof) {
      this.proof = proof;
    }

    boolean enter(String wrapper, Read read) {
      if (bad
          || read == null
          || !read.matches(proof, next)
          || !("GL11".equals(wrapper) || "GL11C".equals(wrapper))) return reject();
      if (depth == 0) {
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
      if (bad
          || error
          || depth < 1
          || depth == 2 && !"GL11C".equals(wrapper)
          || depth == 1 && !outer.equals(wrapper)) {
        bad = true;
        return;
      }
      if (--depth == 0) {
        next++;
        outer = null;
      }
    }

    boolean complete() {
      return proof != null && proof.eligible() && !bad && depth == 0 && next == proof.levels();
    }

    boolean invalid() {
      return bad;
    }

    void invalidate() {
      bad = true;
    }
  }

  private static final class Scope {
    final ChunkAssets bank;
    final ChunkAssets.Import imp;
    final List<ChunkAssets.Import> pending;
    final ChunkAssets.Asset asset;
    final ChunkMipSource source;
    final TextureID owner;
    final ChunkTransfer sourceTransfer, destinationTransfer;
    final WorldFrameBridge bridge;
    final WorldRetainedTarget.Snapshot target;
    final Candidate proof;
    final ReadSequence sequence;
    final Object capabilities, imageObject;
    final Thread thread;
    final long context, epoch;
    final long sourceBuffer,
        sourceMemory,
        destinationBuffer,
        destinationMemory,
        image,
        imageMemory,
        imageView,
        sampledView;
    final int sourceGlMemory, destinationGlMemory;
    volatile boolean invalid;
    boolean issued;
    final TransferIdentity sourceHandles, destinationHandles;

    Scope(ChunkAssets bank, ChunkAssets.Import imp, WorldFrameBridge bridge, Candidate proof) {
      this.bank = bank;
      this.imp = imp;
      pending = bank.pending;
      asset = imp.asset();
      source = asset.mipSource;
      owner = source.texture;
      this.bridge = bridge;
      target = bridge.retention.target;
      this.proof = proof;
      sequence = new ReadSequence(proof);
      capabilities = target.capabilities();
      context = target.context();
      epoch = WorldRetention.epoch();
      thread = Thread.currentThread();
      sourceTransfer = bank.transfer;
      destinationTransfer = bridge.transfer;
      sourceHandles = handles(sourceTransfer);
      destinationHandles = handles(destinationTransfer);
      sourceBuffer = sourceTransfer.buffer;
      sourceMemory = sourceTransfer.memory;
      sourceGlMemory = sourceTransfer.glMemory;
      destinationBuffer = destinationTransfer.buffer;
      destinationMemory = destinationTransfer.memory;
      destinationGlMemory = destinationTransfer.glMemory;
      imageObject = asset.image;
      image = asset.image.image;
      imageMemory = asset.image.memory;
      imageView = asset.image.view;
      sampledView = asset.image.sampledView;
    }
  }

  private record Permit(Scope scope, String wrapper, int level) {}

  static boolean pack(ChunkAssets bank, ChunkAssets.Import imp) {
    if (!enabled()) return false;
    attempts++;
    if (active != null) {
      rejected++;
      return false;
    }
    Scope scope = capture(bank, imp);
    if (scope == null) {
      rejected++;
      return false;
    }
    int oldActive = glGetInteger(GL_ACTIVE_TEXTURE);
    glActiveTexture(GL_TEXTURE0);
    int bound = glGetInteger(GL_TEXTURE_BINDING_2D), cached = Texture.lastTextureID;
    try {
      glBindTexture(GL_TEXTURE_2D, scope.proof.glId());
      if (!current(scope, 0) || glGetInteger(GL_TEXTURE_BINDING_2D) != scope.proof.glId()) {
        rejected++;
        return false;
      }
      active = scope;
      admitted++;
      try {
        for (int level = 0; level < scope.proof.levels(); level++) {
          scope.issued = true;
          read(scope, level);
          // Wrapper exits may have conservatively revoked retention.
          // Never restart or replay a partially issued chain.
          if (!sourceStable(scope) || !levelStorage(scope.proof, level))
            throw new IllegalStateException("Independent mip original source changed during read");
        }
        if (!sourceStable(scope) || !allLevels(scope.proof))
          throw new IllegalStateException(
              "Independent mip original generation changed before publication");
        if (scope.invalid) {
          revoked++;
          return true;
        }
        if (!scope.sequence.complete() || !current(scope, scope.proof.levels() - 1))
          throw new IllegalStateException(
              "Independent mip read protocol was not completely observed");
        completed++;
        completedLevels += scope.proof.levels();
        return true;
      } catch (Throwable error) {
        scope.invalid = true;
        revoked++;
        WorldRetention.nativeBoundary("retained independent mip exception/source uncertainty");
        throw error;
      } finally {
        active = null;
      }
    } finally {
      glBindTexture(GL_TEXTURE_2D, bound);
      Texture.lastTextureID = cached;
      glActiveTexture(oldActive);
    }
  }

  /** Exact sole permit-bearing ABI, one unchanged original long-offset read/level. */
  private static void read(Scope scope, int level) {
    org.lwjgl.opengl.GL11.glGetTexImage(
        GL_TEXTURE_2D, level, GL_RGBA, GL_UNSIGNED_BYTE, scope.proof.levelOffset(level));
  }

  private static boolean pending(ChunkAssets bank, ChunkAssets.Import imp) {
    if (bank.pending == null || bank.pending.size() != 1) return false;
    return bank.pending.get(0) == imp;
  }

  private static boolean transfers(ChunkTransfer a, ChunkTransfer b, ModelInterop host) {
    return a != null
        && b != null
        && a != b
        && a.context == host
        && b.context == host
        && a.buffer != 0
        && b.buffer != 0
        && a.buffer != b.buffer
        && a.memory != 0
        && b.memory != 0
        && a.memory != b.memory
        && a.glMemory > 0
        && b.glMemory > 0
        && a.glMemory != b.glMemory
        && a.glBuffer > 0
        && b.glBuffer > 0
        && a.glBuffer != b.glBuffer
        && handles(a).independent(handles(b));
  }

  record TransferIdentity(
      long buffer,
      long memory,
      long memoryHandle,
      long toVk,
      long toGl,
      long handleVk,
      long handleGl,
      long fence,
      int glMemory,
      int glBuffer,
      int glToVk,
      int glToGl,
      long init,
      long command,
      long capacity,
      long allocated) {
    boolean eligible() {
      return buffer != 0
          && memory != 0
          && memoryHandle != 0
          && toVk != 0
          && toGl != 0
          && toVk != toGl
          && handleVk != 0
          && handleGl != 0
          && memoryHandle != handleVk
          && memoryHandle != handleGl
          && handleVk != handleGl
          && fence != 0
          && glMemory > 0
          && glBuffer > 0
          && glToVk > 0
          && glToGl > 0
          && glToVk != glToGl
          && init != 0
          && command != 0
          && init != command
          && capacity > 0
          && allocated >= capacity;
    }

    boolean independent(TransferIdentity b) {
      if (b == null || !eligible() || !b.eligible()) return false;
      return buffer != b.buffer
          && memory != b.memory
          && fence != b.fence
          && glMemory != b.glMemory
          && glBuffer != b.glBuffer
          && toVk != b.toVk
          && toVk != b.toGl
          && toGl != b.toVk
          && toGl != b.toGl
          && glToVk != b.glToVk
          && glToVk != b.glToGl
          && glToGl != b.glToVk
          && glToGl != b.glToGl
          && init != b.init
          && init != b.command
          && command != b.init
          && command != b.command
          && memoryHandle != b.memoryHandle
          && memoryHandle != b.handleVk
          && memoryHandle != b.handleGl
          && handleVk != b.memoryHandle
          && handleVk != b.handleVk
          && handleVk != b.handleGl
          && handleGl != b.memoryHandle
          && handleGl != b.handleVk
          && handleGl != b.handleGl;
    }
  }

  private static TransferIdentity handles(ChunkTransfer t) {
    return new TransferIdentity(
        t.buffer,
        t.memory,
        t.memoryHandle,
        t.toVk,
        t.toGl,
        t.handleVk,
        t.handleGl,
        t.fence,
        t.glMemory,
        t.glBuffer,
        t.glToVk,
        t.glToGl,
        t.init == null ? 0 : t.init.address(),
        t.command == null ? 0 : t.command.address(),
        t.capacity,
        t.allocated);
  }

  private static boolean layout(ChunkMipSource source, Candidate proof) {
    var a = source.layout;
    if (a == null
        || a.width() != proof.width()
        || a.height() != proof.height()
        || a.levels() != proof.levels()
        || a.bytes() != proof.bytes()
        || a.offsets() == null
        || a.offsets().length != proof.levels()) return false;
    for (int i = 0; i < a.levels(); i++)
      if (a.offsets()[i] != proof.levelOffset(i) - proof.offset()) return false;
    return true;
  }

  private static boolean asset(ChunkAssets bank, ChunkAssets.Import imp) {
    if (bank == null
        || imp == null
        || bank.failed
        || bank.cpuMode
        || bank.cpuTransfer != null
        || bank.queued
        || !pending(bank, imp)
        || bank.transfer == null
        || !bank.directLeases.isEmpty()) return false;
    var a = imp.asset();
    if (a == null
        || a.mipSource == null
        || imp.source() != null
        || !(a.key instanceof TextureID owner)) return false;
    var source = a.mipSource;
    return source.texture == owner
        && owner.isReady()
        && owner.getID() > 0
        && source.current()
        && a.mipStamp == source.generation
        && a.stamp.equals(source.stamp)
        && a.stamp.revision() == source.generation.revision()
        && a.r8Version == 0
        && a.r8Metadata == null
        && a.directEpoch == 0
        && !a.directRehydrated
        && !a.directNonpacked
        && a.nativeFallbackEpoch == 0
        && !a.nativeCompatibilityPbo
        && !a.cpuFirstDeferred
        && a.pending
        && !a.ready
        && a.counted
        && a.refs == 0
        && a.currentSource()
        && bank.current.get(owner) == a
        && bank.all.contains(a)
        && a.image != null
        && a.image.context == bank.context
        && a.image.image != 0
        && a.image.memory != 0
        && a.image.view != 0
        && a.image.sampledView != 0
        && a.image.levels == source.generation.levels()
        && a.image.width == a.stamp.w()
        && a.image.height == a.stamp.h()
        && a.format == org.lwjgl.vulkan.VK10.VK_FORMAT_R8G8B8A8_UNORM;
  }

  private static boolean noQueued() {
    return !OwnedWorldSession.busy
        && !ActorBatchSession.busy
        && OwnedWorldSession.pending == null
        && ActorBatchSession.pending == null;
  }

  private static boolean sameDevice(WorldFrameBridge bridge, ChunkAssets bank) {
    var host = bank.context;
    var device = bridge.device;
    return bridge.host == host
        && host != null
        && host.device != null
        && host.queue != null
        && device != null
        && device == LiveActorMaterials.gpu
        && host == LiveActorMaterials.host
        && device.device != null
        && device.queue != null
        && host.device.address() == device.device.address()
        && host.queue.address() == device.queue.address()
        && host.family == device.family;
  }

  private static Scope capture(ChunkAssets bank, ChunkAssets.Import imp) {
    if (!asset(bank, imp)
        || !noQueued()
        || WorldRetention.internal()
        || WorldRetention.conditionalBlocked()
        || Thread.currentThread() != bank.context.owner
        || OwnedWorldSession.owner != null && OwnedWorldSession.owner != Thread.currentThread())
      return null;
    var bridge = OwnedWorldSession.bridge;
    if (bridge == null
        || bridge.closed
        || !bridge.glOwned
        || !bank.transfer.orphanGl
        || !sameDevice(bridge, bank)
        || bridge.retention == null
        || bridge.retention.failed
        || !bridge.retained()
        || bridge.retention.externalPending
        || bridge.retention.target == null
        || !transfers(bank.transfer, bridge.transfer, bank.context)) return null;
    var source = imp.asset().mipSource;
    var target = bridge.retention.target;
    try {
      var caps = GL.getCapabilities();
      long context = GLFW.glfwGetCurrentContext();
      int id = source.texture.getID();
      if (!caps.OpenGL45
          || target.capabilities() != caps
          || target.context() != context
          || context == 0
          || target.device() != bank.context.device.address()
          || target.queue() != bank.context.queue.address()
          || target.family() != bank.context.family
          || !target.matchesCurrent(bank.context)
          || !glIsTexture(id)) return null;
      int pbo = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING);
      if (pbo != bank.transfer.glBuffer || !packState()) return null;
      long capacity =
          Math.min(
              bank.transfer.capacity,
              glGetBufferParameteri64(GL_PIXEL_PACK_BUFFER, GL_BUFFER_SIZE));
      var proof =
          new Candidate(
              id,
              source.generation.width(),
              source.generation.height(),
              source.generation.levels(),
              glGetTextureParameteri(id, GL_TEXTURE_TARGET),
              glGetTextureParameteri(id, GL_TEXTURE_IMMUTABLE_FORMAT),
              glGetTextureLevelParameteri(id, 0, GL_TEXTURE_COMPRESSED),
              imp.offset(),
              source.layout.bytes(),
              capacity,
              pbo,
              bridge.transfer.glBuffer,
              source.texture == imp.asset().key,
              source.texture.isReady(),
              source.current(),
              asset(bank, imp),
              Thread.currentThread() == bank.context.owner,
              context == target.context(),
              caps == target.capabilities(),
              target.matchesCurrent(bank.context),
              noQueued(),
              !target.aliases(id),
              mutable(target.color())
                  && mutable(target.depth())
                  && mutable(target.stencilAttachment()),
              transfers(bank.transfer, bridge.transfer, bank.context));
      if (!proof.eligible() || !layout(source, proof) || !allLevels(proof)) return null;
      return new Scope(bank, imp, bridge, proof);
    } catch (RuntimeException unsupported) {
      return null;
    }
  }

  private static boolean mutable(WorldRetainedTarget.Attachment a) {
    return a != null
        && (a.absent()
            || a.type() == GL_RENDERBUFFER
            || a.type() == GL_TEXTURE
                && glGetTextureParameteri(a.id(), GL_TEXTURE_IMMUTABLE_FORMAT) == GL_FALSE);
  }

  private static boolean packState() {
    return glGetInteger(GL_PACK_ALIGNMENT) == 1
        && glGetInteger(GL_PACK_ROW_LENGTH) == 0
        && glGetInteger(GL_PACK_SKIP_PIXELS) == 0
        && glGetInteger(GL_PACK_SKIP_ROWS) == 0
        && glGetInteger(GL_PACK_SWAP_BYTES) == 0
        && glGetInteger(GL_PACK_LSB_FIRST) == 0
        && glGetInteger(GL_PACK_IMAGE_HEIGHT) == 0
        && glGetInteger(GL_PACK_SKIP_IMAGES) == 0;
  }

  private static boolean sourceStorage(Candidate p) {
    return glIsTexture(p.glId())
        && glGetTextureParameteri(p.glId(), GL_TEXTURE_TARGET) == GL_TEXTURE_2D
        && glGetTextureParameteri(p.glId(), GL_TEXTURE_IMMUTABLE_FORMAT) == GL_FALSE
        && glGetTextureParameteri(p.glId(), GL_TEXTURE_SWIZZLE_R) == GL_RED
        && glGetTextureParameteri(p.glId(), GL_TEXTURE_SWIZZLE_G) == GL_GREEN
        && glGetTextureParameteri(p.glId(), GL_TEXTURE_SWIZZLE_B) == GL_BLUE
        && glGetTextureParameteri(p.glId(), GL_TEXTURE_SWIZZLE_A) == GL_ALPHA;
  }

  private static boolean levelStorage(Candidate p, int level) {
    if (level < 0 || level >= p.levels()) return false;
    int id = p.glId();
    int format = glGetTextureLevelParameteri(id, level, GL_TEXTURE_INTERNAL_FORMAT);
    return glGetTextureLevelParameteri(id, level, GL_TEXTURE_WIDTH)
            == Math.max(1, p.width() >> level)
        && glGetTextureLevelParameteri(id, level, GL_TEXTURE_HEIGHT)
            == Math.max(1, p.height() >> level)
        && glGetTextureLevelParameteri(id, level, GL_TEXTURE_DEPTH) == 1
        && glGetTextureLevelParameteri(id, level, GL_TEXTURE_COMPRESSED) == GL_FALSE
        && (format == GL_RGBA || format == GL_RGBA8)
        && glGetTextureLevelParameteri(id, level, GL_TEXTURE_RED_SIZE) == 8
        && glGetTextureLevelParameteri(id, level, GL_TEXTURE_GREEN_SIZE) == 8
        && glGetTextureLevelParameteri(id, level, GL_TEXTURE_BLUE_SIZE) == 8
        && glGetTextureLevelParameteri(id, level, GL_TEXTURE_ALPHA_SIZE) == 8;
  }

  private static boolean allLevels(Candidate p) {
    if (!sourceStorage(p)) return false;
    for (int n = 0; n < p.levels(); n++) if (!levelStorage(p, n)) return false;
    return true;
  }

  /**
   * Source validity is separate from retained destination validity. A benign unrelated draw may
   * revoke retention without changing the original bytes.
   */
  private static boolean sourceStable(Scope s) {
    var bank = s.bank;
    var a = s.asset;
    return Thread.currentThread() == s.thread
        && Thread.currentThread() == bank.context.owner
        && GLFW.glfwGetCurrentContext() == s.context
        && GL.getCapabilities() == s.capabilities
        && WorldRetention.epoch() == s.epoch
        && bank.pending == s.pending
        && pending(bank, s.imp)
        && asset(bank, s.imp)
        && a == s.imp.asset()
        && a.mipSource == s.source
        && s.owner == s.source.texture
        && s.owner.getID() == s.proof.glId()
        && s.source.current()
        && layout(s.source, s.proof)
        && bank.transfer == s.sourceTransfer
        && bank.transfer.orphanGl
        && handles(bank.transfer).equals(s.sourceHandles)
        && bank.transfer.buffer == s.sourceBuffer
        && bank.transfer.memory == s.sourceMemory
        && bank.transfer.glMemory == s.sourceGlMemory
        && bank.transfer.glBuffer == s.proof.sourcePbo()
        && a.image == s.imageObject
        && a.image.image == s.image
        && a.image.memory == s.imageMemory
        && a.image.view == s.imageView
        && a.image.sampledView == s.sampledView
        && sourceStorage(s.proof)
        && glGetInteger(GL_ACTIVE_TEXTURE) == GL_TEXTURE0
        && glGetInteger(GL_TEXTURE_BINDING_2D) == s.proof.glId()
        && glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING) == s.proof.sourcePbo()
        && Math.min(
                bank.transfer.capacity,
                glGetBufferParameteri64(GL_PIXEL_PACK_BUFFER, GL_BUFFER_SIZE))
            == s.proof.capacity()
        && packState();
  }

  private static boolean current(Scope s, int level) {
    return enabled()
        && !s.invalid
        && !WorldRetention.internal()
        && !WorldRetention.conditionalBlocked()
        && noQueued()
        && sourceStable(s)
        && levelStorage(s.proof, level)
        && OwnedWorldSession.bridge == s.bridge
        && !s.bridge.closed
        && s.bridge.glOwned
        && sameDevice(s.bridge, s.bank)
        && s.bridge.retained()
        && s.bridge.retention != null
        && !s.bridge.retention.failed
        && !s.bridge.retention.externalPending
        && s.bridge.retention.target == s.target
        && s.bridge.transfer == s.destinationTransfer
        && handles(s.bridge.transfer).equals(s.destinationHandles)
        && s.bridge.transfer.buffer == s.destinationBuffer
        && s.bridge.transfer.memory == s.destinationMemory
        && s.bridge.transfer.glMemory == s.destinationGlMemory
        && s.bridge.transfer.glBuffer == s.proof.destinationPbo()
        && transfers(s.sourceTransfer, s.destinationTransfer, s.bank.context)
        && s.target.matchesCurrent(s.bank.context)
        && !s.target.aliases(s.proof.glId())
        && mutable(s.target.color())
        && mutable(s.target.depth())
        && mutable(s.target.stencilAttachment());
  }

  static Object enter(String wrapper, Object[] args) {
    Scope s = active;
    if (s == null || s.thread != Thread.currentThread()) return null;
    try {
      Read actual =
          arguments(
              args,
              glGetInteger(GL_TEXTURE_BINDING_2D),
              glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING));
      boolean caller =
          StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
              .walk(
                  frames ->
                      frames
                          .dropWhile(
                              frame ->
                                  frame.getDeclaringClass() == WorldMipRead.class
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
                                  frame.getDeclaringClass() == WorldMipRead.class
                                      && frame.getMethodName().equals("read")
                                      && frame
                                          .getDescriptor()
                                          .equals("(Lpzvk/vulkan/WorldMipRead$Scope;I)V"))
                          .orElse(false));
      int depth = s.sequence.depth;
      if (!caller
          || actual == null
          || !current(s, actual.level())
          || !s.sequence.enter(wrapper, actual)) {
        s.invalid = true;
        s.sequence.invalidate();
        return null;
      }
      wrapperEntries++;
      if (depth == 0) physicalReads++;
      return new Permit(s, wrapper, actual.level());
    } catch (RuntimeException unsupported) {
      s.invalid = true;
      s.sequence.invalidate();
      return null;
    }
  }

  static void exit(Object token, Throwable error) {
    if (!(token instanceof Permit p)) return;
    Scope s = p.scope();
    try {
      if (active != s
          || s.thread != Thread.currentThread()
          || error != null
          || !current(s, p.level())) {
        s.invalid = true;
        s.sequence.invalidate();
        WorldRetention.nativeBoundary("retained independent mip exit revoked");
        return;
      }
      s.sequence.exit(p.wrapper(), false);
      if (s.sequence.invalid()) {
        s.invalid = true;
        WorldRetention.nativeBoundary("retained independent mip sequence revoked");
      }
    } catch (RuntimeException unsupported) {
      s.invalid = true;
      s.sequence.invalidate();
      WorldRetention.nativeBoundary("retained independent mip exit unsupported");
    }
  }

  static void invalidate() {
    Scope s = active;
    if (s != null) {
      s.invalid = true;
      s.sequence.invalidate();
    }
  }

  static String stats() {
    return "mipReadAttempts="
        + attempts
        + " mipReadAdmitted="
        + admitted
        + " mipReadCompleted="
        + completed
        + " mipReadRejected="
        + rejected
        + " mipReadRevoked="
        + revoked
        + " mipReadPhysicalEntries="
        + physicalReads
        + " mipReadCompletedLevels="
        + completedLevels
        + " mipReadWrapperEntries="
        + wrapperEntries;
  }
}
