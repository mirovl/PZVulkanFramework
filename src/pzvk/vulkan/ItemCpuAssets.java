// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;
import static zombie.core.skinnedmodel.model.VertexBufferObject.VertexType.*;

import java.lang.reflect.*;
import java.nio.*;
import java.util.*;
import zombie.core.skinnedmodel.model.*;

/** Snapshot the game's decoded mesh before applyToMesh queues its GL upload. */
public final class ItemCpuAssets {
  static final Map<ModelMesh, Mesh> meshes = new WeakHashMap<>();
  static long sequence, captures, misses;
  static int bytes;
  static final int LIMIT = 64 * 1024 * 1024;

  private ItemCpuAssets() {}

  static Object field(Object o, String name) {
    try {
      Field f = o.getClass().getDeclaredField(name);
      f.setAccessible(true);
      return f.get(o);
    } catch (ReflectiveOperationException e) {
      throw new IllegalArgumentException(
          "Game contract: " + o.getClass().getName() + "." + name, e);
    }
  }

  static void set(Object o, String name, Object value) {
    try {
      Field f = o.getClass().getDeclaredField(name);
      f.setAccessible(true);
      f.set(o, value);
    } catch (ReflectiveOperationException e) {
      throw new IllegalArgumentException(e);
    }
  }

  static Object call(Object o, String name, Class<?>[] types, Object... args) {
    try {
      Method m = o.getClass().getDeclaredMethod(name, types);
      m.setAccessible(true);
      return m.invoke(o, args);
    } catch (ReflectiveOperationException e) {
      throw new IllegalArgumentException("Game contract: " + name, e);
    }
  }

  public static synchronized void capture(Object processed, ModelMesh mesh) {
    // applyToMesh clears these arrays, so copy on entry, not after upload.
    meshes.remove(mesh);
    recount();
    var list = (List<?>) field(processed, "staticMeshes");
    if (list.isEmpty()) return;
    Object source = list.get(0);
    var va = (VertexBufferObject.VertexArray) field(source, "verticesUnskinned");
    var indices = (int[]) field(source, "elements");
    if ((long) indices.length * STRIDE > Math.min(MAX_UPLOAD, LIMIT - bytes)) {
      misses++;
      return;
    }
    Mesh snapshot = decode(new Ref(Kind.MESH, "game-static-" + (++sequence), 1), va, indices);
    meshes.put(mesh, snapshot);
    bytes += snapshot.bytes();
    captures++;
  }

  static synchronized Mesh get(ModelMesh mesh) {
    return meshes.get(mesh);
  }

  static synchronized void clear() {
    meshes.clear();
    bytes = 0;
  }

  static void recount() {
    bytes = meshes.values().stream().mapToInt(Mesh::bytes).sum();
  }

  public static Mesh decode(Ref id, VertexBufferObject.VertexArray va, int[] indices) {
    if (indices.length == 0
        || indices.length % 3 != 0
        || (long) indices.length * STRIDE > MAX_UPLOAD)
      throw new IllegalArgumentException("Mesh index budget");
    int p = va.format.indexOf(VertexArray),
        n = va.format.indexOf(NormalArray),
        uv = va.format.indexOf(TextureCoordArray);
    if (p < 0 || n < 0 || uv < 0)
      throw new IllegalArgumentException("Static vertex layout unsupported");
    var b = ByteBuffer.allocate(indices.length * STRIDE).order(ByteOrder.nativeOrder());
    for (int index : indices) {
      if (index < 0 || index >= va.numVertices)
        throw new IllegalArgumentException("Index outside CPU mesh");
      for (int k = 0; k < 3; k++) b.putFloat(va.getElementFloat(index, p, k));
      for (int k = 0; k < 3; k++) b.putFloat(va.getElementFloat(index, n, k));
      for (int k = 0; k < 2; k++) b.putFloat(va.getElementFloat(index, uv, k));
      for (int k = 0; k < 8; k++) b.putFloat(0);
    }
    return new Mesh(id, b.flip());
  }
}
