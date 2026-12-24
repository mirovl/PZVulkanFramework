// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static pzvk.vulkan.FoundationFrame.*;

import java.nio.*;
import java.util.*;

public class FoundationCpuTest {
  static void require(boolean v, String why) {
    if (!v) throw new AssertionError(why);
  }

  static void rejected(Runnable r) {
    try {
      r.run();
      throw new AssertionError("Bad input accepted");
    } catch (IllegalArgumentException expected) {
    }
  }

  static ByteBuffer quad(float z) {
    ByteBuffer b = ByteBuffer.allocate(6 * STRIDE).order(ByteOrder.nativeOrder());
    float[] x = {-1, 1, 1, -1}, y = {-1, -1, 1, 1};
    for (int i : new int[] {0, 1, 2, 0, 2, 3})
      b.putFloat(x[i])
          .putFloat(y[i])
          .putFloat(z)
          .putFloat(0)
          .putFloat(0)
          .putFloat(1)
          .putFloat((x[i] + 1) / 2)
          .putFloat((y[i] + 1) / 2)
          .putFloat(1)
          .putFloat(0)
          .putFloat(0)
          .putFloat(0)
          .putFloat(0)
          .putFloat(0)
          .putFloat(0)
          .putFloat(0);
    return b.flip();
  }

  public static void main(String[] args) throws Exception {
    var tr = new Ref(Kind.TEXTURE, "decoded/source", 1);
    byte[] pixels = {(byte) 255, 0, 0, (byte) 255};
    var tex = new Texture(tr, 1, 1, false, false, List.of(pixels));
    pixels[0] = 0;
    ByteBuffer b = ByteBuffer.allocate(4);
    tex.copyTo(b);
    require((b.get(0) & 255) == 255, "Texture snapshot is mutable");
    var mr = new Ref(Kind.MESH, "model/source", 1);
    ByteBuffer verts = quad(0);
    var mesh = new Mesh(mr, verts);
    verts.putFloat(0, 100);
    ByteBuffer out = ByteBuffer.allocate(mesh.bytes()).order(ByteOrder.nativeOrder());
    mesh.copyTo(out);
    require(out.getFloat(0) == -1, "Mesh snapshot mutable");
    float[] values = Material.defaults();
    var mat = new Material(values);
    values[992] = 0;
    ByteBuffer u = ByteBuffer.allocate(PARAM_FLOATS * 4).order(ByteOrder.nativeOrder());
    mat.copyTo(u, 0);
    require(u.getFloat(992 * 4) == 1, "Material snapshot mutable");
    rejected(() -> new Ref(Kind.MESH, "", 1));
    rejected(() -> new Texture(tr, 2, 2, false, false, List.of(new byte[4])));
    rejected(() -> new Texture(tr, 1, 1, false, false, List.of(new byte[4], new byte[4])));
    ByteBuffer bad = quad(0);
    bad.putFloat(48, 60);
    rejected(() -> new Mesh(mr, bad));
    bad.putFloat(48, 0).putFloat(4, Float.NaN);
    rejected(() -> new Mesh(mr, bad));
    values[0] = Float.NaN;
    rejected(() -> new Material(values));
    rejected(() -> new Target(new Ref(Kind.TARGET, "target", 1), 0, 2));
    FoundationQueue queue = new FoundationQueue();
    var f = new FoundationFrame(List.of(tex, mesh), List.of());
    List<FoundationQueue.Ticket> tickets = new ArrayList<>();
    Thread producer =
        new Thread(
            () -> {
              for (int i = 0; i < 4; i++) tickets.add(queue.submit(f));
              require(queue.submit(f) == null, "Queue count bound");
            });
    producer.start();
    producer.join();
    require(queue.pending() == 4 && queue.queuedBytes() == 4 * f.uploadBytes, "Queue accounting");
    queue.close();
    require(
        tickets.stream().allMatch(t -> t.status == FoundationQueue.Status.REJECTED),
        "Close abandons tickets");
    FoundationQueue bytesQueue = new FoundationQueue();
    var big = new Texture(tr, 2048, 2048, false, false, List.of(new byte[16 * 1024 * 1024]));
    var bf = new FoundationFrame(List.of(big), List.of());
    require(
        bytesQueue.submit(bf) != null
            && bytesQueue.submit(bf) != null
            && bytesQueue.submit(bf) == null,
        "Queue byte bound");
    bytesQueue.close();
    System.out.println(
        "PASS immutable mesh/texture/material snapshots, mip/bone/range validation, producer"
            + " handoff, queue count/bytes, close cancellation");
  }
}
