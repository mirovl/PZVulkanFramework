// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.nio.*;
import java.util.*;

/**
 * Exact model-image reuse for callers with owned inputs. Holds RGBA AND depth. Lease must survive
 * until its consumer has submitted commands. Live world adapter is a separate qualification.
 */
public final class ActorSpriteCache implements AutoCloseable {
  private record Key(
      Ref mesh,
      Ref image,
      State state,
      int width,
      int height,
      int canvasW,
      int canvasH,
      Viewport viewport,
      int x,
      int y,
      ByteBuffer material) {}

  private final class Entry {
    Key key;
    Ref target;
    int pins;
    long age, contentVersion;
  }

  public final class Lease implements AutoCloseable {
    private Entry entry;

    private Lease(Entry entry) {
      this.entry = entry;
      entry.pins++;
    }

    public boolean compositable() {
      if (entry == null) throw new IllegalStateException("Closed sprite lease");
      return ((FoundationResources.Target) device.resources.get(entry.target.key())).spriteCutout;
    }

    /** Hold this lease until the consumer ticket is SUBMITTED, not merely QUEUED. */
    public Pass compose(Ref destination, int x, int y) {
      if (!compositable())
        throw new IllegalArgumentException("Sprite needs direct transparent rendering");
      return Pass.sprite(destination, image(), x, y);
    }

    public Ref image() {
      if (entry == null) throw new IllegalStateException("Closed sprite lease");
      return entry.target;
    }

    public void close() {
      if (entry != null) {
        entry.pins--;
        entry = null;
      }
    }
  }

  final FoundationQueue queue;
  final FoundationDevice device;
  final Entry[] slots;
  private final Map<Key, Entry> cache = new HashMap<>();
  private final LinkedHashSet<Key> seen = new LinkedHashSet<>();

  private record OwnedMesh(Ref ref, int bytes) {}

  private final Map<String, OwnedMesh> ownedMeshes = new HashMap<>();
  private Ref canvas;
  private int canvasW, canvasH;
  private long canvasGeneration;
  private long clock, meshBytes;
  private boolean closed;
  public long renders, hits, evictions, rejections, admissionMisses;

  public ActorSpriteCache(FoundationQueue queue, FoundationDevice device, int limit) {
    this.queue = queue;
    this.device = device;
    slots = new Entry[Math.max(1, Math.min(16, limit))];
    for (int i = 0; i < slots.length; i++) slots[i] = new Entry();
  }

  private void submit(FoundationFrame frame) {
    var ticket = queue.submit(frame);
    if (ticket == null) throw new IllegalStateException("Sprite queue full");
    while (ticket.status == FoundationQueue.Status.QUEUED) if (!device.pump()) device.awaitOne();
    if (ticket.status != FoundationQueue.Status.SUBMITTED
        && ticket.status != FoundationQueue.Status.COMPLETE)
      throw new IllegalStateException("Sprite rejected: " + ticket.error);
  }

  public boolean canCompose(ActorCpuFrame frame, Ref appearance) {
    device.owner();
    var source = device.resources.get(appearance.key());
    var state = frame.state();
    return device.raster.sampledDepth
        && source instanceof FoundationResources.Texture t
        && t.ref().equals(appearance)
        && t.cutout
        && frame.material().opaqueAlpha()
        && state.depthTest()
        && state.depthWrite()
        && state.strictDepth()
        && state.stencil() == Stencil.OFF
        && !state.copyTexture()
        && state.composite() == Composite.NONE;
  }

  private static Key key(
      ActorCpuFrame frame,
      Ref appearance,
      int fullW,
      int fullH,
      Viewport viewport,
      int x,
      int y,
      int width,
      int height) {
    ByteBuffer material = ByteBuffer.allocate(PARAM_FLOATS * 4).order(ByteOrder.nativeOrder());
    frame.material().copyTo(material, 0);
    return new Key(
        frame.geometry().mesh().ref,
        appearance,
        frame.state(),
        width,
        height,
        fullW,
        fullH,
        viewport,
        x,
        y,
        material.asReadOnlyBuffer());
  }

  /** Avoid rasterizing a new full canvas for every moving pose. Admit only exact repeats. */
  public Lease repeatedRegion(
      ActorCpuFrame frame,
      Ref appearance,
      int fullW,
      int fullH,
      Viewport viewport,
      int x,
      int y,
      int width,
      int height) {
    device.owner();
    if (!canCompose(frame, appearance) || width > 512 || height > 512) return null;
    Key key = key(frame, appearance, fullW, fullH, viewport, x, y, width, height);
    if (!cache.containsKey(key) && !seen.contains(key)) {
      if (seen.size() == 64) seen.remove(seen.iterator().next());
      seen.add(key);
      admissionMisses++;
      return null;
    }
    return renderRegion(frame, appearance, fullW, fullH, viewport, x, y, width, height);
  }

  public Lease render(ActorCpuFrame frame, Ref appearance, int width, int height) {
    return renderRegion(frame, appearance, width, height, null, 0, 0, width, height);
  }

  /**
   * Keep native viewport coordinates while rasterizing; crop color and depth only AFTER rendering.
   * Rebased viewports can alter the interpolation plane and therefore depth at seams.
   */
  public Lease renderRegion(
      ActorCpuFrame frame,
      Ref appearance,
      int fullW,
      int fullH,
      Viewport viewport,
      int x,
      int y,
      int width,
      int height) {
    device.owner();
    if (closed) throw new IllegalStateException("Sprite cache closed");
    if (fullW < 1
        || fullH < 1
        || (long) fullW * fullH > 4194304L
        || x < 0
        || y < 0
        || (long) x + width > fullW
        || (long) y + height > fullH
        || width < 1
        || height < 1
        || width > 512
        || height > 512
        || frame.state().stencil() != Stencil.OFF) {
      rejections++;
      return null;
    }
    if (!device.resources.containsKey(appearance.key())
        || !device.resources.get(appearance.key()).ref().equals(appearance))
      throw new IllegalArgumentException("Stale sprite appearance");
    Key key = key(frame, appearance, fullW, fullH, viewport, x, y, width, height);
    Entry old = cache.get(key);
    var imageVersion = old == null ? null : device.resources.get(old.target.key());
    if (old != null
        && imageVersion instanceof FoundationResources.Target t
        && t.ref().equals(old.target)
        && t.contentVersion == old.contentVersion) {
      old.age = ++clock;
      hits++;
      return new Lease(old);
    }
    Entry target = null;
    int index = -1;
    for (int i = 0; i < slots.length; i++) {
      Entry e = slots[i];
      if (e.pins == 0 && (target == null || e.target == null || e.age < target.age)) {
        target = e;
        index = i;
        if (e.target == null) break;
      }
    }
    if (target == null) {
      rejections++;
      return null;
    }
    Mesh mesh = frame.geometry().mesh();
    var changes = new ArrayList<Change>();
    var resident = device.resources.get(mesh.ref.key());
    if (resident == null || !resident.ref().equals(mesh.ref)) {
      if ((!ownedMeshes.containsKey(mesh.ref.key()) && ownedMeshes.size() >= 64)
          || meshBytes
                  + mesh.bytes()
                  - (ownedMeshes.containsKey(mesh.ref.key())
                      ? ownedMeshes.get(mesh.ref.key()).bytes
                      : 0)
              > 16L * 1024 * 1024) {
        rejections++;
        return null;
      }
      changes.add(mesh);
    }
    Ref image =
        new Ref(
            Kind.TARGET,
            "actor-sprite-" + index,
            target.target == null ? 1 : target.target.generation() + 1);
    changes.add(new Target(image, width, height));
    if (fullW == width && fullH == height && x == 0 && y == 0) {
      submit(
          new FoundationFrame(
              changes, List.of(new Pass(image, List.of(frame.draw(appearance)), viewport))));
    } else {
      Ref nextCanvas = canvas;
      if (canvas == null || canvasW != fullW || canvasH != fullH) {
        nextCanvas = new Ref(Kind.TARGET, "actor-sprite-canvas", canvasGeneration + 1);
        changes.add(new Target(nextCanvas, fullW, fullH));
      }
      submit(
          new FoundationFrame(
              changes,
              List.of(
                  new Pass(nextCanvas, List.of(frame.draw(appearance)), viewport),
                  Pass.crop(image, nextCanvas, x, y))));
      canvas = nextCanvas;
      canvasGeneration = canvas.generation();
      canvasW = fullW;
      canvasH = fullH;
    }
    if (resident == null || !resident.ref().equals(mesh.ref)) {
      OwnedMesh previous = ownedMeshes.put(mesh.ref.key(), new OwnedMesh(mesh.ref, mesh.bytes()));
      meshBytes += mesh.bytes() - (previous == null ? 0 : previous.bytes);
    }
    var targetResource = (FoundationResources.Target) device.resources.get(image.key());
    targetResource.spriteCutout = canCompose(frame, appearance);
    target.contentVersion = targetResource.contentVersion;
    if (target.key != null) {
      cache.remove(target.key, target);
      evictions++;
    }
    target.target = image;
    target.key = key;
    target.age = ++clock;
    cache.put(key, target);
    renders++;
    return new Lease(target);
  }

  public String stats() {
    return "spriteRenders="
        + renders
        + " spriteHits="
        + hits
        + " spriteEvictions="
        + evictions
        + " spriteRejected="
        + rejections
        + " spriteEntries="
        + cache.size()
        + " spriteAdmissionMisses="
        + admissionMisses;
  }

  public void close() {
    device.owner();
    if (closed) return;
    for (Entry e : slots)
      if (e.pins != 0) throw new IllegalStateException("Sprite consumer still holds a lease");
    var deletes = new ArrayList<Change>();
    if (canvas != null) deletes.add(new Delete(canvas));
    for (Entry e : slots) if (e.target != null) deletes.add(new Delete(e.target));
    for (OwnedMesh mesh : ownedMeshes.values())
      if (device.resources.containsKey(mesh.ref.key())
          && device.resources.get(mesh.ref.key()).ref().equals(mesh.ref))
        deletes.add(new Delete(mesh.ref));
    if (!deletes.isEmpty()) submit(new FoundationFrame(deletes, List.of()));
    cache.clear();
    seen.clear();
    ownedMeshes.clear();
    meshBytes = 0;
    closed = true;
  }
}
