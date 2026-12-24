// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.util.*;

/** Render-thread owner of persistent Vulkan appearance images. No GL objects or calls. */
public final class ActorAppearanceOwner implements AutoCloseable {
  private final FoundationQueue queue;
  final FoundationDevice device;
  private final long[] generations = new long[192];
  private final boolean[] used = new boolean[192];
  private final Map<Ref, Integer> slots = new HashMap<>();
  private boolean quad;
  private final Map<Ref, Ref> scope = new HashMap<>();
  private final Set<Ref> retained = new HashSet<>();
  public long builds, reuses, uploads, released;
  private boolean active, failed;
  private final boolean asynchronous;
  private final long sourceBudget;

  private record Cached(Ref ref, int bytes) {}

  private final LinkedHashMap<Ref, Cached> sourceCache = new LinkedHashMap<>(64, .75f, true);
  private long sourceBytes;
  public long sourceHits, sourceEvictions, waitNs, waits, submissions;

  public ActorAppearanceOwner(FoundationQueue queue, FoundationDevice device) {
    this(queue, device, false, 0);
  }

  public ActorAppearanceOwner(
      FoundationQueue queue, FoundationDevice device, boolean asynchronous, long sourceBudget) {
    this.queue = queue;
    this.device = device;
    this.asynchronous = asynchronous;
    this.sourceBudget = Math.max(0, Math.min(32L * 1024 * 1024, sourceBudget));
  }

  public void begin() {
    device.owner();
    if (active || failed) throw new IllegalStateException("Appearance scope unavailable");
    active = true;
    scope.clear();
  }

  public static final class CapacityUnavailable extends IllegalArgumentException {
    CapacityUnavailable() {
      super("Owned appearance capacity; retry after resource retirement");
    }
  }

  private void preflight(ActorMaterial.Plan plan) {
    long textures =
        plan.sources().stream()
            .filter(s -> !scope.containsKey(s.ref()) && !sourceCache.containsKey(s.ref()))
            .count();
    long targets = plan.stages().stream().filter(s -> !scope.containsKey(s.target())).count();
    int freeTextures = 0, freeTargets = 0;
    for (int i = 0; i < used.length; i++)
      if (!used[i]) {
        if (i < 128) freeTextures++;
        else freeTargets++;
      }
    // Reject before reserving IDs, uploading data or recording GPU commands.
    var needed = new HashSet<Ref>();
    for (Change source : plan.sources()) needed.add(source.ref());
    long evictable =
        sourceCache.entrySet().stream()
            .filter(e -> !needed.contains(e.getKey()) && !scope.containsValue(e.getValue().ref()))
            .count();
    if (textures > freeTextures + evictable || targets > freeTargets)
      throw new CapacityUnavailable();
  }

  private static Texture remap(Texture t, Ref r) {
    var bytes = java.nio.ByteBuffer.allocate(t.bytes());
    t.copyTo(bytes);
    bytes.flip();
    var levels = new ArrayList<byte[]>();
    int w = t.width, h = t.height;
    for (int i = 0; i < t.levelCount(); i++) {
      byte[] data = new byte[w * h * 4];
      bytes.get(data);
      levels.add(data);
      w = Math.max(1, w / 2);
      h = Math.max(1, h / 2);
    }
    return new Texture(r, t.width, t.height, t.linear, t.repeat, levels);
  }

  private Ref allocate(Kind kind) {
    int lo = kind == Kind.TEXTURE ? 0 : 128, hi = kind == Kind.TEXTURE ? 128 : 192;
    for (int i = lo; i < hi; i++)
      if (!used[i]) {
        used[i] = true;
        Ref r = new Ref(kind, "owned-appearance-" + i, ++generations[i]);
        slots.put(r, i);
        return r;
      }
    throw new IllegalArgumentException("Owned appearance capacity");
  }

  private void submit(FoundationFrame frame) {
    var ticket = queue.submit(frame);
    if (ticket == null) throw new IllegalStateException("Appearance queue full");
    while (ticket.status == FoundationQueue.Status.QUEUED) {
      if (!device.pump()) {
        long start = System.nanoTime();
        if (asynchronous) device.awaitOne();
        else device.awaitIdle();
        waitNs += System.nanoTime() - start;
        waits++;
      }
    }
    submissions++;
    if (!asynchronous) {
      long start = System.nanoTime();
      device.awaitIdle();
      waitNs += System.nanoTime() - start;
      waits++;
    }
    if (ticket.status != FoundationQueue.Status.COMPLETE
        && ticket.status != FoundationQueue.Status.SUBMITTED)
      throw new IllegalStateException("Appearance rejected: " + ticket.error);
  }

  private boolean evictSource(Set<Ref> protectedSources) {
    var it = sourceCache.entrySet().iterator();
    while (it.hasNext()) {
      var e = it.next();
      if (protectedSources.contains(e.getKey()) || scope.containsValue(e.getValue().ref()))
        continue;
      Cached c = e.getValue();
      it.remove();
      sourceBytes -= c.bytes();
      discard(List.of(c.ref()));
      sourceEvictions++;
      return true;
    }
    return false;
  }

  private boolean cacheSource(Texture image, Set<Ref> needed) {
    if (sourceBudget == 0 || image.bytes() > sourceBudget) return false;
    while (sourceBytes + image.bytes() > sourceBudget || sourceCache.size() >= 96)
      if (!evictSource(needed)) return false;
    return true;
  }

  public Ref build(ActorMaterial.Plan plan) {
    device.owner();
    if (!active || failed) throw new IllegalStateException("No appearance scope");
    preflight(plan);
    var changes = new ArrayList<Change>();
    var passes = new ArrayList<Pass>();
    try {
      if (!quad) {
        changes.add(ItemSmartMaterial.quad());
        quad = true;
      }
      var needed = new HashSet<Ref>();
      for (Change source : plan.sources()) needed.add(source.ref());
      for (Change source : plan.sources())
        if (!scope.containsKey(source.ref())) {
          Texture image = (Texture) source;
          Cached cached = sourceCache.get(image.ref);
          if (cached != null) {
            scope.put(image.ref, cached.ref());
            sourceHits++;
            continue;
          }
          boolean persist = cacheSource(image, needed);
          while (java.util.stream.IntStream.range(0, 128).noneMatch(i -> !used[i]))
            if (!evictSource(needed)) throw new CapacityUnavailable();
          Ref r = allocate(Kind.TEXTURE);
          scope.put(image.ref, r);
          changes.add(remap(image, r));
          uploads++;
          if (persist) {
            sourceCache.put(image.ref, new Cached(r, image.bytes()));
            sourceBytes += image.bytes();
          }
        }
      for (var recipe : plan.stages()) {
        if (scope.containsKey(recipe.target())) {
          reuses++;
          continue;
        }
        Ref r = allocate(Kind.TARGET);
        scope.put(recipe.target(), r);
        changes.add(new Target(r, recipe.width(), recipe.height(), true));
        for (var pass : recipe.passes()) {
          var draws = new ArrayList<Draw>();
          for (var d : pass.draws())
            draws.add(
                new Draw(
                    d.mesh(),
                    scope.get(d.image()),
                    d.first(),
                    d.count(),
                    d.material(),
                    d.state(),
                    d.mask() == null ? null : scope.get(d.mask())));
          passes.add(
              pass.load()
                  ? Pass.load(r, draws, pass.viewport())
                  : new Pass(r, draws, pass.viewport()));
        }
      }
      for (var batch : ActorMaterial.batches(changes, passes)) submit(batch);
      builds++;
      return scope.get(plan.stages().get(plan.stages().size() - 1).target());
    } catch (Throwable e) {
      failed = true;
      throw e;
    }
  }

  public void retain(Ref ref) {
    device.owner();
    if (!slots.containsKey(ref) || ref.kind() != Kind.TARGET)
      throw new IllegalArgumentException("Foreign appearance");
    retained.add(ref);
  }

  public boolean resident(Ref ref) {
    return retained.contains(ref);
  }

  public void release(Ref ref) {
    device.owner();
    retained.remove(ref);
    if (!scope.containsValue(ref)) discard(List.of(ref));
  }

  private void discard(Collection<Ref> refs) {
    var deletes = new ArrayList<Change>();
    for (Ref r : refs)
      if (slots.containsKey(r) && device.resources.containsKey(r.key())) deletes.add(new Delete(r));
    for (var batch : ActorMaterial.batches(deletes, List.of())) submit(batch);
    for (Ref r : refs) {
      Integer i = slots.remove(r);
      if (i != null) {
        used[i] = false;
        released++;
      }
    }
  }

  public void end() {
    device.owner();
    if (!active) return;
    try {
      if (!failed) {
        var cached = new HashSet<Ref>();
        for (Cached c : sourceCache.values()) cached.add(c.ref());
        discard(
            scope.values().stream()
                .filter(r -> !retained.contains(r) && !cached.contains(r))
                .toList());
      }
    } finally {
      scope.clear();
      active = false;
    }
  }

  /**
   * Live animated layer -> private Vulkan target -> retained Vulkan texture consumer. World
   * composition is separate; this never exports a model image to GL.
   */
  private final LinkedHashMap<Ref, Integer> meshes = new LinkedHashMap<>(32, .75f, true);

  private Ref actorTarget, consumerTarget;
  private int width, height;
  private long targetGeneration;
  public long modelDraws, consumerDraws, meshUploads;

  public Ref renderLayer(ActorCpuFrame frame, Ref appearance, int w, int h) {
    device.owner();
    if (failed || !retained.contains(appearance))
      throw new IllegalArgumentException("Appearance not resident");
    var changes = new ArrayList<Change>();
    Mesh mesh = frame.geometry().mesh();
    if (meshes.get(mesh.ref) == null) {
      if (meshes.size() >= 24) {
        Ref old = meshes.keySet().iterator().next();
        changes.add(new Delete(old));
        meshes.remove(old);
      }
      changes.add(mesh);
      meshes.put(mesh.ref, mesh.bytes());
      meshUploads++;
    }
    if (actorTarget == null || w != width || h != height) {
      width = w;
      height = h;
      targetGeneration++;
      actorTarget = new Ref(Kind.TARGET, "live-actor-image", targetGeneration);
      consumerTarget = new Ref(Kind.TARGET, "live-actor-consumer", targetGeneration);
      changes.add(new Target(actorTarget, w, h));
      changes.add(new Target(consumerTarget, w, h));
    }
    var draw = frame.draw(appearance);
    var copy =
        new Draw(
            ItemSmartMaterial.QUAD,
            actorTarget,
            0,
            6,
            new Material(Material.defaults()),
            State.COPY);
    submit(
        new FoundationFrame(
            changes,
            List.of(
                new Pass(actorTarget, List.of(draw)), new Pass(consumerTarget, List.of(copy)))));
    modelDraws++;
    consumerDraws++;
    return consumerTarget;
  }

  public String stats() {
    return "builds="
        + builds
        + " dependencyReuse="
        + reuses
        + " uploads="
        + uploads
        + " retained="
        + retained.size()
        + " released="
        + released
        + " slots="
        + slots.size()
        + " modelDraws="
        + modelDraws
        + " consumerDraws="
        + consumerDraws
        + " meshUploads="
        + meshUploads
        + " sourceHits="
        + sourceHits
        + " sourceEvictions="
        + sourceEvictions
        + " sourceBytes="
        + sourceBytes
        + " submitWaits="
        + waits
        + " submitWaitMs="
        + (waitNs / 1e6)
        + " submissions="
        + submissions;
  }

  public void close() {
    device.owner();
    if (!failed) discard(new ArrayList<>(slots.keySet()));
    retained.clear();
    scope.clear();
    sourceCache.clear();
    sourceBytes = 0;
    active = false;
  }
}
