// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.FoundationFrame.*;

import java.nio.*;
import java.nio.file.*;
import java.util.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** GPU oracle is test-only. No OpenGL context, game renderer, interop handle or framebuffer. */
public final class FoundationGpuTest {
  static final Ref WHITE = new Ref(Kind.TEXTURE, "white", 1),
      MESH = new Ref(Kind.MESH, "quad", 1),
      A = new Ref(Kind.TARGET, "a", 1),
      B = new Ref(Kind.TARGET, "b", 1);

  static void require(boolean v, String why) {
    if (!v) throw new AssertionError(why);
  }

  static Material mat(float r, float g, float b, float a) {
    float[] f = Material.defaults();
    f[992] = r;
    f[993] = g;
    f[994] = b;
    f[995] = a;
    f[1046] = 1;
    return new Material(f);
  }

  static Draw draw(Ref mesh, Ref tex, Material m, State state) {
    return new Draw(mesh, tex, 0, 6, m, state);
  }

  static Pass pass(Ref target, Draw... draws) {
    return new Pass(target, List.of(draws));
  }

  static FoundationQueue.Ticket send(FoundationDevice d, FoundationQueue q, FoundationFrame f) {
    var t = q.submit(f);
    require(t != null, "Unexpected queue overflow");
    long until = System.nanoTime() + 5_000_000_000L;
    while (t.status == FoundationQueue.Status.QUEUED) {
      d.pump();
      if (System.nanoTime() > until) throw new AssertionError("pump timeout");
    }
    return t;
  }

  static void done(FoundationDevice d, FoundationQueue.Ticket t) {
    d.awaitIdle();
    require(t.status == FoundationQueue.Status.COMPLETE, "Submission failed: " + t.error);
  }

  static byte[] read(FoundationDevice d, Ref ref) {
    return FoundationReadback.packed(d, ref);
  }

  // Packed test buffer below assumes four depth bytes and a stencil plane.
  // Reject D16/unknown formats BEFORE waiting, allocating, or recording GPU work.
  static void requirePackedDepthStencil(int format) {
    if (format != VK_FORMAT_D32_SFLOAT_S8_UINT && format != VK_FORMAT_D24_UNORM_S8_UINT)
      throw new IllegalArgumentException(
          "Packed depth/stencil oracle does not support format " + format);
  }

  static void pixel(byte[] data, int w, int x, int y, int r, int g, int b, int a) {
    int at = (y * w + x) * 4;
    int[] expected = {r, g, b, a};
    for (int i = 0; i < 4; i++)
      require(
          Math.abs((data[at + i] & 255) - expected[i]) <= 2,
          "Pixel "
              + x
              + ","
              + y
              + " channel "
              + i
              + " = "
              + (data[at + i] & 255)
              + " expected "
              + expected[i]);
  }

  static void depth(byte[] data, int w, int h, int x, int y, float expected, int format) {
    var b = ByteBuffer.wrap(data).order(ByteOrder.nativeOrder());
    int at = w * h * 4 + (y * w + x) * 4;
    float v =
        format == VK_FORMAT_D32_SFLOAT_S8_UINT
            ? b.getFloat(at)
            : (b.getInt(at) & 0xffffff) / 16777215f;
    require(Math.abs(v - expected) < .0001f, "Depth=" + v + " expected=" + expected);
  }

  public static void main(String[] args) throws Exception {
    ItemMigrationSafety.requireGpuAllowed();

    try (var q = new FoundationQueue();
        var d = new FoundationDevice(q)) {
      System.out.println(
          "Independent Vulkan device: " + d.name() + "; no window/context/interop; standalone");
      var texture = new Texture(WHITE, 1, 1, false, false, List.of(new byte[] {-1, -1, -1, -1}));
      var near = new Ref(Kind.MESH, "near", 1);
      var far = new Ref(Kind.MESH, "far", 1);
      var initial =
          new FoundationFrame(
              List.of(
                  texture,
                  new Mesh(MESH, FoundationCpuTest.quad(0)),
                  new Mesh(near, FoundationCpuTest.quad(-.6f)),
                  new Mesh(far, FoundationCpuTest.quad(.6f)),
                  new Target(A, 64, 48),
                  new Target(B, 64, 48)),
              List.of(
                  pass(
                      A,
                      draw(near, WHITE, mat(0, 1, 0, 1), State.OPAQUE),
                      draw(far, WHITE, mat(1, 0, 0, 1), State.OPAQUE)),
                  pass(B, draw(MESH, A, mat(1, 1, 1, 1), State.OPAQUE))));
      done(d, send(d, q, initial));
      byte[] rgba = read(d, A);
      pixel(rgba, 64, 32, 24, 0, 255, 0, 255);
      depth(rgba, 64, 48, 32, 24, .2f, d.raster.depthFormat);
      pixel(read(d, B), 64, 32, 24, 0, 255, 0, 255);
      System.out.println(
          "PASS cold CPU mesh/texture upload, depth occlusion, Vulkan target -> texture -> second"
              + " pass");
      // Persistent images can be reused without another model pass.
      done(
          d,
          send(
              d,
              q,
              new FoundationFrame(
                  List.of(), List.of(pass(B, draw(MESH, A, mat(1, 1, 1, 1), State.OPAQUE))))));
      pixel(read(d, B), 64, 30, 20, 0, 255, 0, 255);
      // Distinct texture generations and destination resize while prior work is submitted.
      Ref old = WHITE;
      long initialBytes = d.stats().bytes();
      for (int gen = 2; gen <= 26; gen++) {
        Ref tex = new Ref(Kind.TEXTURE, "white", gen);
        int size = gen % 2 == 0 ? 65 : 64;
        var target = new Ref(Kind.TARGET, "a", gen);
        byte[] px = gen % 2 == 0 ? new byte[] {-1, 0, 0, -1} : new byte[] {0, 0, -1, -1};
        var t =
            send(
                d,
                q,
                new FoundationFrame(
                    List.of(
                        new Texture(tex, 1, 1, false, false, List.of(px)),
                        new Target(target, size, 48)),
                    List.of(pass(target, draw(MESH, tex, mat(1, 1, 1, 1), State.OPAQUE)))));
        if (gen % 2 == 0) {
          done(d, t);
          pixel(read(d, target), size, 32, 24, 255, 0, 0, 255);
        }
        old = tex;
      }
      d.awaitIdle();
      require(d.stats().maxOutstanding() == 2, "Two frame slots not exercised");
      require(d.stats().retired() == 0, "Retirement leak");
      require(d.stats().bytes() < initialBytes + 2 * 1024 * 1024, "Resize memory growth");
      Ref a = new Ref(Kind.TARGET, "a", 26), tex = old;
      // Invalid transaction must preserve the live registry and its resource generations.
      long before = d.stats().bytes();
      var invalid =
          send(
              d,
              q,
              new FoundationFrame(
                  List.of(new Texture(tex, 1, 1, false, false, List.of(new byte[4]))), List.of()));
      require(invalid.status == FoundationQueue.Status.REJECTED, "Stale generation accepted");
      require(d.stats().bytes() == before, "Rejected transaction changed allocations");
      var huge =
          send(
              d,
              q,
              new FoundationFrame(
                  List.of(
                      new Target(new Ref(Kind.TARGET, "oversize", 1), 4096, 4096),
                      new Target(new Ref(Kind.TARGET, "oversize2", 1), 4096, 4096)),
                  List.of()));
      require(huge.status == FoundationQueue.Status.REJECTED, "GPU budget not enforced");
      require(d.stats().bytes() == before, "Failed allocation leaked");
      var feedback =
          send(
              d,
              q,
              new FoundationFrame(
                  List.of(), List.of(pass(a, draw(MESH, a, mat(1, 1, 1, 1), State.OPAQUE)))));
      require(feedback.status == FoundationQueue.Status.REJECTED, "Target feedback accepted");
      System.out.println(
          "PASS resource generations, alternating resize, in-flight replacement, bounded"
              + " allocations, transactional rejection");
      // Shader pose comes directly from immutable CPU palette, no uniform readback.
      float[] skin = Material.defaults();
      skin[1043] = 1;
      skin[32 + 12] = 1;
      skin[1046] = 1;
      skin[992] = skin[994] = 0;
      Ref green = new Ref(Kind.TEXTURE, "white-again", 1);
      done(
          d,
          send(
              d,
              q,
              new FoundationFrame(
                  List.of(
                      new Texture(green, 1, 1, false, false, List.of(new byte[] {-1, -1, -1, -1}))),
                  List.of(pass(B, draw(MESH, green, new Material(skin), State.OPAQUE))))));
      byte[] pose = read(d, B);
      pixel(pose, 64, 8, 24, 0, 0, 0, 0);
      pixel(pose, 64, 48, 24, 0, 255, 0, 255);
      // Stencil writes and subsequent tests, then premultiplied alpha composition.
      var stencilWrite = new State(false, true, true, Stencil.WRITE_ONE);
      var stencilTest = new State(false, true, true, Stencil.TEST_ONE);
      done(
          d,
          send(
              d,
              q,
              new FoundationFrame(
                  List.of(),
                  List.of(
                      pass(
                          B,
                          draw(MESH, green, new Material(skin), stencilWrite),
                          draw(near, green, mat(0, 0, 1, 1), stencilTest))))));
      byte[] stencil = read(d, B);
      pixel(stencil, 64, 8, 24, 0, 0, 0, 0);
      pixel(stencil, 64, 48, 24, 0, 0, 255, 255);
      require(stencil[64 * 48 * 8 + 24 * 64 + 48] == 1, "Stencil attachment");
      done(
          d,
          send(
              d,
              q,
              new FoundationFrame(
                  List.of(),
                  List.of(
                      pass(
                          B,
                          draw(far, green, mat(1, 0, 0, 1), State.OPAQUE),
                          draw(
                              near,
                              green,
                              mat(0, 1, 0, .5f),
                              new State(true, true, false, Stencil.OFF)))))));
      pixel(read(d, B), 64, 32, 24, 127, 128, 0, 255);
      // Mip chain: a 64x64 image minified to 1x1 must sample the supplied final red mip.
      Ref mip = new Ref(Kind.TEXTURE, "mips", 1), tiny = new Ref(Kind.TARGET, "tiny", 1);
      List<byte[]> levels = new ArrayList<>();
      for (int n = 64; n >= 1; n /= 2) {
        byte[] pixels = new byte[n * n * 4];
        for (int i = 0; i < pixels.length; i += 4) {
          pixels[i] = (byte) (n == 1 ? 255 : 0);
          pixels[i + 2] = (byte) (n == 1 ? 0 : 255);
          pixels[i + 3] = -1;
        }
        levels.add(pixels);
      }
      done(
          d,
          send(
              d,
              q,
              new FoundationFrame(
                  List.of(new Texture(mip, 64, 64, false, false, levels), new Target(tiny, 1, 1)),
                  List.of(pass(tiny, draw(MESH, mip, mat(1, 1, 1, 1), State.OPAQUE))))));
      pixel(read(d, tiny), 1, 0, 0, 255, 0, 0, 255);
      System.out.println("PASS CPU pose/skinning, stencil, transparency and explicit mip chain");
      // Cross-thread producer is legal; GPU ownership cannot move to that thread.
      Throwable[] error = {null};
      Thread thread =
          new Thread(
              () -> {
                try {
                  d.stats();
                } catch (Throwable e) {
                  error[0] = e;
                }
              });
      thread.start();
      thread.join();
      require(error[0] instanceof IllegalStateException, "Owner-thread check");
      var pending =
          send(
              d,
              q,
              new FoundationFrame(
                  List.of(), List.of(pass(B, draw(MESH, green, mat(1, 1, 1, 1), State.OPAQUE)))));
      List<Change> deletes =
          d.resources.values().stream().map(r -> (Change) new Delete(r.ref())).toList();
      var deletion = send(d, q, new FoundationFrame(deletes, List.of()));
      require(
          pending.status == FoundationQueue.Status.SUBMITTED && d.stats().retired() >= 3,
          "In-flight deletion was not retained");
      done(d, deletion);
      require(
          pending.status == FoundationQueue.Status.COMPLETE
              && d.stats().live() == 0
              && d.stats().retired() == 0,
          "Resources not released after fence");
      System.out.println("PASS all resources deleted, owner enforced, stats=" + d.stats());
    }
    var q = new FoundationQueue();
    var d = new FoundationDevice(q);
    var pending =
        send(
            d,
            q,
            new FoundationFrame(
                List.of(
                    new Texture(WHITE, 1, 1, false, false, List.of(new byte[] {-1, -1, -1, -1})),
                    new Mesh(MESH, FoundationCpuTest.quad(0)),
                    new Target(A, 32, 32)),
                List.of(pass(A, draw(MESH, WHITE, mat(1, 1, 1, 1), State.OPAQUE)))));
    require(pending.status == FoundationQueue.Status.SUBMITTED, "Shutdown fixture not in flight");
    d.close();
    require(
        pending.status == FoundationQueue.Status.COMPLETE && d.allocated == 0,
        "Shutdown allocation leak");
    d.close();
    System.out.println(
        "PASS shutdown with submitted frame, all allocations freed, idempotent close");
    System.out.println("FOUNDATION GPU PASS");
  }
}
