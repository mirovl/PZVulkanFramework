// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.*;

/** Managed Lua resources: CPU snapshots only. Handles are strings, never native pointers. */
public final class ResourceRegistry {
  public static final int MAX_RESOURCES = 64,
      MAX_TARGETS = 4,
      MAX_PIXELS = 1024 * 1024,
      MAX_VERTICES = 65535;
  public static final long DATA_BUDGET = 16L * 1024 * 1024, MESH_BUDGET = 8L * 1024 * 1024;

  public record Draw(String mesh, String material, float[] transform) {}

  public record Resource(
      String handle,
      String owner,
      String kind,
      int width,
      int height,
      int[] pixels,
      float[] data,
      String texture,
      float[] tint,
      boolean blend,
      boolean depthTest,
      boolean depthWrite,
      List<Draw> draws,
      float[] projection,
      long revision) {
    public long bytes() {
      return pixels != null
          ? 4L * pixels.length
          : data != null ? 4L * data.length : kind.equals("target") ? 6L * width * height : 0;
    }
  }

  public record Snapshot(long revision, Map<String, Resource> resources) {}

  private final Map<String, Resource> resources = new LinkedHashMap<>();
  private long sequence, revision;
  private volatile Snapshot snapshot = new Snapshot(0, Map.of());

  private static void owner(String s) {
    if (s == null || !s.matches("[A-Za-z0-9_.-]{1,96}"))
      throw new IllegalArgumentException("Invalid modId");
  }

  private String handle() {
    return "pzvk:" + (++sequence);
  }

  public static float[] identity() {
    float[] f = new float[16];
    for (int i = 0; i < 4; i++) f[i * 5] = 1;
    return f;
  }

  public static float[] finite(float[] data, int size) {
    if (data == null || data.length != size)
      throw new IllegalArgumentException("Expected " + size + " values");
    float[] copy = data.clone();
    for (float v : copy)
      if (!Float.isFinite(v)) throw new IllegalArgumentException("Values must be finite");
    return copy;
  }

  public synchronized Resource get(String owner, String handle, String kind) {
    owner(owner);
    Resource r = resources.get(handle);
    if (r == null) throw new IllegalArgumentException("Unknown or released resource: " + handle);
    if (!r.owner.equals(owner))
      throw new IllegalArgumentException("Resource belongs to another mod");
    if (kind != null && !r.kind.equals(kind))
      throw new IllegalArgumentException("Expected " + kind + ", got " + r.kind);
    return r;
  }

  private String put(Resource r) {
    if (!resources.containsKey(r.handle) && resources.size() >= MAX_RESOURCES)
      throw new IllegalArgumentException("64 resource budget reached");
    long data = 0, mesh = 0, pixels = 0;
    int targets = 0;
    List<Resource> proposed = new ArrayList<>(resources.values());
    proposed.removeIf(x -> x.handle.equals(r.handle));
    proposed.add(r);
    for (var x : proposed) {
      if (x.kind.equals("mesh")) mesh += x.bytes();
      else data += x.bytes();
      if (x.kind.equals("target")) {
        targets++;
        pixels += (long) x.width * x.height;
      }
    }
    for (var target : proposed)
      if (target.kind.equals("target")) {
        long vertices = 0;
        for (var d : target.draws) {
          Resource referenced = d.mesh.equals(r.handle) ? r : resources.get(d.mesh);
          vertices += referenced.data.length / 8;
        }
        if (vertices > 131070)
          throw new IllegalArgumentException("Updated mesh exceeds target vertex budget");
      }
    if (data > DATA_BUDGET || mesh > MESH_BUDGET || pixels > MAX_PIXELS || targets > MAX_TARGETS)
      throw new IllegalArgumentException("Resource memory/target budget exceeded");
    resources.put(r.handle, r);
    publish();
    return r.handle;
  }

  private void publish() {
    snapshot =
        new Snapshot(++revision, Collections.unmodifiableMap(new LinkedHashMap<>(resources)));
  }

  public Snapshot snapshot() {
    return snapshot;
  }

  public synchronized String texture(String mod, String existing, int w, int h, int[] rgba) {
    owner(mod);
    if (w < 1
        || h < 1
        || w > 2048
        || h > 2048
        || (long) w * h > MAX_PIXELS
        || rgba == null
        || rgba.length != (long) w * h)
      throw new IllegalArgumentException("Texture dimensions/pixels invalid (up to 1M pixels)");
    if (existing != null) get(mod, existing, "texture");
    String id = existing == null ? handle() : existing;
    return put(
        new Resource(
            id,
            mod,
            "texture",
            w,
            h,
            rgba.clone(),
            null,
            null,
            null,
            false,
            false,
            false,
            List.of(),
            null,
            revision + 1));
  }

  public synchronized String buffer(String mod, String existing, float[] values) {
    owner(mod);
    if (values == null || values.length < 1 || values.length > MAX_PIXELS)
      throw new IllegalArgumentException("Buffer needs 1..1048576 floats");
    if (existing != null) get(mod, existing, "buffer");
    String id = existing == null ? handle() : existing;
    return put(
        new Resource(
            id,
            mod,
            "buffer",
            values.length,
            1,
            null,
            finite(values, values.length),
            null,
            null,
            false,
            false,
            false,
            List.of(),
            null,
            revision + 1));
  }

  public synchronized String mesh(String mod, String existing, float[] vertices) {
    owner(mod);
    if (vertices == null
        || vertices.length < 24
        || vertices.length % 24 != 0
        || vertices.length / 8 > MAX_VERTICES)
      throw new IllegalArgumentException(
          "Mesh needs triangles of x,y,z,nx,ny,nz,u,v; up to 65535 vertices");
    if (existing != null) get(mod, existing, "mesh");
    String id = existing == null ? handle() : existing;
    return put(
        new Resource(
            id,
            mod,
            "mesh",
            0,
            0,
            null,
            finite(vertices, vertices.length),
            null,
            null,
            false,
            false,
            false,
            List.of(),
            null,
            revision + 1));
  }

  public synchronized String material(
      String mod,
      String existing,
      String texture,
      float[] tint,
      boolean blend,
      boolean depthTest,
      boolean depthWrite) {
    owner(mod);
    if (texture != null) get(mod, texture, "texture");
    if (existing != null) get(mod, existing, "material");
    String id = existing == null ? handle() : existing;
    tint = finite(tint, 4);
    for (float x : tint)
      if (x < 0 || x > 1) throw new IllegalArgumentException("Tint must be in 0..1");
    return put(
        new Resource(
            id,
            mod,
            "material",
            0,
            0,
            null,
            null,
            texture,
            tint,
            blend,
            depthTest,
            depthWrite,
            List.of(),
            null,
            revision + 1));
  }

  public synchronized String target(String mod, int w, int h) {
    owner(mod);
    if (w < 1 || h < 1 || w > 2048 || h > 2048 || (long) w * h > MAX_PIXELS)
      throw new IllegalArgumentException("Target dimensions invalid");
    return put(
        new Resource(
            handle(),
            mod,
            "target",
            w,
            h,
            null,
            null,
            null,
            null,
            false,
            false,
            false,
            List.of(),
            identity(),
            revision + 1));
  }

  /**
   * Named draw list owned by modId. Reusable across targets without re-sending Lua tables every
   * frame.
   */
  public synchronized String batch(
      String mod, String existing, List<Draw> draws, float[] projection) {
    owner(mod);
    if (draws == null || draws.size() > 32)
      throw new IllegalArgumentException("Up to 32 draws per batch");
    if (existing != null) get(mod, existing, "batch");
    int vertices = 0;
    List<Draw> copy = new ArrayList<>();
    for (Draw d : draws) {
      Resource mesh = get(mod, d.mesh, "mesh");
      get(mod, d.material, "material");
      vertices += mesh.data.length / 8;
      copy.add(new Draw(d.mesh, d.material, finite(d.transform, 16)));
    }
    if (vertices > 131070) throw new IllegalArgumentException("Batch exceeds 131070 vertices");
    String id = existing == null ? handle() : existing;
    return put(
        new Resource(
            id,
            mod,
            "batch",
            0,
            0,
            null,
            null,
            null,
            null,
            false,
            false,
            false,
            List.copyOf(copy),
            finite(projection == null ? identity() : projection, 16),
            revision + 1));
  }

  public synchronized void submit(String mod, String id, List<Draw> draws, float[] projection) {
    Resource target = get(mod, id, "target");
    if (draws == null || draws.size() > 32)
      throw new IllegalArgumentException("Up to 32 draws per submission");
    int vertices = 0;
    List<Draw> copy = new ArrayList<>();
    for (Draw d : draws) {
      Resource mesh = get(mod, d.mesh, "mesh");
      get(mod, d.material, "material");
      vertices += mesh.data.length / 8;
      copy.add(new Draw(d.mesh, d.material, finite(d.transform, 16)));
    }
    if (vertices > 131070)
      throw new IllegalArgumentException("Target submission exceeds 131070 vertices");
    put(
        new Resource(
            id,
            mod,
            "target",
            target.width,
            target.height,
            null,
            null,
            null,
            null,
            false,
            false,
            false,
            List.copyOf(copy),
            finite(projection, 16),
            revision + 1));
  }

  public synchronized void submitBatch(String mod, String targetId, String batchId) {
    Resource batch = get(mod, batchId, "batch");
    submit(mod, targetId, batch.draws, batch.projection);
  }

  public synchronized void destroy(String mod, String id) {
    get(mod, id, null);
    for (Resource r : resources.values())
      if (id.equals(r.texture)
          || (!r.kind.equals("batch")
              && r.draws.stream().anyMatch(d -> id.equals(d.mesh) || id.equals(d.material))))
        throw new IllegalArgumentException(
            "Resource is referenced; clear the target or release its material first");
    for (Resource r : resources.values())
      if (r.kind.equals("batch")
          && r.draws.stream().anyMatch(d -> id.equals(d.mesh) || id.equals(d.material)))
        throw new IllegalArgumentException(
            "Resource is referenced by a batch; destroy or update the batch first");
    resources.remove(id);
    publish();
  }

  public synchronized void releaseMod(String mod) {
    owner(mod);
    resources.values().removeIf(r -> r.owner.equals(mod));
    publish();
  }

  public synchronized void reset() {
    resources.clear();
    publish();
  } // sequence deliberately never reused

  public synchronized void validateBinding(String effectOwner, String id) {
    Resource r = get(effectOwner, id, null);
    if (!Set.of("texture", "target", "buffer").contains(r.kind))
      throw new IllegalArgumentException("Shader binding needs a texture, target or buffer");
  }
}
