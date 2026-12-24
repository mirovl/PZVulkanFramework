// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static pzvk.vulkan.FoundationFrame.*;

import java.nio.*;
import java.util.*;
import zombie.core.textures.*;

/**
 * Exact native TileDepthTexture upload bytes, owned independently of its GL storage. R8 is admitted
 * only as the stock special-sprite DEPTH sampler; generic RGBA stays strict.
 */
public final class WorldSpriteDepth {
  static final long CPU_LIMIT = 32L * 1024 * 1024, GPU_LIMIT = 32L * 1024 * 1024;
  static final int MAX_ENTRIES = 1024, MAX_PIXELS = 4194304, MAX_RESIDENT = 64;

  public record Pixels(TextureID owner, int glId, int width, int height, byte[] red) {
    public Pixels {
      if (red == null) throw new IllegalArgumentException("Sprite R8 pixels null");
      red = red.clone();
    }

    @Override
    public byte[] red() {
      return red.clone();
    }
  }

  record Source(long version, Pixels pixels) {}

  record Resident(Source source, FoundationDevice device, Ref ref, int bytes) {}

  record Archived(long version, int glId, int width, int height, R8DepthCodec.Encoded encoded) {}

  static final long ARCHIVE_LIMIT = 16L * 1024 * 1024;
  static final int MAX_ARCHIVED = 8192;
  static final LinkedHashMap<TextureID, Archived> archive = new LinkedHashMap<>(64, .75f, true);
  static long archiveBytes,
      archiveStores,
      archiveRestores,
      archiveHits,
      archiveEvictions,
      archiveRejects;
  // Content version survives CPU/GPU eviction. Each GPU allocation must still
  // advance independently past Foundation's deleted-resource tombstone.
  static long gpuAllocationSequence;

  record Unpack(
      int alignment,
      int rowLength,
      int skipPixels,
      int skipRows,
      int imageHeight,
      int skipImages,
      boolean swapBytes,
      boolean lsbFirst,
      int buffer) {}

  static final LinkedHashMap<TextureID, Source> cpu = new LinkedHashMap<>(64, .75f, true);
  static final LinkedHashMap<TextureID, Resident> resident = new LinkedHashMap<>(64, .75f, true);

  /**
   * Metadata owns no pixels. Both CPU leases and live bank assets protect it from capacity pruning;
   * a native revision still revokes it immediately.
   */
  private static final class Generation {
    final long version;
    final int glId, w, h;
    int references;
    boolean valid = true;

    Generation(long version, int glId, int w, int h) {
      this.version = version;
      this.glId = glId;
      this.w = w;
      this.h = h;
    }

    long version() {
      return version;
    }

    int glId() {
      return glId;
    }

    int w() {
      return w;
    }

    int h() {
      return h;
    }
  }

  private static final int MAX_GENERATIONS = 4096;
  private static final WeakHashMap<TextureID, Generation> generations = new WeakHashMap<>();
  private static final IdentityHashMap<Source, Integer> pins = new IdentityHashMap<>();
  private static final Set<Source> retired = Collections.newSetFromMap(new IdentityHashMap<>());
  private static int generationPins;
  static long typedRetiredBytes, typedPeakCpuBytes, typedLeases, typedCaptureRejects;
  static long sequence,
      cpuBytes,
      gpuBytes,
      captures,
      uploads,
      hits,
      rejected,
      invalidations,
      maxCaptureBytes,
      producerCalls,
      producerTasks,
      producerRuns,
      nativeUploads;

  /**
   * Alpha compatibility only: bounded lazy import of an original native R8 asset whose upload
   * predates our producer hook or whose CPU copy expired.
   */
  static long alphaRecovered,
      alphaRecoveryBytes,
      alphaRecoveryFailures,
      alphaRecoveryBudgetSkips,
      alphaRecoveryPriorErrors;

  private static long alphaRecoveryFrame = Long.MIN_VALUE, alphaRecoveryUsed;
  private static final long ALPHA_RECOVERY_FRAME_BYTES = 4L * 1024 * 1024;

  private static final class Recovery {
    final TextureID owner;
    final int id;
    boolean revised;

    Recovery(TextureID owner, int id) {
      this.owner = owner;
      this.id = id;
    }
  }

  private static Recovery recovering;
  static final Map<String, Long> reasons = new LinkedHashMap<>();

  static final class Scope {
    final Object producer;
    final boolean capture;

    Scope(Object p, boolean capture) {
      producer = p;
      this.capture = capture;
    }
  }

  static final ThreadLocal<ArrayDeque<Scope>> scopes = ThreadLocal.withInitial(ArrayDeque::new);

  private WorldSpriteDepth() {}

  static boolean enabled() {
    return WorldSpecialSprites.enabled() && Boolean.getBoolean("pz.vulkan.worldConsumers");
  }

  static boolean typedEnabled() {
    return Boolean.getBoolean("pz.vulkan.typedR8Sources");
  }

  /** An optional cache of literal native upload bytes, never a new pixel source. */
  static boolean archiveEnabled() {
    return Boolean.getBoolean("pz.vulkan.retainR8Sources")
        && enabled()
        && !typedEnabled()
        && pins.isEmpty()
        && retired.isEmpty()
        && typedRetiredBytes == 0
        && generationPins == 0;
  }

  private static Archived removeArchived(TextureID owner) {
    Archived old = archive.remove(owner);
    if (old != null) archiveBytes -= old.encoded().encodedBytes();
    return old;
  }

  private static void archiveVictim(TextureID owner, Source source) {
    if (!archiveEnabled() || owner == null || source == null) return;
    Pixels pixels = source.pixels();
    if (owner.getID() != pixels.glId()
        || integer(owner, "widthHw") != pixels.width()
        || integer(owner, "heightHw") != pixels.height()) return;
    try {
      var encoded = R8DepthCodec.encode(pixels.red);
      if (encoded == null) {
        archiveRejects++;
        return;
      }
      removeArchived(owner);
      while (!archive.isEmpty()
          && (archive.size() >= MAX_ARCHIVED
              || archiveBytes + encoded.encodedBytes() > ARCHIVE_LIMIT)) {
        removeArchived(archive.entrySet().iterator().next().getKey());
        archiveEvictions++;
      }
      archive.put(
          owner,
          new Archived(source.version(), pixels.glId(), pixels.width(), pixels.height(), encoded));
      archiveBytes += encoded.encodedBytes();
      archiveStores++;
    } catch (RuntimeException error) {
      archiveRejects++;
    }
  }

  /** Actual draw admission only. Pure shape/source/readiness oracles do not call this. */
  static synchronized boolean restore(TextureID owner, NativeModelTexture shape) {
    if (!archiveEnabled() || owner == null || shape == null || peek(cpu, owner) != null)
      return false;
    Archived old = peek(archive, owner);
    if (old == null
        || shape.array()
        || shape.levels() != 1
        || shape.layers() != 1
        || old.glId() != shape.id()
        || owner.getID() != old.glId()
        || old.width() != shape.width()
        || old.height() != shape.height()
        || integer(owner, "widthHw") != shape.width()
        || integer(owner, "heightHw") != shape.height()) return false;
    byte[] red;
    try {
      red = R8DepthCodec.decode(old.encoded());
    } catch (IllegalArgumentException error) {
      removeArchived(owner);
      archiveRejects++;
      return false;
    }
    if (red.length != count(shape.width(), shape.height())) {
      removeArchived(owner);
      archiveRejects++;
      return false;
    }
    // Nothing can revise the certificate while this existing cache monitor is held.
    removeArchived(owner);
    while (!cpu.isEmpty() && (cpu.size() >= MAX_ENTRIES || cpuBytes + red.length > CPU_LIMIT))
      evictCpu();
    if (cpuBytes + red.length > CPU_LIMIT) {
      archiveRejects++;
      return false;
    }
    Source source = null;
    Resident found = peek(resident, owner);
    if (found != null && found.source().version() == old.version()) {
      Pixels pixels = found.source().pixels();
      if (pixels.glId() == old.glId()
          && pixels.width() == old.width()
          && pixels.height() == old.height()
          && Arrays.equals(pixels.red, red)) {
        source = found.source();
        archiveHits++;
      }
    }
    if (source == null)
      source =
          new Source(old.version(), new Pixels(owner, old.glId(), old.width(), old.height(), red));
    cpu.put(owner, source);
    cpuBytes += red.length;
    archiveRestores++;
    return true;
  }

  private static boolean typedAccounting() {
    return typedEnabled() || !pins.isEmpty() || typedRetiredBytes != 0;
  }

  private static void detachResident(TextureID owner, Source source) {
    if (!typedAccounting()) return;
    var found = resident.get(owner);
    if (found != null && found.source() == source && source.pixels.red.length != 0) {
      Pixels p = source.pixels();
      // Legacy GPU storage remains owned; only an uncached byte payload is detached.
      var metadata =
          new Source(
              source.version(), new Pixels(owner, p.glId(), p.width(), p.height(), new byte[0]));
      resident.put(owner, new Resident(metadata, found.device(), found.ref(), found.bytes()));
    }
  }

  private static void detachUncachedResidents() {
    if (!typedAccounting()) return;
    for (var entry : new ArrayList<>(resident.entrySet()))
      if (peek(cpu, entry.getKey()) != entry.getValue().source())
        detachResident(entry.getKey(), entry.getValue().source());
  }

  private static void retire(TextureID owner, Source source) {
    if (source == null) return;
    detachResident(owner, source);
    if (pins.containsKey(source) && retired.add(source))
      typedRetiredBytes += source.pixels.red.length;
  }

  private static Source removeCpu(TextureID owner) {
    Source source = cpu.remove(owner);
    if (source != null) {
      cpuBytes -= source.pixels.red.length;
      retire(owner, source);
    }
    return source;
  }

  private static boolean evictCpu() {
    if (cpu.isEmpty()) return false;
    var iterator = cpu.entrySet().iterator();
    var entry = iterator.next();
    TextureID owner = entry.getKey();
    Source source = entry.getValue();
    archiveVictim(owner, source);
    iterator.remove();
    cpuBytes -= source.pixels.red.length;
    retire(owner, source);
    return true;
  }

  private static Generation invalidate(TextureID owner) {
    Generation old = generations.remove(owner);
    if (old != null) old.valid = false;
    return old;
  }

  private static void invalidateAll() {
    for (Generation old : generations.values()) old.valid = false;
    generations.clear();
  }

  private static Generation publish(TextureID owner, Source source) {
    Generation old = generations.get(owner);
    Pixels pixels = source.pixels();
    if (old != null
        && old.valid
        && old.version() == source.version()
        && old.glId() == pixels.glId()
        && old.w() == pixels.width()
        && old.h() == pixels.height()) return old;
    invalidate(owner);
    // Prune before publication so the new source can never evict itself.
    // Live leases/assets are metadata pins, independent of CPU retention.
    while (generations.size() >= MAX_GENERATIONS) {
      TextureID victim = null;
      Generation oldest = null;
      for (var entry : generations.entrySet())
        if (entry.getValue().references == 0
            && (oldest == null || entry.getValue().version() < oldest.version())) {
          victim = entry.getKey();
          oldest = entry.getValue();
        }
      if (oldest == null) return null;
      invalidate(victim);
    }
    Generation current =
        new Generation(source.version(), pixels.glId(), pixels.width(), pixels.height());
    generations.put(owner, current);
    return current;
  }

  private static void pin(Generation generation) {
    generation.references++;
    generationPins++;
  }

  private static void unpin(Generation generation) {
    if (generation.references < 1 || generationPins < 1)
      throw new IllegalStateException("Typed R8 metadata pin underflow");
    generation.references--;
    generationPins--;
  }

  private static boolean currentMetadata(TextureID owner, Generation g, int glId, int w, int h) {
    return owner != null
        && g != null
        && g.valid
        && g.glId() == glId
        && g.w() == w
        && g.h() == h
        && glId > 0
        && owner.getID() == glId
        && owner.isReady()
        && integer(owner, "widthHw") == w
        && integer(owner, "heightHw") == h;
  }

  /**
   * Pure immutable generation identity. Gate changes and CPU eviction do not retire a GPU
   * generation.
   */
  static synchronized boolean currentR8(TextureID owner, long version, int glId, int w, int h) {
    Generation g = generations.get(owner);
    return g != null && g.version() == version && currentMetadata(owner, g, glId, w, h);
  }

  private static boolean shapeMatches(TextureID owner, NativeModelTexture shape, Generation g) {
    return shape != null
        && !shape.array()
        && shape.layers() == 1
        && shape.levels() == 1
        && currentMetadata(owner, g, shape.id(), shape.width(), shape.height());
  }

  /**
   * Read-only preflight may observe an existing original CPU source without publishing metadata.
   */
  private static Generation availableGeneration(TextureID owner) {
    Generation g = generations.get(owner);
    if (g != null) return g;
    Source source = peek(cpu, owner);
    return source == null
        ? null
        : new Generation(
            source.version(), source.pixels.glId(), source.pixels.width(), source.pixels.height());
  }

  /** A live typed bank image pins only generation metadata, never source bytes. */
  static final class R8Metadata implements AutoCloseable {
    private Generation generation;

    private R8Metadata(Generation generation) {
      this.generation = generation;
    }

    public void close() {
      synchronized (WorldSpriteDepth.class) {
        if (generation == null) return;
        unpin(generation);
        generation = null;
      }
    }
  }

  static synchronized R8Metadata pinR8(TextureID owner, long version, int glId, int w, int h) {
    Generation generation = generations.get(owner);
    if (generation == null
        || generation.version() != version
        || !currentMetadata(owner, generation, glId, w, h)) return null;
    pin(generation);
    return new R8Metadata(generation);
  }

  static final class R8Lease implements AutoCloseable {
    private TextureID owner;
    private Source source;
    private final Generation generation;

    private R8Lease(TextureID owner, Source source, Generation generation) {
      this.owner = owner;
      this.source = source;
      this.generation = generation;
    }

    long version() {
      synchronized (WorldSpriteDepth.class) {
        if (source == null) throw new IllegalStateException("Typed R8 lease closed");
        return generation.version();
      }
    }

    int bytes() {
      synchronized (WorldSpriteDepth.class) {
        if (source == null) throw new IllegalStateException("Typed R8 lease closed");
        return source.pixels.red.length;
      }
    }

    int glId() {
      return generation.glId();
    }

    int width() {
      return generation.w();
    }

    int height() {
      return generation.h();
    }

    void copyTo(ByteBuffer target) {
      synchronized (WorldSpriteDepth.class) {
        if (source == null
            || !currentR8(
                owner, generation.version(), generation.glId(), generation.w(), generation.h()))
          throw new IllegalArgumentException("Typed R8 lease revised/closed");
        if (target == null || target.isReadOnly() || target.remaining() < source.pixels.red.length)
          throw new IllegalArgumentException("Typed R8 target bytes");
        target.put(source.pixels.red);
      }
    }

    public void close() {
      synchronized (WorldSpriteDepth.class) {
        if (source == null) return;
        Source old = source;
        source = null;
        owner = null;
        Integer count = pins.get(old);
        if (count == null || count < 1) throw new IllegalStateException("Typed R8 lease underflow");
        if (count == 1) {
          pins.remove(old);
          if (retired.remove(old)) typedRetiredBytes -= old.pixels.red.length;
        } else pins.put(old, count - 1);
        unpin(generation);
      }
    }
  }

  static synchronized R8Lease acquireR8(TextureID owner, NativeModelTexture shape) {
    if (!typedEnabled()) return null;
    detachUncachedResidents();
    Source source = peek(cpu, owner);
    Generation g = availableGeneration(owner);
    if (source == null
        || g == null
        || source.version() != g.version()
        || !shapeMatches(owner, shape, g)) return null;
    // A retained original upload may predate this optional mode. Promote only
    // validated metadata at actual lease acquisition, never in a pure ready check.
    g = publish(owner, source);
    if (g == null) return null;
    cpu.get(owner);
    pins.merge(source, 1, Integer::sum);
    pin(g);
    typedLeases++;
    typedPeakCpuBytes = Math.max(typedPeakCpuBytes, cpuBytes + typedRetiredBytes);
    return new R8Lease(owner, source, g);
  }

  static int integer(Object o, String name) {
    return ((Number) ItemCpuAssets.field(o, name)).intValue();
  }

  static int count(int w, int h) {
    long n = (long) w * h;
    if (w < 1 || h < 1 || (w & (w - 1)) != 0 || (h & (h - 1)) != 0 || n > MAX_PIXELS)
      throw new IllegalArgumentException("Sprite R8 dimensions");
    return (int) n;
  }

  static Pixels snapshot(TextureID owner, int w, int h, ByteBuffer input, Unpack unpack) {
    int n = count(w, h);
    if (owner == null
        || owner.getID() <= 0
        || integer(owner, "widthHw") != w
        || integer(owner, "heightHw") != h)
      throw new IllegalArgumentException("Sprite R8 upload owner/dimensions");
    if (unpack == null
        || (unpack.alignment() != 1
            && unpack.alignment() != 2
            && unpack.alignment() != 4
            && unpack.alignment() != 8)
        || w % unpack.alignment() != 0
        || unpack.rowLength() != 0 && unpack.rowLength() != w
        || unpack.skipPixels() != 0
        || unpack.skipRows() != 0
        || unpack.imageHeight() != 0
        || unpack.skipImages() != 0
        || unpack.swapBytes()
        || unpack.lsbFirst()
        || unpack.buffer() != 0) throw new IllegalArgumentException("Sprite R8 unpack contract");
    if (input == null || input.remaining() != n)
      throw new IllegalArgumentException("Sprite R8 complete upload bytes");
    byte[] bytes = new byte[n];
    input.duplicate().get(bytes);
    return new Pixels(owner, owner.getID(), w, h, bytes);
  }

  static byte[] expand(byte[] red, int w, int h) {
    int n = count(w, h);
    if (red == null || red.length != n)
      throw new IllegalArgumentException("Sprite R8 complete source bytes");
    byte[] rgba = new byte[n * 4];
    for (int i = 0; i < n; i++) {
      rgba[i * 4] = red[i];
      rgba[i * 4 + 3] = (byte) 255;
    }
    return rgba;
  }

  static synchronized void store(Pixels pixels) {
    if (pixels == null
        || pixels.owner() == null
        || pixels.glId() <= 0
        || pixels.owner().getID() != pixels.glId()
        || pixels.red.length != count(pixels.width(), pixels.height())
        || integer(pixels.owner(), "widthHw") != pixels.width()
        || integer(pixels.owner(), "heightHw") != pixels.height())
      throw new IllegalArgumentException("Sprite R8 revised upload owner");
    detachUncachedResidents();
    removeArchived(pixels.owner());
    removeCpu(pixels.owner());
    invalidate(pixels.owner());
    while (!cpu.isEmpty()
        && (cpu.size() >= MAX_ENTRIES
            || cpuBytes + typedRetiredBytes + pixels.red.length > CPU_LIMIT)) evictCpu();
    if (cpuBytes + typedRetiredBytes + pixels.red.length > CPU_LIMIT) {
      typedCaptureRejects++;
      reject("Sprite R8 pinned CPU retention budget");
      return;
    }
    // Capture is unchanged in both modes. Certification is only published
    // when an actual typed consumer acquires this retained original source.
    Source source = new Source(++sequence, pixels);
    cpu.put(pixels.owner(), source);
    cpuBytes += pixels.red.length;
    captures++;
    maxCaptureBytes = Math.max(maxCaptureBytes, pixels.red.length);
    typedPeakCpuBytes = Math.max(typedPeakCpuBytes, cpuBytes + typedRetiredBytes);
  }

  static <V> V peek(Map<TextureID, V> map, TextureID id) {
    for (var e : map.entrySet()) if (e.getKey() == id) return e.getValue();
    return null;
  }

  public static synchronized boolean known(TextureID id) {
    var s = peek(cpu, id);
    return s != null
        && id.getID() == s.pixels.glId()
        && integer(id, "widthHw") == s.pixels.width()
        && integer(id, "heightHw") == s.pixels.height();
  }

  public static synchronized void changed(TextureID id) {
    if (recovering != null && recovering.owner == id) recovering.revised = true;
    Source old = removeCpu(id);
    Archived archived = removeArchived(id);
    Generation generation = invalidate(id);
    if (old != null || archived != null || generation != null) invalidations++;
  }

  static synchronized void changedGl(int id) {
    if (id <= 0) return;
    if (recovering != null && recovering.id == id) recovering.revised = true;
    var owners = Collections.newSetFromMap(new IdentityHashMap<TextureID, Boolean>());
    for (var entry : cpu.entrySet())
      if (entry.getValue().pixels.glId() == id) owners.add(entry.getKey());
    for (var entry : generations.entrySet())
      if (entry.getValue().glId() == id) owners.add(entry.getKey());
    for (var entry : archive.entrySet())
      if (entry.getValue().glId() == id) owners.add(entry.getKey());
    for (TextureID owner : owners) changed(owner);
  }

  static synchronized void reject(String reason) {
    rejected++;
    if (reasons.size() < 16 || reasons.containsKey(reason)) reasons.merge(reason, 1L, Long::sum);
    else reasons.merge("other", 1L, Long::sum);
  }

  public static void begin(Object producer) {
    var stack = scopes.get();
    stack.push(
        new Scope(
            producer,
            enabled()
                && stack.size() < 4
                && producer instanceof zombie.tileDepth.TileDepthTexture));
  }

  public static void beginProducer(Object producer) {
    synchronized (WorldSpriteDepth.class) {
      producerCalls++;
    }
    begin(producer);
  }

  public static void end(Object producer) {
    var stack = scopes.get();
    if (stack.isEmpty()) return;
    if (stack.pop().producer != producer) throw new IllegalStateException("Sprite R8 scope order");
    if (stack.isEmpty()) scopes.remove();
  }

  /** Carry the exact producer through RenderThread's immediate or queued task. */
  public static Runnable renderTask(Runnable task) {
    var scope = scopes.get().peek();
    if (task == null || scope == null || !scope.capture) return task;
    synchronized (WorldSpriteDepth.class) {
      producerTasks++;
    }
    Object producer = scope.producer;
    return () -> {
      synchronized (WorldSpriteDepth.class) {
        producerRuns++;
      }
      begin(producer);
      try {
        task.run();
      } finally {
        end(producer);
      }
    };
  }

  /** Called immediately before the real native upload; its bytes are never reconstructed. */
  public static Pixels upload(
      int target,
      int level,
      int internal,
      int w,
      int h,
      int border,
      int format,
      int type,
      ByteBuffer bytes) {
    if (target != GL_TEXTURE_2D || level != 0) return null;
    // Invalidate a known source for any replacement, even outside the selected producer.
    synchronized (WorldSpriteDepth.class) {
      if (recovering != null || !cpu.isEmpty() || !generations.isEmpty() || !archive.isEmpty())
        changedGl(glGetInteger(GL_TEXTURE_BINDING_2D));
    }
    var scope = scopes.get().peek();
    if (scope == null || !scope.capture || !enabled()) return null;
    if (internal != GL_RED && internal != GL_R8 || format != GL_RED || type != GL_UNSIGNED_BYTE)
      return null;
    synchronized (WorldSpriteDepth.class) {
      nativeUploads++;
    }
    try {
      var texture = (zombie.core.textures.Texture) ItemCpuAssets.field(scope.producer, "texture");
      var owner = texture == null ? null : texture.getTextureId();
      if (owner == null
          || border != 0
          || w != integer(scope.producer, "width")
          || h != integer(scope.producer, "height")
          || glGetInteger(GL_TEXTURE_BINDING_2D) != owner.getID())
        throw new IllegalArgumentException("Sprite R8 native upload identity");
      return snapshot(
          owner,
          w,
          h,
          bytes,
          new Unpack(
              glGetInteger(GL_UNPACK_ALIGNMENT),
              glGetInteger(GL_UNPACK_ROW_LENGTH),
              glGetInteger(GL_UNPACK_SKIP_PIXELS),
              glGetInteger(GL_UNPACK_SKIP_ROWS),
              glGetInteger(GL_UNPACK_IMAGE_HEIGHT),
              glGetInteger(GL_UNPACK_SKIP_IMAGES),
              glGetBoolean(GL_UNPACK_SWAP_BYTES),
              glGetBoolean(GL_UNPACK_LSB_FIRST),
              glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING)));
    } catch (IllegalArgumentException error) {
      reject(error.getMessage());
      return null;
    }
  }

  public static void uploaded(Pixels pixels, Throwable error) {
    if (pixels != null && error == null) store(pixels);
  }

  public static void partial(int target) {
    if (target != GL_TEXTURE_2D) return;
    synchronized (WorldSpriteDepth.class) {
      if (recovering != null || !cpu.isEmpty() || !generations.isEmpty() || !archive.isEmpty())
        changedGl(glGetInteger(GL_TEXTURE_BINDING_2D));
    }
  }

  /** Return null only for the unchanged non-R8 source path. No image pixels are read. */
  static NativeModelTexture shape(int program, String sampler, TextureID owner) {
    return shapeNative(program, sampler, owner, false);
  }

  static NativeModelTexture shapeForConsumer(int program, String sampler, TextureID owner) {
    return shapeNative(program, sampler, owner, true);
  }

  private static NativeModelTexture shapeNative(
      int program, String sampler, TextureID owner, boolean consumer) {
    if (!"DEPTH".equals(sampler))
      throw new IllegalArgumentException("Sprite R8 DEPTH-only sampler");
    int location = glGetUniformLocation(program, sampler);
    if (location < 0) return null;
    int unit = glGetUniformi(program, location), active = glGetInteger(GL_ACTIVE_TEXTURE);
    try {
      if (unit < 0 || unit >= glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS))
        throw new IllegalArgumentException("Sprite R8 sampler unit");
      glActiveTexture(GL_TEXTURE0 + unit);
      int id = glGetInteger(GL_TEXTURE_BINDING_2D);
      if (id <= 0) return null;
      int internal = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT);
      if (internal != GL_RED && internal != GL_R8) return null;
      if (owner == null || owner.getID() != id)
        throw new IllegalArgumentException("Sprite R8 sampler identity");
      int w = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH),
          h = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT);
      count(w, h);
      if (glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_RED_SIZE) != 8
          || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_GREEN_SIZE) != 0
          || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_BLUE_SIZE) != 0
          || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_ALPHA_SIZE) != 0
          || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_COMPRESSED) != 0
          || glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_BORDER) != 0)
        throw new IllegalArgumentException("Sprite R8 storage contract");
      int min = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER),
          mag = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER),
          wrap = glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S);
      if (min != GL_NEAREST && min != GL_LINEAR
          || mag != GL_NEAREST && mag != GL_LINEAR
          || wrap != GL_REPEAT && wrap != GL_CLAMP_TO_EDGE
          || wrap != glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T))
        throw new IllegalArgumentException("Sprite R8 filtering/mips");
      float minLod = glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_MIN_LOD),
          maxLod = glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_MAX_LOD);
      if (!Float.isFinite(minLod)
          || !Float.isFinite(maxLod)
          || glGetInteger(GL_SAMPLER_BINDING) != 0
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_BASE_LEVEL) != 0
          || glGetTexParameterf(GL_TEXTURE_2D, GL_TEXTURE_LOD_BIAS) != 0
          || minLod > 0
          || maxLod < 0
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_COMPARE_MODE) != GL_NONE
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_R) != GL_RED
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_G) != GL_GREEN
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_B) != GL_BLUE
          || glGetTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_SWIZZLE_A) != GL_ALPHA)
        throw new IllegalArgumentException("Sprite R8 sampler/LOD/swizzle");
      if (org.lwjgl.opengl.GL.getCapabilities().GL_EXT_texture_filter_anisotropic
          && glGetTexParameterf(
                  GL_TEXTURE_2D,
                  org.lwjgl.opengl.EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT)
              > 1) throw new IllegalArgumentException("Sprite R8 anisotropic sampler");
      var result =
          new NativeModelTexture(
              id, w, h, 1, min == GL_LINEAR, mag == GL_LINEAR, false, wrap == GL_REPEAT, 1, false);
      if (typedEnabled()) {
        if (maxLod <= 0)
          throw new IllegalArgumentException("Typed R8 positive maximum LOD required");
        if (consumer && alphaRecoveryEnabled()) recoverAlphaSource(owner, result);
        synchronized (WorldSpriteDepth.class) {
          if (!shapeMatches(owner, result, availableGeneration(owner)))
            throw new IllegalArgumentException("Sprite R8 source absent/revised");
        }
      } else {
        if (consumer) restore(owner, result);
        source(owner, result);
      }
      return result;
    } finally {
      glActiveTexture(active);
    }
  }

  static boolean alphaRecoveryEnabled() {
    return FullFrameMode.requested()
        && enabled()
        && typedEnabled()
        && !"false".equalsIgnoreCase(System.getProperty("pz.vulkan.alphaR8Recovery"));
  }

  private static boolean retainedAlphaSource(TextureID owner, NativeModelTexture shape) {
    synchronized (WorldSpriteDepth.class) {
      Source source = peek(cpu, owner);
      if (source != null
          && shapeMatches(owner, shape, availableGeneration(owner))
          && source.version() == availableGeneration(owner).version()) return true;
      // A live GPU generation owns metadata independently of CPU retention.
      return readyImage(owner, shape) != null;
    }
  }

  /**
   * Actual consumer admission only. Pure shape/readiness calls never enter. This imports a source
   * asset, never a world framebuffer or completed frame.
   */
  private static void recoverAlphaSource(TextureID owner, NativeModelTexture shape) {
    if (retainedAlphaSource(owner, shape)) return;
    int size = count(shape.width(), shape.height());
    if (owner == null
        || !owner.isReady()
        || owner.getID() != shape.id()
        || integer(owner, "widthHw") != shape.width()
        || integer(owner, "heightHw") != shape.height())
      throw new IllegalArgumentException("Alpha R8 recovery owner revised/unready");
    ActorBatchSession.boundary("alpha cold R8 source read");
    if (ActorBatchSession.busy || OwnedWorldSession.busy)
      throw new IllegalArgumentException("Alpha R8 recovery while world busy");
    if (retainedAlphaSource(owner, shape)) return;
    int priorError = glGetError();
    if (priorError != GL_NO_ERROR) {
      alphaRecoveryPriorErrors++;
      throw new IllegalArgumentException("Alpha R8 recovery refused prior GL error " + priorError);
    }
    Recovery attempt;
    synchronized (WorldSpriteDepth.class) {
      if (recovering != null)
        throw new IllegalArgumentException("Alpha R8 recovery already active");
      long frame = WorldPresenter.frameRevision();
      if (alphaRecoveryFrame != frame) {
        alphaRecoveryFrame = frame;
        alphaRecoveryUsed = 0;
      }
      if (size > ALPHA_RECOVERY_FRAME_BYTES - alphaRecoveryUsed) {
        alphaRecoveryBudgetSkips++;
        throw new IllegalArgumentException("Alpha R8 recovery frame budget");
      }
      alphaRecoveryUsed += size;
      recovering = attempt = new Recovery(owner, shape.id());
    }
    ByteBuffer bytes = null;
    int pbo = glGetInteger(GL_PIXEL_PACK_BUFFER_BINDING),
        alignment = glGetInteger(GL_PACK_ALIGNMENT),
        row = glGetInteger(GL_PACK_ROW_LENGTH),
        skipX = glGetInteger(GL_PACK_SKIP_PIXELS),
        skipY = glGetInteger(GL_PACK_SKIP_ROWS),
        imageHeight = glGetInteger(GL_PACK_IMAGE_HEIGHT),
        skipImages = glGetInteger(GL_PACK_SKIP_IMAGES);
    boolean swap = glGetBoolean(GL_PACK_SWAP_BYTES), lsb = glGetBoolean(GL_PACK_LSB_FIRST);
    try {
      if (!nativeRecoveryStorage(owner, shape))
        throw new IllegalArgumentException("Alpha R8 recovery storage revised before read");
      bytes = org.lwjgl.system.MemoryUtil.memAlloc(size);
      glBindBuffer(GL_PIXEL_PACK_BUFFER, 0);
      glPixelStorei(GL_PACK_ALIGNMENT, 1);
      glPixelStorei(GL_PACK_ROW_LENGTH, 0);
      glPixelStorei(GL_PACK_SKIP_PIXELS, 0);
      glPixelStorei(GL_PACK_SKIP_ROWS, 0);
      glPixelStorei(GL_PACK_IMAGE_HEIGHT, 0);
      glPixelStorei(GL_PACK_SKIP_IMAGES, 0);
      glPixelStorei(GL_PACK_SWAP_BYTES, GL_FALSE);
      glPixelStorei(GL_PACK_LSB_FIRST, GL_FALSE);
      glGetTexImage(GL_TEXTURE_2D, 0, GL_RED, GL_UNSIGNED_BYTE, bytes);
      int readError = glGetError();
      if (readError != GL_NO_ERROR)
        throw new IllegalArgumentException("Alpha R8 source read GL error " + readError);
      if (!nativeRecoveryStorage(owner, shape))
        throw new IllegalArgumentException("Alpha R8 recovery storage revised after read");
      byte[] red = new byte[size];
      bytes.get(red);
      synchronized (WorldSpriteDepth.class) {
        if (recovering != attempt
            || attempt.revised
            || !owner.isReady()
            || owner.getID() != shape.id()
            || integer(owner, "widthHw") != shape.width()
            || integer(owner, "heightHw") != shape.height())
          throw new IllegalArgumentException("Alpha R8 recovery source revised during read");
        store(new Pixels(owner, shape.id(), shape.width(), shape.height(), red));
        Source stored = peek(cpu, owner);
        if (stored == null || stored.pixels.glId() != shape.id())
          throw new IllegalArgumentException("Alpha R8 recovery source retention budget");
        alphaRecovered++;
        alphaRecoveryBytes += size;
      }
    } catch (Throwable error) {
      alphaRecoveryFailures++;
      throw error;
    } finally {
      try {
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo);
        glPixelStorei(GL_PACK_ALIGNMENT, alignment);
        glPixelStorei(GL_PACK_ROW_LENGTH, row);
        glPixelStorei(GL_PACK_SKIP_PIXELS, skipX);
        glPixelStorei(GL_PACK_SKIP_ROWS, skipY);
        glPixelStorei(GL_PACK_IMAGE_HEIGHT, imageHeight);
        glPixelStorei(GL_PACK_SKIP_IMAGES, skipImages);
        glPixelStorei(GL_PACK_SWAP_BYTES, swap ? GL_TRUE : GL_FALSE);
        glPixelStorei(GL_PACK_LSB_FIRST, lsb ? GL_TRUE : GL_FALSE);
      } finally {
        if (bytes != null) org.lwjgl.system.MemoryUtil.memFree(bytes);
        synchronized (WorldSpriteDepth.class) {
          if (recovering == attempt) recovering = null;
        }
      }
    }
  }

  private static boolean nativeRecoveryStorage(TextureID owner, NativeModelTexture shape) {
    int internal = glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_INTERNAL_FORMAT);
    return owner.isReady()
        && owner.getID() == shape.id()
        && glGetInteger(GL_TEXTURE_BINDING_2D) == shape.id()
        && integer(owner, "widthHw") == shape.width()
        && integer(owner, "heightHw") == shape.height()
        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_WIDTH) == shape.width()
        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_HEIGHT) == shape.height()
        && (internal == GL_R8 || internal == GL_RED)
        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_RED_SIZE) == 8
        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_GREEN_SIZE) == 0
        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_BLUE_SIZE) == 0
        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_ALPHA_SIZE) == 0
        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_COMPRESSED) == 0
        && glGetTexLevelParameteri(GL_TEXTURE_2D, 0, GL_TEXTURE_BORDER) == 0;
  }

  static synchronized Source source(TextureID owner, NativeModelTexture shape) {
    var source = peek(cpu, owner);
    if (source == null
        || shape == null
        || shape.array()
        || shape.layers() != 1
        || shape.levels() != 1
        || owner.getID() != shape.id()
        || source.pixels.glId() != shape.id()
        || source.pixels.width() != shape.width()
        || source.pixels.height() != shape.height()
        || integer(owner, "widthHw") != shape.width()
        || integer(owner, "heightHw") != shape.height())
      throw new IllegalArgumentException("Sprite R8 source absent/revised");
    return source;
  }

  static ActorSceneImage image(TextureID owner, NativeModelTexture shape) {
    if (typedEnabled()) return typedImage(owner, shape);
    Source source = source(owner, shape);
    LiveActorMaterials.start();
    var device = LiveActorMaterials.gpu;
    var found = resident.get(owner);
    if (found != null && found.device() != device)
      throw new IllegalArgumentException("Foreign sprite R8 owner");
    if (found == null || found.source() != source) {
      ActorBatchSession.boundary("sprite R8 source revision");
      var changes = new ArrayList<Change>();
      var ref =
          new Ref(Kind.TEXTURE, "world-sprite-r8-" + source.version(), ++gpuAllocationSequence);
      var victims = new ArrayList<Map.Entry<TextureID, Resident>>();
      long retained = gpuBytes;
      int entries = resident.size();
      if (found != null) {
        victims.add(Map.entry(owner, found));
        retained -= found.bytes();
        entries--;
        // A same-content replacement is one newer Texture change. The
        // foundation transaction retires its previous resource; Delete
        // plus Texture of the same key would be a duplicate change.
        if (!found.ref().key().equals(ref.key())) changes.add(new Delete(found.ref()));
      }
      int bytes = source.pixels.red.length * 4;
      for (var entry : resident.entrySet()) {
        if (entries < MAX_RESIDENT && retained + bytes <= GPU_LIMIT) break;
        if (entry.getKey() == owner) continue;
        var old = entry.getValue();
        if (old.device() != device) throw new IllegalArgumentException("Foreign sprite R8 cache");
        victims.add(Map.entry(entry.getKey(), old));
        changes.add(new Delete(old.ref()));
        retained -= old.bytes();
        entries--;
      }
      changes.add(
          new FoundationFrame.Texture(
              ref,
              shape.width(),
              shape.height(),
              shape.magLinear(),
              shape.repeat(),
              List.of(expand(source.pixels.red, shape.width(), shape.height()))));
      var ticket = LiveActorMaterials.queue.submit(new FoundationFrame(changes, List.of()));
      if (ticket == null) throw new IllegalArgumentException("Sprite R8 upload queue full");
      device.pump();
      device.awaitIdle();
      if (ticket.status != FoundationQueue.Status.COMPLETE)
        throw new IllegalStateException("Sprite R8 upload failed: " + ticket.error);
      for (var victim : victims) resident.remove(victim.getKey());
      gpuBytes = retained;
      found = new Resident(source, device, ref, bytes);
      resident.put(owner, found);
      gpuBytes += bytes;
      uploads++;
    } else hits++;
    var sampled = (FoundationResources.Sampled) device.resources.get(found.ref().key());
    if (sampled == null) throw new IllegalArgumentException("Retired sprite R8 source");
    return new ActorSceneImage(
        sampled, shape.magLinear(), shape.repeat(), shape.minLinear(), false, 1);
  }

  private static ChunkRaster typedRaster() {
    var raster = WorldAtlas.raster();
    var gpu = LiveActorMaterials.gpu;
    if (raster == null || gpu == null) return null;
    if (gpu.device == null
        || gpu.queue == null
        || raster.context.device.address() != gpu.device.address()
        || raster.context.queue.address() != gpu.queue.address()
        || raster.context.family != gpu.family)
      throw new IllegalArgumentException("Foreign typed R8 owner");
    return raster;
  }

  private static ActorSceneImage typedImage(TextureID owner, NativeModelTexture shape) {
    OwnedChunks.pumpDeferred();
    synchronized (WorldSpriteDepth.class) {
      if (!shapeMatches(owner, shape, availableGeneration(owner)))
        throw new IllegalArgumentException("Sprite R8 source absent/revised");
    }
    LiveActorMaterials.start();
    var raster = typedRaster();
    if (raster == null) throw new IllegalArgumentException("Typed R8 source bank unavailable");
    var asset = raster.assets.readyR8(owner, shape);
    if (asset != null) {
      asset.lastUse = ++raster.assets.clock;
      raster.assets.r8Hits++;
      return new ActorSceneImage(asset, shape);
    }
    ActorBatchSession.boundary("typed R8 source admission");
    if (ActorBatchSession.busy || OwnedWorldSession.busy)
      throw new IllegalArgumentException("Typed R8 source while world busy");
    asset = raster.assets.requestR8(owner, shape);
    if (asset == null) throw new IllegalArgumentException("Typed R8 source pending");
    return new ActorSceneImage(asset, shape);
  }

  /** Current immutable R8 view after all admissions; metadata only, no LRU touch. */
  static synchronized ActorSceneImage readyImage(TextureID owner, NativeModelTexture shape) {
    if (typedEnabled()) {
      if (!shapeMatches(owner, shape, generations.get(owner))) return null;
      var raster = typedRaster();
      if (raster == null) return null;
      var asset = raster.assets.readyR8(owner, shape);
      return asset == null ? null : new ActorSceneImage(asset, shape);
    }
    Source source;
    try {
      source = source(owner, shape);
    } catch (IllegalArgumentException e) {
      return null;
    }
    var found = peek(resident, owner);
    var device = LiveActorMaterials.gpu;
    if (found == null || device == null || found.device() != device || found.source() != source)
      return null;
    var sampled = device.resources.get(found.ref().key());
    if (!(sampled instanceof FoundationResources.Sampled image)
        || image.color == null
        || image.color.view == 0) return null;
    return new ActorSceneImage(
        image, shape.magLinear(), shape.repeat(), shape.minLinear(), false, 1);
  }

  static synchronized void clearCpuForTest() {
    if (!resident.isEmpty() || !pins.isEmpty() || typedRetiredBytes != 0 || generationPins != 0)
      throw new IllegalStateException("Sprite R8 CPU reset with GPU residents/leases");
    cpu.clear();
    cpuBytes = 0;
    archive.clear();
    archiveBytes = 0;
    invalidateAll();
  }

  public static String stats() {
    return "spriteR8Captures="
        + captures
        + " spriteR8Uploads="
        + uploads
        + " spriteR8Hits="
        + hits
        + " spriteR8CpuBytes="
        + cpuBytes
        + " typedR8RetiredCpuBytes="
        + typedRetiredBytes
        + " typedR8PeakCpuBytes="
        + typedPeakCpuBytes
        + " typedR8Leases="
        + typedLeases
        + " typedR8CaptureRejects="
        + typedCaptureRejects
        + " spriteR8GpuBytes="
        + gpuBytes
        + " spriteR8MaxCaptureBytes="
        + maxCaptureBytes
        + " spriteR8Rejected="
        + rejected
        + " spriteR8Invalidations="
        + invalidations
        + " spriteR8ProducerCalls="
        + producerCalls
        + " spriteR8ProducerTasks="
        + producerTasks
        + " spriteR8ProducerRuns="
        + producerRuns
        + " spriteR8NativeUploads="
        + nativeUploads
        + " alphaR8Recovered="
        + alphaRecovered
        + " alphaR8RecoveryBytes="
        + alphaRecoveryBytes
        + " alphaR8RecoveryFailures="
        + alphaRecoveryFailures
        + " alphaR8RecoveryBudgetSkips="
        + alphaRecoveryBudgetSkips
        + " alphaR8RecoveryPriorErrors="
        + alphaRecoveryPriorErrors
        + " r8ArchiveStores="
        + archiveStores
        + " r8ArchiveRestores="
        + archiveRestores
        + " r8ArchiveResidentHits="
        + archiveHits
        + " r8ArchiveBytes="
        + archiveBytes
        + " r8ArchiveEvictions="
        + archiveEvictions
        + " r8ArchiveRejects="
        + archiveRejects
        + " spriteR8Reasons="
        + reasons;
  }

  public static void close() {
    ActorBatchSession.boundary("sprite R8 close");
    if (!resident.isEmpty() && LiveActorMaterials.gpu != null && LiveActorMaterials.queue != null) {
      var changes = new ArrayList<Change>();
      for (var old : resident.values())
        if (old.device() == LiveActorMaterials.gpu) changes.add(new Delete(old.ref()));
      if (!changes.isEmpty()) {
        var ticket = LiveActorMaterials.queue.submit(new FoundationFrame(changes, List.of()));
        if (ticket == null) throw new IllegalStateException("Sprite R8 close queue full");
        LiveActorMaterials.gpu.pump();
        LiveActorMaterials.gpu.awaitIdle();
        if (ticket.status != FoundationQueue.Status.COMPLETE)
          throw new IllegalStateException("Sprite R8 close failed");
      }
    }
    resident.clear();
    gpuBytes = 0;
    synchronized (WorldSpriteDepth.class) {
      for (TextureID id : new ArrayList<>(cpu.keySet())) removeCpu(id);
      archive.clear();
      archiveBytes = 0;
      invalidateAll();
    }
    scopes.remove();
  }
}
