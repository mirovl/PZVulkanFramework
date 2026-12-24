// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.io.*;
import java.lang.ref.WeakReference;
import java.nio.ByteBuffer;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import zombie.GameWindow;
import zombie.asset.AssetPath;
import zombie.asset.FileTask_LoadImageData;
import zombie.asset.FileTask_LoadPackImage;
import zombie.core.textures.*;

/**
 * Original packed or explicitly enabled nonpacked PNG RGBA upload generations. Nonpacked files
 * retain original native-upload bytes; optional restoration accepts only the same native generation
 * and every original upload digest. All ownership/accounting uses WorldSources.class. Neither
 * acquisition nor current-generation checks perform any GL operation.
 */
public final class DirectAssetSources {
  static final long MAX_SOURCE = 32L * 1024 * 1024;
  private static final int MAX_ENTRIES = 256, MAX_NATIVE_IDENTITIES = 4096;
  private static final WeakHashMap<TextureID, Certificate> certificates = new WeakHashMap<>();
  // Metadata only: no image arrays, native ownership or strong TextureID retention.
  private static final LinkedHashMap<Integer, WeakReference<TextureID>> nonpackedIdentities =
      new LinkedHashMap<>();
  private static final LinkedHashMap<TextureID, Snapshot> snapshots =
      new LinkedHashMap<>(64, .75f, true);
  private static final ThreadLocal<ArrayDeque<Scope>> scopes =
      ThreadLocal.withInitial(ArrayDeque::new);
  // Includes complete builder reservations and snapshots retired while leased.
  private static long liveBytes,
      sequence,
      captures,
      rejected,
      evictions,
      invalidations,
      leases,
      peakBytes;
  static long producerCalls,
      nativeUploads,
      commits,
      failedScopes,
      nativeUploadCalls,
      successfulChainCommits;
  static long rehydrateRequests,
      rehydrateQueued,
      rehydrateCommits,
      rehydrateRejected,
      rehydrateBytes,
      rehydrateTempPeak;
  static long nonpackedCaptures, nonpackedLeases;
  static long nonpackedRehydrateRequests,
      nonpackedRehydrateQueued,
      nonpackedRehydrateCommits,
      nonpackedRehydrateRejected,
      nonpackedRehydrateBytes;
  static long nonpackedRehydrateTempCreated,
      nonpackedRehydrateTempDeleted,
      nonpackedRehydrateTempLive,
      nonpackedRehydrateTempPeakBytes,
      nonpackedRehydrateEncodedRejected,
      nonpackedRehydrateTempDeleteFailures;
  private static long workerGeneration;
  private static Rehydrate inFlight;
  private static final ExecutorService rehydrator =
      Executors.newSingleThreadExecutor(
          task -> {
            Thread thread = new Thread(task, "PZ original packed CPU rehydration");
            thread.setDaemon(true);
            return thread;
          });
  private static final Map<String, Long> reasons = new LinkedHashMap<>();

  private DirectAssetSources() {}

  public static boolean enabled() {
    return Boolean.getBoolean("pz.vulkan.directAssetSources");
  }

  public static boolean nonpackedEnabled() {
    return Boolean.getBoolean("pz.vulkan.directNonpackedSources");
  }

  public static boolean anyEnabled() {
    return enabled() || nonpackedEnabled();
  }

  /** Only file-shaped PNG identities, never anonymous/FBO/packed/generated outputs. */
  static boolean nonpackedPath(String path) {
    return path != null
        && !path.isBlank()
        && !path.startsWith("@")
        && path.toLowerCase(Locale.ROOT).endsWith(".png");
  }

  static boolean eligibleNonpackedPath(String path) {
    return nonpackedPath(path);
  }

  private static boolean selected(Certificate certificate) {
    return certificate != null && (certificate.nonpacked ? nonpackedEnabled() : enabled());
  }

  /**
   * Pure native generation provenance; certificates without retained pixels are not ready sources.
   */
  static boolean nonpacked(TextureID id) {
    synchronized (WorldSources.class) {
      Certificate certificate = certificates.get(id);
      return nonpackedEnabled()
          && certificate != null
          && certificate.nonpacked
          && nonpackedPath(certificate.path)
          && peek(id) != null
          && matches(id, peek(id), certificate);
    }
  }

  static boolean availableNonpacked(TextureID id) {
    return nonpacked(id);
  }

  static boolean nonpacked(TextureID id, long epoch) {
    synchronized (WorldSources.class) {
      Certificate certificate = certificates.get(id);
      return nonpackedEnabled()
          && certificate != null
          && certificate.nonpacked
          && certificate.epoch == epoch
          && nonpackedPath(certificate.path)
          && currentLocked(id, certificate, epoch);
    }
  }

  /**
   * Pure original-uploader identity lookup, independent of retained CPU bytes. Not-ready entries
   * stay indexed until the stock asset becomes READY. A miss neither decodes a file nor creates a
   * certificate or source image.
   */
  public static TextureID findNonpacked(int glId) {
    synchronized (WorldSources.class) {
      if (!nonpackedEnabled() || glId <= 0) return null;
      WeakReference<TextureID> reference = nonpackedIdentities.get(glId);
      TextureID id = reference == null ? null : reference.get();
      if (id == null) {
        if (reference != null) nonpackedIdentities.remove(glId);
        return null;
      }
      Certificate certificate = certificates.get(id);
      return certificate != null
              && certificate.nonpacked
              && certificate.glId == glId
              && nonpackedPath(certificate.path)
              && currentLocked(id, certificate, certificate.epoch)
          ? id
          : null;
    }
  }

  /** Called with the shared monitor held, only after a whole native producer succeeds. */
  private static void indexNonpacked(TextureID id, Certificate certificate) {
    nonpackedIdentities.entrySet().removeIf(entry -> entry.getValue().get() == null);
    nonpackedIdentities.remove(certificate.glId);
    while (nonpackedIdentities.size() >= MAX_NATIVE_IDENTITIES) {
      var iterator = nonpackedIdentities.entrySet().iterator();
      iterator.next();
      iterator.remove();
    }
    nonpackedIdentities.put(certificate.glId, new WeakReference<>(id));
  }

  private static void unindexNonpacked(TextureID id, Certificate certificate) {
    WeakReference<TextureID> reference = nonpackedIdentities.get(certificate.glId);
    if (reference != null && reference.get() == id) nonpackedIdentities.remove(certificate.glId);
  }

  /** The packed helper intentionally rejects L0-only sources; do not weaken its ABI. */
  private static WorldMipAtlas.Layout sourceLayout(int w, int h, int levels) {
    if (levels != 1) return WorldMipAtlas.layout(w, h, levels);
    long pixels = (long) w * h;
    if (w < 1 || h < 1 || (w & (w - 1)) != 0 || (h & (h - 1)) != 0 || pixels > 4194304)
      throw new IllegalArgumentException("Nonpacked base shape");
    long bytes = Math.multiplyExact(pixels, 4);
    if (bytes > MAX_SOURCE) throw new IllegalArgumentException("Nonpacked base source budget");
    return new WorldMipAtlas.Layout(w, h, 1, bytes, new long[] {0});
  }

  private static final class Certificate {
    long epoch, revision, retryAfter;
    int glId, w, h, levels, flags;
    String path;
    boolean valid, magLinear, repeat, rehydrateFailed, nonpacked;
    private byte[][] digests;
  }

  private static final class Snapshot {
    final long epoch, revision, bytes;
    final int glId, w, h;
    final String path;
    private final byte[][] levels;
    final boolean rehydrated, nonpacked;
    int pins;
    boolean retired;

    Snapshot(Scope scope) {
      epoch = scope.epoch;
      revision = scope.revision;
      bytes = scope.reserved;
      glId = scope.glId;
      w = scope.w;
      h = scope.h;
      path = scope.path;
      levels = scope.levels;
      rehydrated = scope.rehydrated;
      nonpacked = scope.nonpacked;
    }
  }

  private static final class Scope {
    final TextureID owner;
    ImageData image;
    String path;
    long epoch, revision, reserved;
    int w, h, expected, next, glId, nativeDepth, flags;
    boolean failed, magLinear, repeat, rehydrated, nonpacked;
    byte[][] levels;

    Scope(TextureID owner) {
      this.owner = owner;
    }
  }

  /** An upload token contains no public access to the captured pixels. */
  public static final class Upload {
    private final Scope scope;
    private byte[] bytes;
    private final int level;

    private Upload(Scope scope, int level) {
      this.scope = scope;
      this.level = level;
    }
  }

  private static final class Rehydrate {
    final TextureID owner;
    final Certificate certificate;
    final long epoch, revision, generation;
    final int glId, w, h, levels, flags;
    final String path;
    final byte[][] digests;
    long reservation;

    Rehydrate(TextureID owner, Certificate certificate) {
      this.owner = owner;
      this.certificate = certificate;
      epoch = certificate.epoch;
      revision = certificate.revision;
      generation = workerGeneration;
      glId = certificate.glId;
      w = certificate.w;
      h = certificate.h;
      levels = certificate.levels;
      flags = certificate.flags;
      path = certificate.path;
      digests = Arrays.stream(certificate.digests).map(byte[]::clone).toArray(byte[][]::new);
    }
  }

  /** Stable encoded snapshot copy; fixed scratch, bounded before any decoder runs. */
  static long copyNonpackedEncoded(InputStream input, OutputStream output) throws IOException {
    if (input == null || output == null)
      throw new IllegalArgumentException("nonpacked rehydrate encoded streams");
    byte[] scratch = new byte[8192];
    long bytes = 0;
    for (int count; (count = input.read(scratch)) != -1; ) {
      if (count == 0) continue;
      if (bytes > MAX_SOURCE - count)
        throw new IOException("nonpacked rehydrate encoded snapshot budget");
      output.write(scratch, 0, count);
      bytes += count;
    }
    return bytes;
  }

  /** Pure streamed PNG preflight: fixed scratch storage, no decoder/native allocation or GL. */
  record PngShape(int width, int height, int widthHw, int heightHw, int levels, long bytes) {}

  static PngShape preflight(InputStream stream) throws IOException {
    return preflight(stream, false);
  }

  static PngShape preflight(InputStream stream, boolean nonpacked) throws IOException {
    DataInputStream input = new DataInputStream(stream);
    byte[] signature = new byte[8];
    input.readFully(signature);
    if (!Arrays.equals(signature, new byte[] {(byte) 137, 80, 78, 71, 13, 10, 26, 10}))
      throw new IOException("packed rehydrate PNG signature");
    long consumed = 8;
    PngShape shape = null;
    boolean data = false;
    byte[] scratch = new byte[8192];
    while (true) {
      long length = Integer.toUnsignedLong(input.readInt());
      int type = input.readInt();
      consumed = Math.addExact(consumed, Math.addExact(length, 12));
      if (length > MAX_SOURCE || consumed > MAX_SOURCE)
        throw new IOException("packed rehydrate encoded budget");
      if (shape == null) {
        if (type != 0x49484452 || length != 13)
          throw new IOException("packed rehydrate IHDR order");
        int w = input.readInt(), h = input.readInt();
        int depth = input.readUnsignedByte(), color = input.readUnsignedByte();
        int compression = input.readUnsignedByte(),
            filter = input.readUnsignedByte(),
            interlace = input.readUnsignedByte();
        // The stock decoder expands nonpacked 8-bit grayscale to RGBA.
        // The worker still compares those bytes with the native upload digest.
        boolean supportedColor = color == 2 || color == 6 || nonpacked && color == 0;
        if (w < 1
            || h < 1
            || w > 8192
            || h > 8192
            || depth != 8
            || !supportedColor
            || compression != 0
            || filter != 0
            || interlace > 1) throw new IOException("packed rehydrate PNG shape/type");
        int hw = Integer.highestOneBit(w - 1) << 1, hh = Integer.highestOneBit(h - 1) << 1;
        if (w == 1) hw = 1;
        if (h == 1) hh = 1;
        int count = 32 - Integer.numberOfLeadingZeros(Math.max(hw, hh));
        WorldMipAtlas.Layout layout;
        try {
          layout = WorldMipAtlas.layout(hw, hh, count);
        } catch (IllegalArgumentException error) {
          throw new IOException("packed rehydrate native source budget", error);
        }
        if (layout.bytes() > MAX_SOURCE)
          throw new IOException("packed rehydrate native source budget");
        shape = new PngShape(w, h, hw, hh, count, layout.bytes());
      } else {
        if (type == 0x6163544c || type == 0x6663544c || type == 0x66644154 || type == 0x49484452)
          throw new IOException("packed rehydrate animated/duplicate header");
        if (type == 0x49444154) data = true;
        if (type == 0x49454e44 && (!data || length != 0))
          throw new IOException("packed rehydrate PNG end");
        long remaining = length;
        while (remaining > 0) {
          int n = (int) Math.min(remaining, scratch.length);
          input.readFully(scratch, 0, n);
          remaining -= n;
        }
      }
      input
          .readInt(); // Decoder validates PNG contents; preflight only bounds the native
                      // allocation.
      if (type == 0x49454e44) return shape;
    }
  }

  static byte[] digest(ByteBuffer bytes) {
    try {
      MessageDigest hash = MessageDigest.getInstance("SHA-256");
      hash.update(bytes.duplicate());
      return hash.digest();
    } catch (NoSuchAlgorithmException error) {
      throw new IllegalStateException("SHA-256 unavailable", error);
    }
  }

  static boolean matchesDigest(ByteBuffer bytes, byte[] expected) {
    return bytes != null
        && expected != null
        && expected.length == 32
        && MessageDigest.isEqual(digest(bytes), expected);
  }

  static long rehydrateNativePeak(PngShape png, WorldMipAtlas.Layout destination) {
    if (png == null || destination == null)
      throw new IllegalArgumentException("packed rehydrate absent shape");
    var original = WorldMipAtlas.layout(png.widthHw(), png.heightHw(), png.levels());
    var target =
        WorldMipAtlas.layout(destination.width(), destination.height(), destination.levels());
    if (png.width() < 1
        || png.height() < 1
        || png.width() > png.widthHw()
        || png.height() > png.heightHw()
        || png.widthHw() > 8192
        || png.heightHw() > 8192
        || png.bytes() != original.bytes()
        || png.levels()
            != 32 - Integer.numberOfLeadingZeros(Math.max(png.widthHw(), png.heightHw()))
        || destination.levels()
            != 32
                - Integer.numberOfLeadingZeros(Math.max(destination.width(), destination.height()))
        || destination.width() > png.widthHw()
        || destination.height() > png.heightHw()
        || destination.bytes() != target.bytes())
      throw new IllegalArgumentException("packed rehydrate source/destination bounds");
    return Math.addExact(
        original.bytes(), Math.multiplyExact((long) destination.width() * destination.height(), 4));
  }

  static long rehydrateReservation(PngShape png, WorldMipAtlas.Layout destination) {
    long nativePeak = rehydrateNativePeak(png, destination);
    long amount = Math.addExact(destination.bytes(), nativePeak);
    if (amount > WorldSources.CPU_LIMIT)
      throw new IllegalArgumentException("packed rehydrate joint temporary budget");
    return amount;
  }

  private static boolean reserveWorker(Rehydrate job, long reservation, long nativePeak) {
    synchronized (WorldSources.class) {
      if (job.reservation != 0
          || inFlight != job
          || reservation < 1
          || reservation > WorldSources.CPU_LIMIT
          || nativePeak < 1
          || nativePeak > reservation)
        throw new IllegalArgumentException("packed rehydrate reservation ticket");
      if (!reserveGeneric(reservation)) {
        job.certificate.retryAfter = System.nanoTime() + 1_000_000_000L;
        rehydrateRejected++;
        return false;
      }
      job.reservation = reservation;
      liveBytes += reservation;
      rehydrateTempPeak = Math.max(rehydrateTempPeak, nativePeak);
      return true;
    }
  }

  private static void releaseWorker(Rehydrate job) {
    synchronized (WorldSources.class) {
      liveBytes -= job.reservation;
      job.reservation = 0;
      if (inFlight == job) inFlight = null;
    }
  }

  private static int integer(Object object, String field) {
    return ((Number) ItemCpuAssets.field(object, field)).intValue();
  }

  private static void reject(String reason) {
    rejected++;
    String key = reason == null ? "capture rejected" : reason;
    if (reasons.size() < 24 || reasons.containsKey(key)) reasons.merge(key, 1L, Long::sum);
    else reasons.merge("other", 1L, Long::sum);
  }

  private static Snapshot peek(TextureID id) {
    for (var entry : snapshots.entrySet()) if (entry.getKey() == id) return entry.getValue();
    return null;
  }

  private static void retire(Snapshot source) {
    if (source.retired) return;
    source.retired = true;
    if (source.pins == 0) liveBytes -= source.bytes;
  }

  private static void remove(TextureID id) {
    Snapshot old = snapshots.remove(id);
    if (old != null) retire(old);
  }

  private static boolean evictOne() {
    var iterator = snapshots.entrySet().iterator();
    while (iterator.hasNext()) {
      Snapshot source = iterator.next().getValue();
      if (source.pins != 0) continue;
      iterator.remove();
      retire(source);
      evictions++;
      return true;
    }
    return false;
  }

  /** Called only with the shared monitor held. Generic CPU entries are the first victims. */
  static boolean reserveGeneric(long need) {
    synchronized (WorldSources.class) {
      if (need < 0 || need > WorldSources.CPU_LIMIT) return false;
      WorldSources.detachUncachedCpu();
      while (WorldSources.cpuBytes + liveBytes + need > WorldSources.CPU_LIMIT) {
        if (WorldSources.evictCpu()) continue;
        if (!evictOne()) return false;
      }
      peakBytes = Math.max(peakBytes, WorldSources.cpuBytes + liveBytes + need);
      return true;
    }
  }

  static long liveBytes() {
    synchronized (WorldSources.class) {
      return liveBytes;
    }
  }

  /** Producer entry does not generate or read an ImageData mip. The stock uploader does that. */
  public static void begin(TextureID id, boolean pixels) {
    var stack = scopes.get();
    Scope scope = new Scope(id);
    stack.push(scope);
    synchronized (WorldSources.class) {
      producerCalls++;
    }
    if (!anyEnabled() || id == null || !pixels) return;
    synchronized (WorldSources.class) {
      changedLocked(id);
      try {
        String path = WorldMipAtlas.path(id);
        ImageData image = id.getImageData();
        int flags =
            id.assetParams == null
                ? (TextureID.useCompressionOption ? 4 : 0)
                : integer(id.assetParams, "flags");
        boolean packed = path != null && path.startsWith("@pack@/");
        boolean nonpacked = nonpackedPath(path);
        if (!(packed && enabled() || nonpacked && nonpackedEnabled())
            || image == null
            || image.data == null
            || image.data.data == null
            || image.data.isDisposed()
            || (flags & (4 | 512)) != 0
            || stack.size() > 4
            || packed && ((flags & 16) != 0 || (flags & 64) == 0)) return;
        boolean mips = (flags & 64) != 0 && (flags & 16) == 0;
        int w = image.getWidthHW(),
            h = image.getHeightHW(),
            count = mips ? 32 - Integer.numberOfLeadingZeros(Math.max(w, h)) : 1;
        if (packed && count < 2) return;
        WorldMipAtlas.Layout layout = sourceLayout(w, h, count);
        if (layout.bytes() > MAX_SOURCE || !reserveGeneric(layout.bytes())) {
          reject("shared CPU retention budget");
          return;
        }
        while (snapshots.size() >= MAX_ENTRIES)
          if (!evictOne()) {
            reject("direct CPU entry budget");
            return;
          }
        scope.image = image;
        scope.path = path;
        scope.w = w;
        scope.h = h;
        scope.expected = count;
        scope.flags = flags;
        scope.nonpacked = nonpacked;
        scope.epoch = certificates.get(id).epoch;
        scope.revision = WorldMipAtlas.revision(id);
        scope.magLinear = (flags & 2) == 0;
        scope.repeat = (flags & 32) == 0;
        scope.levels = new byte[count][];
        scope.reserved = layout.bytes();
        liveBytes += scope.reserved;
        peakBytes = Math.max(peakBytes, liveBytes + WorldSources.cpuBytes);
      } catch (RuntimeException error) {
        scope.failed = true;
        reject(error.getMessage());
      }
    }
  }

  private static Scope scope() {
    return scopes.get().peek();
  }

  private static boolean unpack(int w) {
    int alignment = glGetInteger(GL_UNPACK_ALIGNMENT), row = glGetInteger(GL_UNPACK_ROW_LENGTH);
    return (alignment == 1 || alignment == 2 || alignment == 4 || alignment == 8)
        && ((long) w * 4) % alignment == 0
        && (row == 0 || row == w)
        && glGetInteger(GL_UNPACK_SKIP_PIXELS) == 0
        && glGetInteger(GL_UNPACK_SKIP_ROWS) == 0
        && glGetInteger(GL_UNPACK_IMAGE_HEIGHT) == 0
        && glGetInteger(GL_UNPACK_SKIP_IMAGES) == 0
        && !glGetBoolean(GL_UNPACK_SWAP_BYTES)
        && !glGetBoolean(GL_UNPACK_LSB_FIRST)
        && glGetInteger(GL_PIXEL_UNPACK_BUFFER_BINDING) == 0;
  }

  /** Exact GL11 ByteBuffer overload, immediately before the original native call. */
  public static Upload upload(
      int target,
      int level,
      int internal,
      int w,
      int h,
      int border,
      int format,
      int type,
      ByteBuffer pixels) {
    Scope scope = scope();
    if (scope == null) return null;
    synchronized (WorldSources.class) {
      nativeUploads++;
      nativeUploadCalls++;
    }
    if (scope.reserved == 0) return null;
    Upload token = new Upload(scope, level);
    scope.nativeDepth++;
    synchronized (WorldSources.class) {
      if (scope.failed) return token;
      try {
        int glId = scope.owner.getID();
        if (target != GL_TEXTURE_2D
            || level != scope.next
            || level >= scope.expected
            || border != 0
            || (internal != GL_RGBA && internal != GL_RGBA8)
            || format != GL_RGBA
            || type != GL_UNSIGNED_BYTE
            || w != Math.max(1, scope.w >> level)
            || h != Math.max(1, scope.h >> level)
            || glId <= 0
            || glGetInteger(GL_TEXTURE_BINDING_2D) != glId
            || scope.glId != 0 && scope.glId != glId
            || scope.owner.getImageData() != scope.image
            || !scope.path.equals(WorldMipAtlas.path(scope.owner))
            || WorldMipAtlas.revision(scope.owner) != scope.revision)
          throw new IllegalArgumentException("packed upload identity/format/order");
        MipMapLevel mip =
            level == 0
                ? scope.image.data
                : ((MipMapLevel[]) ItemCpuAssets.field(scope.image, "mipMaps"))[level - 1];
        int size = Math.multiplyExact(Math.multiplyExact(w, h), 4);
        if (mip == null
            || mip.width != w
            || mip.height != h
            || mip.isDisposed()
            || pixels == null
            || !pixels.isDirect()
            || mip.getBuffer() != pixels
            || pixels.position() != 0
            || pixels.remaining() != size
            || !unpack(w)) throw new IllegalArgumentException("packed original bytes/unpack");
        scope.glId = glId;
        token.bytes = new byte[size];
        pixels.duplicate().get(token.bytes);
      } catch (RuntimeException error) {
        scope.failed = true;
        reject(error.getMessage());
      }
    }
    return token;
  }

  public static void uploaded(Upload token, Throwable error) {
    if (token == null) return;
    synchronized (WorldSources.class) {
      Scope scope = token.scope;
      scope.nativeDepth--;
      if (error != null || token.bytes == null || scope.failed || token.level != scope.next) {
        scope.failed = true;
        token.bytes = null;
        return;
      }
      // The game's per-level GL error check still runs after this hook. Only producer success
      // commits.
      scope.levels[scope.next++] = token.bytes;
      token.bytes = null;
    }
  }

  public static void end(TextureID id, Throwable error) {
    var stack = scopes.get();
    if (stack.isEmpty()) return;
    Scope scope = stack.pop();
    try {
      synchronized (WorldSources.class) {
        if (scope.owner != id) {
          scope.failed = true;
          reject("packed producer scope order");
        }
        if (scope.reserved == 0) return;
        Certificate certificate = certificates.get(id);
        boolean success =
            error == null
                && !scope.failed
                && scope.nativeDepth == 0
                && scope.next == scope.expected
                && scope.expected >= (scope.nonpacked ? 1 : 2)
                && id.getID() == scope.glId
                && scope.path.equals(WorldMipAtlas.path(id))
                && WorldMipAtlas.revision(id) == scope.revision
                && certificate != null
                && certificate.epoch == scope.epoch;
        if (!success) {
          liveBytes -= scope.reserved;
          Arrays.fill(scope.levels, null);
          failedScopes++;
          reject("incomplete/revised packed upload");
          return;
        }
        byte[][] digests = new byte[scope.expected][];
        for (int level = 0; level < scope.expected; level++)
          digests[level] = digest(ByteBuffer.wrap(scope.levels[level]));
        Snapshot snapshot = new Snapshot(scope);
        remove(id);
        snapshots.put(id, snapshot);
        certificate.glId = scope.glId;
        certificate.w = scope.w;
        certificate.h = scope.h;
        certificate.levels = scope.expected;
        certificate.path = scope.path;
        certificate.revision = scope.revision;
        certificate.magLinear = scope.magLinear;
        certificate.repeat = scope.repeat;
        certificate.flags = scope.flags;
        certificate.nonpacked = scope.nonpacked;
        certificate.digests = digests;
        certificate.rehydrateFailed = false;
        certificate.retryAfter = 0;
        certificate.valid = true;
        captures++;
        commits++;
        successfulChainCommits++;
        if (scope.nonpacked) {
          // The skipped entry capture must not leave a stale generic revision
          // marker after this exact original native upload has completed.
          WorldSources.changed.remove(id);
          indexNonpacked(id, certificate);
          nonpackedCaptures++;
        }
      }
    } finally {
      if (stack.isEmpty()) scopes.remove();
    }
  }

  private static void changedLocked(TextureID id) {
    if (id == null) return;
    remove(id);
    Certificate certificate = certificates.computeIfAbsent(id, key -> new Certificate());
    unindexNonpacked(id, certificate);
    certificate.epoch = ++sequence;
    certificate.valid = false;
    invalidations++;
    Scope active = scope();
    if (active != null && active.owner == id && active.reserved != 0) active.failed = true;
  }

  public static void changed(TextureID id) {
    synchronized (WorldSources.class) {
      if (!anyEnabled() && !certificates.containsKey(id)) return;
      changedLocked(id);
    }
  }

  private static void changedGlLocked(int glId) {
    if (glId <= 0) return;
    var owners = new ArrayList<TextureID>();
    for (var entry : certificates.entrySet())
      if (entry.getValue().glId == glId) owners.add(entry.getKey());
    for (TextureID owner : owners) changedLocked(owner);
  }

  /**
   * GL11's broad hook can precede its exact hook. The native GL11C delegation must have an exact
   * token.
   */
  public static void imageWrite(int target, boolean core) {
    if (target != GL_TEXTURE_2D) return;
    synchronized (WorldSources.class) {
      if (!anyEnabled() && certificates.isEmpty()) return;
      int glId = glGetInteger(GL_TEXTURE_BINDING_2D);
      Scope active = scope();
      if (active != null && active.reserved != 0 && active.owner.getID() == glId) {
        if (core && active.nativeDepth == 0) {
          active.failed = true;
          changedGlLocked(glId);
        }
        return;
      }
      changedGlLocked(glId);
    }
  }

  public static void subImageWrite(int target) {
    if (target != GL_TEXTURE_2D) return;
    synchronized (WorldSources.class) {
      if (!anyEnabled() && certificates.isEmpty()) return;
      int glId = glGetInteger(GL_TEXTURE_BINDING_2D);
      Scope active = scope();
      if (active != null && active.reserved != 0 && active.owner.getID() == glId)
        active.failed = true;
      changedGlLocked(glId);
    }
  }

  private static boolean currentLocked(TextureID id, Certificate certificate, long epoch) {
    return id != null
        && certificate != null
        && certificate.valid
        && certificate.epoch == epoch
        && id.isReady()
        && id.getID() == certificate.glId
        && certificate.path.equals(WorldMipAtlas.path(id))
        && certificate.revision == WorldMipAtlas.revision(id);
  }

  /** Certificate survives CPU eviction and gate changes. No LRU touch, GL call, wait or polling. */
  public static boolean current(TextureID id, long epoch) {
    synchronized (WorldSources.class) {
      return currentLocked(id, certificates.get(id), epoch);
    }
  }

  /**
   * Invalidation identity only. This does not certify the transport of a new image, acquire pixels,
   * schedule restoration or change source ownership.
   */
  static long currentEpoch(TextureID id) {
    synchronized (WorldSources.class) {
      Certificate certificate = certificates.get(id);
      return certificate != null && currentLocked(id, certificate, certificate.epoch)
          ? certificate.epoch
          : 0;
    }
  }

  /**
   * Exact packed CPU restoration capability, not mere invalidation metadata. Pure: no source bytes,
   * LRU touch, scheduling, GL call or worker polling. A busy worker or temporary retry cooldown
   * does not revoke this capability.
   */
  static boolean restorableBase(TextureID id, ChunkAssets.Stamp stamp) {
    synchronized (WorldSources.class) {
      Certificate certificate = certificates.get(id);
      if (!enabled()
          || stamp == null
          || certificate == null
          || certificate.nonpacked
          || certificate.rehydrateFailed
          || !currentLocked(id, certificate, certificate.epoch)
          || certificate.path == null
          || !certificate.path.startsWith("@pack@/")
          || (certificate.flags & (4 | 16 | 512)) != 0
          || (certificate.flags & 64) == 0
          || stamp.w() != certificate.w
          || stamp.h() != certificate.h
          || stamp.glId() != certificate.glId
          || stamp.revision() != certificate.revision
          || certificate.w < 1
          || certificate.h < 1
          || certificate.levels
              != 32 - Integer.numberOfLeadingZeros(Math.max(certificate.w, certificate.h))
          || certificate.levels < 2
          || certificate.digests == null
          || certificate.digests.length != certificate.levels) return false;
      String relative = certificate.path.substring("@pack@/".length());
      int slash = relative.indexOf('/');
      if (slash <= 0 || slash == relative.length() - 1 || relative.indexOf('/', slash + 1) >= 0)
        return false;
      for (byte[] digest : certificate.digests)
        if (digest == null || digest.length != 32) return false;
      try {
        WorldMipAtlas.layout(certificate.w, certificate.h, certificate.levels);
        return true;
      } catch (IllegalArgumentException invalid) {
        return false;
      }
    }
  }

  /** Original PNG restoration capability only: no pixels, GL, LRU touch or scheduling. */
  static boolean restorableNonpacked(TextureID id, ChunkAssets.Stamp stamp) {
    synchronized (WorldSources.class) {
      Certificate certificate = certificates.get(id);
      return stamp != null
          && restorableNonpackedLocked(id, certificate)
          && stamp.w() == certificate.w
          && stamp.h() == certificate.h
          && stamp.glId() == certificate.glId
          && stamp.revision() == certificate.revision;
    }
  }

  /** Failed original-source restoration is native fallback, never a fresh file guess. */
  static boolean failedNonpacked(TextureID id, ChunkAssets.Stamp stamp) {
    synchronized (WorldSources.class) {
      Certificate certificate = certificates.get(id);
      return NonpackedRehydration.enabled()
          && stamp != null
          && certificate != null
          && certificate.nonpacked
          && certificate.rehydrateFailed
          && nonpackedPath(certificate.path)
          && currentLocked(id, certificate, certificate.epoch)
          && stamp.w() == certificate.w
          && stamp.h() == certificate.h
          && stamp.glId() == certificate.glId
          && stamp.revision() == certificate.revision;
    }
  }

  private static boolean restorableNonpackedLocked(TextureID id, Certificate certificate) {
    if (!NonpackedRehydration.enabled()
        || certificate == null
        || !certificate.nonpacked
        || certificate.rehydrateFailed
        || !nonpackedPath(certificate.path)
        || !currentLocked(id, certificate, certificate.epoch)
        || (certificate.flags & (4 | 512)) != 0
        || certificate.w < 1
        || certificate.h < 1
        || certificate.levels
            != (((certificate.flags & 64) != 0 && (certificate.flags & 16) == 0)
                ? 32 - Integer.numberOfLeadingZeros(Math.max(certificate.w, certificate.h))
                : 1)
        || certificate.digests == null
        || certificate.digests.length != certificate.levels) return false;
    for (byte[] digest : certificate.digests)
      if (digest == null || digest.length != 32) return false;
    try {
      sourceLayout(certificate.w, certificate.h, certificate.levels);
      return Math.max(certificate.w, certificate.h) > 1;
    } catch (IllegalArgumentException invalid) {
      return false;
    }
  }

  /** Nonpacked L0 still reserves the decoder's possible full chain and stock reduction overlap. */
  static long nonpackedRehydrateNativePeak(PngShape png, WorldMipAtlas.Layout destination) {
    if (png == null || destination == null)
      throw new IllegalArgumentException("nonpacked rehydrate absent shape");
    var original = WorldMipAtlas.layout(png.widthHw(), png.heightHw(), png.levels());
    var target = sourceLayout(destination.width(), destination.height(), destination.levels());
    if (png.width() < 1
        || png.height() < 1
        || png.width() > png.widthHw()
        || png.height() > png.heightHw()
        || png.widthHw() > 8192
        || png.heightHw() > 8192
        || png.bytes() != original.bytes()
        || png.levels()
            != 32 - Integer.numberOfLeadingZeros(Math.max(png.widthHw(), png.heightHw()))
        || destination.width() > png.widthHw()
        || destination.height() > png.heightHw()
        || destination.bytes() != target.bytes())
      throw new IllegalArgumentException("nonpacked rehydrate source/destination bounds");
    return Math.addExact(
        original.bytes(), Math.multiplyExact((long) destination.width() * destination.height(), 4));
  }

  static long nonpackedRehydrateReservation(PngShape png, WorldMipAtlas.Layout destination) {
    long amount =
        Math.addExact(destination.bytes(), nonpackedRehydrateNativePeak(png, destination));
    if (amount > WorldSources.CPU_LIMIT)
      throw new IllegalArgumentException("nonpacked rehydrate joint temporary budget");
    return amount;
  }

  /** Current one-job metadata only. Call under the shared lock with acquire for atomic deferral. */
  static boolean pending(TextureID id) {
    synchronized (WorldSources.class) {
      Rehydrate job = inFlight;
      return job != null
          && job.owner == id
          && job.generation == workerGeneration
          && !job.certificate.rehydrateFailed
          && certificates.get(id) == job.certificate
          && currentLocked(id, job.certificate, job.epoch);
    }
  }

  /**
   * A different current source may occupy the single worker. Keep native draws available while the
   * next ordinary request can schedule this certified page.
   */
  static boolean defer(TextureID id) {
    synchronized (WorldSources.class) {
      Certificate certificate = certificates.get(id);
      return inFlight != null
          && certificate != null
          && (certificate.nonpacked
              ? restorableNonpackedLocked(id, certificate)
              : enabled()
                  && !certificate.rehydrateFailed
                  && certificate.digests != null
                  && currentLocked(id, certificate, certificate.epoch));
    }
  }

  private static boolean jobCurrent(Rehydrate job) {
    return (job.certificate.nonpacked
            ? restorableNonpackedLocked(job.owner, job.certificate)
            : enabled())
        && job.generation == workerGeneration
        && certificates.get(job.owner) == job.certificate
        && currentLocked(job.owner, job.certificate, job.epoch);
  }

  private static void schedule(TextureID id, Certificate certificate) {
    if (certificate == null
        || (certificate.nonpacked ? !restorableNonpackedLocked(id, certificate) : !enabled())
        || !currentLocked(id, certificate, certificate.epoch)
        || certificate.digests == null
        || certificate.digests.length != certificate.levels
        || certificate.rehydrateFailed) return;
    rehydrateRequests++;
    if (certificate.nonpacked) nonpackedRehydrateRequests++;
    if (inFlight != null || System.nanoTime() < certificate.retryAfter) return;
    Rehydrate job = new Rehydrate(id, certificate);
    inFlight = job;
    rehydrateQueued++;
    if (certificate.nonpacked) nonpackedRehydrateQueued++;
    try {
      rehydrator.execute(() -> rehydrate(job));
    } catch (RuntimeException error) {
      inFlight = null;
      certificate.retryAfter = System.nanoTime() + 1_000_000_000L;
      rehydrateRejected++;
      if (certificate.nonpacked) nonpackedRehydrateRejected++;
    }
  }

  private static void rehydrate(Rehydrate job) {
    ImageData original = null, reduced = null;
    byte[][] restored = null;
    java.nio.file.Path encoded = null;
    try {
      synchronized (WorldSources.class) {
        if (!jobCurrent(job)) return;
      }
      boolean nonpacked = job.certificate.nonpacked;
      String pack = null, page = null, file = null;
      if (nonpacked) {
        if (!nonpackedPath(job.path))
          throw new IllegalArgumentException("nonpacked rehydrate path identity");
        file = zombie.ZomboidFileSystem.instance.getString(job.path);
        if (file == null || !nonpackedPath(file))
          throw new IllegalArgumentException("nonpacked rehydrate resolved path identity");
      } else {
        String relative = job.path.substring("@pack@/".length());
        int slash = relative.indexOf('/');
        if (slash <= 0 || slash == relative.length() - 1 || relative.indexOf('/', slash + 1) >= 0)
          throw new IllegalArgumentException("packed rehydrate page identity");
        pack = relative.substring(0, slash);
        page = relative.substring(slash + 1);
      }
      var fs = GameWindow.fileSystem;
      if (fs == null) throw new IllegalArgumentException("packed rehydrate filesystem unavailable");
      if (nonpacked) {
        encoded = java.nio.file.Files.createTempFile("pz-vulkan-native-png-", ".png");
        synchronized (WorldSources.class) {
          nonpackedRehydrateTempCreated++;
          nonpackedRehydrateTempLive++;
        }
        long encodedBytes;
        try (InputStream input = new FileInputStream(file);
            OutputStream output = java.nio.file.Files.newOutputStream(encoded)) {
          encodedBytes = copyNonpackedEncoded(input, output);
        } catch (IOException error) {
          synchronized (WorldSources.class) {
            nonpackedRehydrateEncodedRejected++;
          }
          throw error;
        }
        synchronized (WorldSources.class) {
          nonpackedRehydrateTempPeakBytes = Math.max(nonpackedRehydrateTempPeakBytes, encodedBytes);
          if (!jobCurrent(job)) return;
        }
        file = encoded.toString();
      }
      PngShape png;
      try (InputStream input =
          nonpacked
              ? new BufferedInputStream(new FileInputStream(file))
              : fs.openStream(fs.getTexturePackDevice(pack), page)) {
        png = preflight(input, nonpacked);
      }
      WorldMipAtlas.Layout finalLayout =
          nonpacked
              ? sourceLayout(job.w, job.h, job.levels)
              : WorldMipAtlas.layout(job.w, job.h, job.levels);
      // Stock reduction can overlap the original full chain and one copied
      // reduced base. Final Java arrays coexist with the decoded native chain.
      long nativePeak =
          nonpacked
              ? nonpackedRehydrateNativePeak(png, finalLayout)
              : rehydrateNativePeak(png, finalLayout);
      long reservation =
          nonpacked
              ? nonpackedRehydrateReservation(png, finalLayout)
              : rehydrateReservation(png, finalLayout);
      synchronized (WorldSources.class) {
        if (!jobCurrent(job)) return;
        if (!reserveWorker(job, reservation, nativePeak)) return;
      }
      Object loaded;
      if (nonpacked) {
        loaded = new FileTask_LoadImageData(file, fs, null).call();
      } else {
        var task = new FileTask_LoadPackImage(pack, page, fs, null);
        if ((integer(task, "flags") & ~8) != (job.flags & ~8))
          throw new IllegalArgumentException("packed rehydrate effective flags changed");
        // The task's flags are its own value; no original TextureID/assetParams is changed.
        ItemCpuAssets.set(task, "flags", job.flags);
        loaded = task.call();
      }
      if (!(loaded instanceof ImageData))
        throw new IllegalArgumentException("packed rehydrate decoder result");
      original = (ImageData) loaded;
      if (original.data == null
          || original.data.data == null
          || original.getWidth() != png.width()
          || original.getHeight() != png.height()
          || original.getWidthHW() != png.widthHw()
          || original.getHeightHW() != png.heightHw()
          || original.getMipMapCount() != png.levels())
        throw new IllegalArgumentException("packed rehydrate decoded shape changed");
      var params = new TextureID.TextureIDAssetParams();
      ItemCpuAssets.set(params, "flags", job.flags);
      // This constructor and private method allocate CPU metadata/data only.
      // Never call setImageData/createTexture: those queue native GL work.
      TextureID scratch =
          new TextureID(new AssetPath(job.path), TextureIDAssetManager.instance, params);
      reduced =
          (ImageData)
              ItemCpuAssets.call(
                  scratch, "limitMaxSize", new Class<?>[] {ImageData.class}, original);
      if (reduced == null
          || reduced.data == null
          || reduced.data.data == null
          || reduced.getWidthHW() != job.w
          || reduced.getHeightHW() != job.h
          || (job.levels > 1
              ? reduced.getMipMapCount() != job.levels
              : nonpacked && (((job.flags & 64) != 0 && (job.flags & 16) == 0))))
        throw new IllegalArgumentException("packed rehydrate final shape changed");
      restored = new byte[job.levels][];
      for (int level = 0; level < job.levels; level++) {
        synchronized (WorldSources.class) {
          if (!jobCurrent(job)) return;
        }
        MipMapLevel mip =
            nonpacked && job.levels == 1 ? reduced.getData() : reduced.getMipMapData(level);
        int w = Math.max(1, job.w >> level),
            h = Math.max(1, job.h >> level),
            size = Math.multiplyExact(Math.multiplyExact(w, h), 4);
        ByteBuffer input = mip.getBuffer();
        if (mip.width != w
            || mip.height != h
            || input == null
            || input.position() != 0
            || input.remaining() != size
            || !matchesDigest(input, job.digests[level]))
          throw new IllegalArgumentException("packed rehydrate original mip SHA256 mismatch");
        byte[] bytes = new byte[size];
        input.duplicate().get(bytes);
        restored[level] = bytes;
      }
      synchronized (WorldSources.class) {
        if (!jobCurrent(job) || peek(job.owner) != null) return;
        while (snapshots.size() >= MAX_ENTRIES)
          if (!evictOne()) {
            job.certificate.retryAfter = System.nanoTime() + 1_000_000_000L;
            rehydrateRejected++;
            return;
          }
        Scope source = new Scope(job.owner);
        source.epoch = job.epoch;
        source.revision = job.revision;
        source.path = job.path;
        source.glId = job.glId;
        source.w = job.w;
        source.h = job.h;
        source.levels = restored;
        source.reserved = finalLayout.bytes();
        source.rehydrated = true;
        source.nonpacked = nonpacked;
        snapshots.put(job.owner, new Snapshot(source));
        job.reservation -= finalLayout.bytes();
        restored = null;
        rehydrateCommits++;
        rehydrateBytes += finalLayout.bytes();
        if (nonpacked) {
          nonpackedRehydrateCommits++;
          nonpackedRehydrateBytes += finalLayout.bytes();
        }
      }
    } catch (Throwable error) {
      synchronized (WorldSources.class) {
        if (jobCurrent(job)) {
          job.certificate.rehydrateFailed = true;
          rehydrateRejected++;
          if (job.certificate.nonpacked) nonpackedRehydrateRejected++;
          reject(error.getMessage());
        }
      }
    } finally {
      // No reservation is released on cancellation until decoded native data
      // has been disposed, even when close/reload changed the certificate.
      try {
        if (reduced != null) reduced.dispose();
      } finally {
        try {
          if (original != null && original != reduced) original.dispose();
        } finally {
          if (restored != null) Arrays.fill(restored, null);
          try {
            if (encoded != null) {
              try {
                java.nio.file.Files.deleteIfExists(encoded);
                synchronized (WorldSources.class) {
                  nonpackedRehydrateTempDeleted++;
                  nonpackedRehydrateTempLive--;
                }
              } catch (IOException cleanup) {
                synchronized (WorldSources.class) {
                  nonpackedRehydrateTempDeleteFailures++;
                  reject(
                      "nonpacked rehydrate private snapshot cleanup: "
                          + cleanup.getClass().getSimpleName());
                }
              }
            }
          } finally {
            releaseWorker(job);
          }
        }
      }
    }
  }

  static NativeModelTexture shape(TextureID id) {
    synchronized (WorldSources.class) {
      Certificate certificate = certificates.get(id);
      if (!selected(certificate) || !currentLocked(id, certificate, certificate.epoch)) return null;
      return new NativeModelTexture(
          certificate.glId,
          certificate.w,
          certificate.h,
          certificate.levels,
          certificate.levels > 1 || (certificate.flags & 1) == 0,
          certificate.magLinear,
          certificate.levels > 1,
          certificate.repeat,
          1,
          false);
    }
  }

  static Lease acquire(TextureID id, ChunkMipSource source) {
    synchronized (WorldSources.class) {
      if (!enabled() || source == null || source.texture != id || !source.current()) return null;
      Snapshot snapshot = peek(id);
      Certificate certificate = certificates.get(id);
      if (snapshot == null) {
        if (certificate != null
            && source.generation.id() == certificate.glId
            && source.generation.width() == certificate.w
            && source.generation.height() == certificate.h
            && source.generation.levels() == certificate.levels
            && source.generation.revision() == certificate.revision
            && source.generation.path().equals(certificate.path)) schedule(id, certificate);
        return null;
      }
      if (snapshot == null
          || !matches(id, snapshot, certificate)
          || source.generation.id() != snapshot.glId
          || source.generation.width() != snapshot.w
          || source.generation.height() != snapshot.h
          || source.generation.levels() != snapshot.levels.length
          || source.generation.revision() != snapshot.revision
          || !source.generation.path().equals(snapshot.path)) return null;
      snapshots.get(id);
      snapshot.pins++;
      leases++;
      if (snapshot.nonpacked) nonpackedLeases++;
      return new Lease(id, snapshot);
    }
  }

  static Lease acquireBase(TextureID id, ChunkAssets.Stamp stamp) {
    synchronized (WorldSources.class) {
      if (stamp == null) return null;
      Snapshot snapshot = peek(id);
      Certificate certificate = certificates.get(id);
      if (!selected(certificate)) return null;
      if (snapshot == null) {
        if (certificate != null
            && stamp.w() == certificate.w
            && stamp.h() == certificate.h
            && stamp.glId() == certificate.glId
            && stamp.revision() == certificate.revision) schedule(id, certificate);
        return null;
      }
      if (snapshot == null
          || !matches(id, snapshot, certificate)
          || stamp.w() != snapshot.w
          || stamp.h() != snapshot.h
          || stamp.glId() != snapshot.glId
          || stamp.revision() != snapshot.revision) return null;
      snapshots.get(id);
      snapshot.pins++;
      leases++;
      if (snapshot.nonpacked) nonpackedLeases++;
      return new Lease(id, snapshot);
    }
  }

  private static boolean matches(TextureID id, Snapshot snapshot, Certificate certificate) {
    return currentLocked(id, certificate, snapshot.epoch)
        && snapshot.glId == certificate.glId
        && snapshot.w == certificate.w
        && snapshot.h == certificate.h
        && snapshot.levels.length == certificate.levels
        && snapshot.revision == certificate.revision
        && snapshot.path.equals(certificate.path);
  }

  public static final class Lease implements AutoCloseable {
    private TextureID owner;
    private Snapshot snapshot;

    private Lease(TextureID owner, Snapshot snapshot) {
      this.owner = owner;
      this.snapshot = snapshot;
    }

    static Lease acquire(TextureID id, ChunkMipSource source) {
      return DirectAssetSources.acquire(id, source);
    }

    public long epoch() {
      synchronized (WorldSources.class) {
        if (snapshot == null) throw new IllegalStateException("Direct asset lease closed");
        return snapshot.epoch;
      }
    }

    boolean rehydrated() {
      synchronized (WorldSources.class) {
        if (snapshot == null) throw new IllegalStateException("Direct asset lease closed");
        return snapshot.rehydrated;
      }
    }

    boolean nonpacked() {
      synchronized (WorldSources.class) {
        if (snapshot == null) throw new IllegalStateException("Direct asset lease closed");
        return snapshot.nonpacked;
      }
    }

    /** Copy a validated contiguous L0 prefix; advances target.position by prefix.bytes. */
    public void copyTo(ByteBuffer target, WorldMipAtlas.Layout prefix) {
      synchronized (WorldSources.class) {
        if (snapshot == null || !matches(owner, snapshot, certificates.get(owner)))
          throw new IllegalArgumentException("Direct asset lease revised/closed");
        if (target == null
            || target.isReadOnly()
            || prefix == null
            || prefix.width() != snapshot.w
            || prefix.height() != snapshot.h
            || prefix.levels() < 1
            || prefix.levels() > snapshot.levels.length
            || prefix.offsets() == null
            || prefix.offsets().length != prefix.levels())
          throw new IllegalArgumentException("Direct asset prefix shape");
        long bytes = 0;
        for (int level = 0; level < prefix.levels(); level++) {
          if (prefix.offsets()[level] != bytes)
            throw new IllegalArgumentException("Direct asset prefix offset");
          bytes = Math.addExact(bytes, snapshot.levels[level].length);
        }
        if (prefix.bytes() != bytes || bytes > target.remaining())
          throw new IllegalArgumentException("Direct asset prefix bytes");
        for (int level = 0; level < prefix.levels(); level++) target.put(snapshot.levels[level]);
      }
    }

    public void close() {
      synchronized (WorldSources.class) {
        if (snapshot == null) return;
        Snapshot source = snapshot;
        snapshot = null;
        owner = null;
        if (--source.pins < 0) throw new IllegalStateException("Direct asset lease underflow");
        if (source.retired && source.pins == 0) liveBytes -= source.bytes;
      }
    }
  }

  public static String stats() {
    synchronized (WorldSources.class) {
      return "directAssetCaptures="
          + captures
          + " directAssetLiveBytes="
          + liveBytes
          + " directAssetJointCpuBytes="
          + (liveBytes + WorldSources.cpuBytes)
          + " directAssetPeakJointBytes="
          + peakBytes
          + " directAssetEntries="
          + snapshots.size()
          + " directAssetLeases="
          + leases
          + " directAssetEvictions="
          + evictions
          + " directAssetProducerCalls="
          + producerCalls
          + " directAssetNativeUploads="
          + nativeUploads
          + " directAssetCommits="
          + commits
          + " directAssetNativeUploadCalls="
          + nativeUploadCalls
          + " directAssetSuccessfulChainCommits="
          + successfulChainCommits
          + " directAssetRehydrateRequests="
          + rehydrateRequests
          + " directAssetRehydrateQueued="
          + rehydrateQueued
          + " directAssetRehydrateCommits="
          + rehydrateCommits
          + " directAssetRehydrateRejected="
          + rehydrateRejected
          + " directAssetRehydrateBytes="
          + rehydrateBytes
          + " directAssetRehydrateTempPeak="
          + rehydrateTempPeak
          + " nonpackedAssetCaptures="
          + nonpackedCaptures
          + " nonpackedAssetLeases="
          + nonpackedLeases
          + " nonpackedRehydrateRequests="
          + nonpackedRehydrateRequests
          + " nonpackedRehydrateQueued="
          + nonpackedRehydrateQueued
          + " nonpackedRehydrateCommits="
          + nonpackedRehydrateCommits
          + " nonpackedRehydrateRejected="
          + nonpackedRehydrateRejected
          + " nonpackedRehydrateBytes="
          + nonpackedRehydrateBytes
          + " nonpackedRehydrateTempCreated="
          + nonpackedRehydrateTempCreated
          + " nonpackedRehydrateTempDeleted="
          + nonpackedRehydrateTempDeleted
          + " nonpackedRehydrateTempLive="
          + nonpackedRehydrateTempLive
          + " nonpackedRehydrateTempPeakBytes="
          + nonpackedRehydrateTempPeakBytes
          + " nonpackedRehydrateEncodedRejected="
          + nonpackedRehydrateEncodedRejected
          + " nonpackedRehydrateTempDeleteFailures="
          + nonpackedRehydrateTempDeleteFailures
          + " "
          + NonpackedRehydration.stats()
          + " directAssetFailedScopes="
          + failedScopes
          + " directAssetInvalidations="
          + invalidations
          + " directAssetRejected="
          + rejected
          + " directAssetReasons="
          + reasons;
    }
  }

  public static void close() {
    synchronized (WorldSources.class) {
      for (Snapshot snapshot : snapshots.values()) retire(snapshot);
      snapshots.clear();
      nonpackedIdentities.clear();
      workerGeneration++;
      for (Certificate certificate : certificates.values()) {
        certificate.valid = false;
        certificate.epoch = ++sequence;
      }
      for (Scope scope : scopes.get()) scope.failed = true;
    }
  }
}
