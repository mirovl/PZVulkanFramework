// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;
import static zombie.core.skinnedmodel.model.VertexBufferObject.VertexType.*;

import java.nio.*;
import java.util.*;
import zombie.core.skinnedmodel.model.*;

/** Copies importer-owned data before the game queues an upload and releases its arrays. */
public final class ActorCpuAssets {
  public record Geometry(Mesh mesh, boolean skinned, int requiredBones) {
    public Geometry {
      Objects.requireNonNull(mesh);
      if (requiredBones < 0 || requiredBones > 60 || (!skinned && requiredBones != 0))
        throw new IllegalArgumentException("Actor bone contract");
    }
  }

  private static final Map<ModelMesh, Geometry> meshes = new WeakHashMap<>();
  private static long sequence, imports, textImports;
  private static final int LIMIT = 64 * 1024 * 1024;

  private ActorCpuAssets() {}

  public static synchronized void capture(Object scene, ModelMesh mesh, boolean reverse) {
    imports++;
    // Invalidate first: a failed reload must never silently reuse the previous mesh.
    meshes.remove(mesh);
    Object source = ItemCpuAssets.field(scene, "skinnedMesh");
    boolean skin = source != null;
    if (!skin) {
      var list = (List<?>) ItemCpuAssets.field(scene, "staticMeshes");
      if (list.isEmpty()) return;
      source = list.get(0);
    }
    var vertices =
        (VertexBufferObject.VertexArray)
            ItemCpuAssets.field(source, skin ? "vertices" : "verticesUnskinned");
    var indices = (int[]) ItemCpuAssets.field(source, "elements");
    store(mesh, vertices, indices, skin, skin && reverse);
  }

  /** Alternate text importer; any joint remapping has already run before applyToMesh. */
  public static synchronized void captureText(Object source, ModelMesh mesh) {
    textImports++;
    meshes.remove(mesh);
    boolean skin = !(boolean) ItemCpuAssets.field(source, "isStatic");
    store(
        mesh,
        (VertexBufferObject.VertexArray) ItemCpuAssets.field(source, "vertices"),
        (int[]) ItemCpuAssets.field(source, "elements"),
        skin,
        skin && (boolean) ItemCpuAssets.field(source, "reverse"));
  }

  private static void store(
      ModelMesh mesh,
      VertexBufferObject.VertexArray vertices,
      int[] indices,
      boolean skin,
      boolean reverse) {
    long resident = meshes.values().stream().mapToLong(g -> g.mesh.bytes()).sum();
    if ((long) indices.length * STRIDE > Math.min(MAX_UPLOAD, LIMIT - resident))
      throw new IllegalArgumentException("Actor CPU mesh budget");
    Geometry copy =
        decode(
            new Ref(Kind.MESH, "actor-mesh-" + (++sequence), 1), vertices, indices, skin, reverse);
    meshes.put(mesh, copy);
  }

  public static synchronized Geometry get(ModelMesh mesh) {
    return meshes.get(mesh);
  }

  public static synchronized String stats() {
    return "imports=" + imports + " textImports=" + textImports + " resident=" + meshes.size();
  }

  // ModelMesh.clear() only clears its GL buffer and is also called during every upload.
  // Do not attach CPU asset lifetime to it. Reload invalidates above; unloaded keys are weak.
  public static synchronized void clear() {
    meshes.clear();
  }

  public static Geometry decode(
      Ref ref, VertexBufferObject.VertexArray va, int[] indices, boolean skinned, boolean reverse) {
    Objects.requireNonNull(va);
    Objects.requireNonNull(indices);
    if (indices.length == 0
        || indices.length % 3 != 0
        || (long) indices.length * STRIDE > MAX_UPLOAD)
      throw new IllegalArgumentException("Actor index budget");
    int p = va.format.indexOf(VertexArray),
        n = va.format.indexOf(NormalArray),
        uv = va.format.indexOf(TextureCoordArray);
    int w = va.format.indexOf(BlendWeightArray), j = va.format.indexOf(BlendIndexArray);
    if (p < 0 || n < 0 || uv < 0 || (skinned && (w < 0 || j < 0)))
      throw new IllegalArgumentException("Actor vertex layout");
    int uv2 = -1;
    for (int e = uv + 1; e < va.format.getNumElements(); e++)
      if (va.format.getElement(e).type == TextureCoordArray) {
        uv2 = e;
        break;
      }
    var bytes = ByteBuffer.allocate(indices.length * STRIDE).order(ByteOrder.nativeOrder());
    int required = 0;
    for (int t = 0; t < indices.length; t += 3)
      for (int corner = 0; corner < 3; corner++) {
        // bReverse reverses TRIANGLE order, not the winding of a triangle.
        int index = indices[(reverse ? indices.length - 3 - t : t) + corner];
        if (index < 0 || index >= va.numVertices)
          throw new IllegalArgumentException("Actor index outside mesh");
        for (int k = 0; k < 3; k++) bytes.putFloat(va.getElementFloat(index, p, k));
        for (int k = 0; k < 3; k++) bytes.putFloat(va.getElementFloat(index, n, k));
        for (int k = 0; k < 2; k++) bytes.putFloat(va.getElementFloat(index, uv, k));
        for (int k = 0; k < 4; k++) {
          float weight =
              skinned
                  ? va.getElementFloat(index, w, k)
                  : uv2 >= 0 && k < 2 ? va.getElementFloat(index, uv2, k) : 0;
          if (!Float.isFinite(weight) || (skinned && (weight < 0 || weight > 1)))
            throw new IllegalArgumentException("Actor bone weight");
          bytes.putFloat(weight);
        }
        for (int k = 0; k < 4; k++) {
          float joint = skinned ? va.getElementFloat(index, j, k) : 0;
          if (!Float.isFinite(joint) || joint < 0 || joint >= 60 || joint != (int) joint)
            throw new IllegalArgumentException("Actor bone index");
          if (skinned && va.getElementFloat(index, w, k) > 0)
            required = Math.max(required, 1 + (int) joint);
          bytes.putFloat(joint);
        }
      }
    return new Geometry(new Mesh(ref, bytes.flip()), skinned, required);
  }
}
