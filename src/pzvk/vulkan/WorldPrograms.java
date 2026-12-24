// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.util.*;
import java.util.concurrent.*;
import org.lwjgl.system.*;

/**
 * Bounded, asynchronous translation of installed shaders. Private original-coordinate Vulkan
 * consumer only.
 */
public final class WorldPrograms {
  private static final ThreadLocal<Boolean> compiling = ThreadLocal.withInitial(() -> false);
  private static final Set<NativeModelProgram> owned =
      Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
  private static final Set<NativeModelProgram> rawExtraUv =
      Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));

  static boolean rawExtraUv(NativeModelProgram p) {
    return p != null && rawExtraUv.contains(p);
  }

  private record Key(int id, int dialect) {}

  private static final Map<Key, CompletableFuture<NativeModelProgram>> jobs = new HashMap<>();
  private static final AsyncCompiler compiler = new AsyncCompiler();

  /**
   * CPU-only lifecycle. Close detaches the worker immediately; an old native compilation may
   * finish, but can never publish into the next generation.
   */
  static final class AsyncCompiler {
    private long generation;
    private ExecutorService worker;
    private final Set<CompletableFuture<?>> pending = new HashSet<>();

    synchronized long epoch() {
      return generation;
    }

    synchronized boolean current(long epoch) {
      return epoch == generation;
    }

    synchronized boolean publish(long epoch, Runnable commit) {
      if (epoch != generation) return false;
      commit.run();
      return true;
    }

    synchronized <T> CompletableFuture<T> submit(long epoch, java.util.function.Supplier<T> task) {
      if (epoch != generation) throw new CancellationException("World compiler generation changed");
      if (worker == null)
        worker =
            Executors.newSingleThreadExecutor(
                r -> {
                  var t = new Thread(r, "PZ owned world shaders");
                  t.setDaemon(true);
                  return t;
                });
      var future =
          CompletableFuture.supplyAsync(
              () -> {
                if (!current(epoch))
                  throw new CancellationException("World compiler generation changed");
                T value = task.get();
                if (!current(epoch))
                  throw new CancellationException("World compiler generation changed");
                return value;
              },
              worker);
      pending.add(future);
      future.whenComplete(
          (value, error) -> {
            synchronized (this) {
              pending.remove(future);
            }
          });
      return future;
    }

    synchronized void close(Runnable clear) {
      generation++;
      var previous = worker;
      worker = null;
      for (var future : new ArrayList<>(pending)) future.cancel(false);
      pending.clear();
      try {
        clear.run();
      } finally {
        if (previous != null) previous.shutdownNow();
      }
    }
  }

  public static String converted(String source, boolean vertex) {
    if (!compiling.get()) return source;
    if (!vertex) {
      WorldD24FloatPrograms.capture(source);
      return source;
    }
    String old = "gl_Position.z=(gl_Position.z+gl_Position.w)*0.5;";
    int at = source.lastIndexOf(old);
    if (at < 0) throw new IllegalArgumentException("World shader clip wrapper changed");
    source = source.substring(0, at) + source.substring(at + old.length());
    if (source.contains("ModelViewProjection")
        && (source.contains("targetDepth") && source.contains("transform")
            || source.contains("userDepth"))) {
      // Match the installed native static matrix/vector evaluation, as the actor producer does.
      source =
          source.replaceAll(
              "ModelViewProjection\\s*\\*\\s*transform\\s*\\*\\s*position\\b",
              "_pzWorldVector(ModelViewProjection,_pzWorldVector(transform,position))");
      source =
          source.replaceAll("transform\\s*\\*\\s*normal\\b", "_pzWorldVector(transform,normal)");
      source =
          source.replaceAll(
              "ModelViewProjection\\s*\\*\\s*vec4\\(vertex\\.xyz,\\s*1\\)",
              "_pzWorldVector(ModelViewProjection,vec4(vertex.xyz,1))");
      source = source.replaceAll("\\bfloat\\s+clip\\s*=", "precise float clip =");
      int main = source.indexOf("void _pzOriginalMain");
      if (main < 0) throw new IllegalArgumentException("World static main absent");
      source =
          source.substring(0, main)
              + "vec4 _pzWorldVector(mat4 m,vec4 v){precise vec4"
              + " r=m[0]*v.x;r=fma(m[1],vec4(v.y),r);r=fma(m[2],vec4(v.z),r);return"
              + " fma(m[3],vec4(v.w),r); }\n"
              + source.substring(main);
    }
    return source;
  }

  // The stock GLSL120 tree outline names a sampler parameter `texture`, colliding with the modern
  // texture() builtin.
  static String fragment(String source) {
    source = WorldFogShader.coordinates(source);
    if (!source.matches("(?s).*vec4\\s+outline\\s*\\(\\s*sampler2D\\s+texture\\b.*")) return source;
    return source
        .replaceAll("\\bsampler2D\\s+texture\\b", "sampler2D _pzWorldOutlineTexture")
        .replaceAll("\\btexture\\s*,", "_pzWorldOutlineTexture,");
  }

  static boolean owns(NativeModelProgram p) {
    return p != null && owned.contains(p);
  }

  static NativeModelProgram compile(String v, String f) {
    return compile(v, f, compiler.epoch(), false);
  }

  private static NativeModelProgram compile(String v, String f, long epoch, boolean extraUv) {
    if (!compiler.publish(
        epoch,
        () -> {
          if (owned.size() >= 64)
            throw new IllegalArgumentException("Owned program lifetime budget");
        })) throw new CancellationException("World compiler generation changed");
    compiling.set(true);
    WorldD24FloatPrograms.begin();
    try {
      var p = NativeModelProgram.compile(v, fragment(f));
      if (p.instanced || p.samplerTypes.stream().anyMatch(t -> !t.equals("sampler2D")))
        throw new IllegalArgumentException("World shader instance/array source");
      if (!compiler.publish(
          epoch,
          () -> {
            if (owned.size() >= 64)
              throw new IllegalArgumentException("Owned program lifetime budget");
            owned.add(p);
            if (extraUv) rawExtraUv.add(p);
          })) throw new CancellationException("World compiler generation changed");
      WorldD24FloatPrograms.compiled(p);
      return p;
    } finally {
      WorldD24FloatPrograms.end();
      compiling.remove();
    }
  }

  static NativeModelProgram get(int program, boolean vbo) {
    return get(program, vbo ? 1 : 0);
  }

  static NativeModelProgram sprite(int program) {
    return get(program, 2);
  }

  static NativeModelProgram water(int program) {
    return get(program, 3);
  }

  static NativeModelProgram specialSprite(int program) {
    return get(program, 4);
  }

  private static NativeModelProgram get(int program, int dialect) {
    var key = new Key(program, dialect);
    CompletableFuture<NativeModelProgram> job;
    long epoch;
    synchronized (compiler) {
      epoch = compiler.epoch();
      job = jobs.get(key);
      if (job == null && jobs.size() >= 32)
        throw new IllegalArgumentException("World shader count budget");
    }
    if (job == null) {
      var vert = new ArrayList<String>();
      var frag = new ArrayList<String>();
      try (var s = MemoryStack.stackPush()) {
        var n = s.ints(0);
        var shaders = s.mallocInt(16);
        glGetAttachedShaders(program, n, shaders);
        for (int i = 0; i < n.get(0); i++) {
          int id = shaders.get(i), type = glGetShaderi(id, GL_SHADER_TYPE);
          if (type == GL_VERTEX_SHADER) vert.add(glGetShaderSource(id));
          else if (type == GL_FRAGMENT_SHADER) frag.add(glGetShaderSource(id));
          else throw new IllegalArgumentException("World shader stage");
        }
      }
      if (vert.isEmpty() || frag.isEmpty())
        throw new IllegalArgumentException("World shader source absent");
      WorldSpecialSprites.Family special = null;
      if (dialect == 4) {
        var shader = zombie.core.opengl.ShaderPrograms.getInstance().getProgramByID(program);
        special = WorldSpecialSprites.family(shader == null ? null : shader.getName());
        if (special == null) throw new IllegalArgumentException("Unknown special sprite program");
      }
      final var specialFamily = special;
      synchronized (compiler) {
        if (!compiler.current(epoch))
          throw new CancellationException("World compiler generation changed");
        job = jobs.get(key);
        if (job == null) {
          if (jobs.size() >= 32) throw new IllegalArgumentException("World shader count budget");
          job =
              compiler.submit(
                  epoch,
                  () -> {
                    String v = NativeModelProgram.units(vert, 0),
                        f = NativeModelProgram.units(frag, 1);
                    if (dialect == 1) v = vbo(v);
                    else if (dialect == 2) v = spriteVertex(v);
                    else if (dialect == 3) {
                      v = WorldWaterShader.vertex(v);
                      f = WorldWaterShader.fragment(f);
                    } else if (dialect == 4) {
                      v = WorldSpecialSprites.vertex(v, specialFamily);
                      f = WorldSpecialSprites.fragment(f);
                    }
                    return compile(v, f, epoch, dialect == 4);
                  });
          jobs.put(key, job);
        }
      }
    }
    if (!job.isDone()) throw new IllegalArgumentException("World shader compiling");
    try {
      var result = job.join();
      if (!compiler.current(epoch) || !owns(result))
        throw new CancellationException("World compiler generation changed");
      return result;
    } catch (CompletionException e) {
      throw new IllegalArgumentException("World shader rejected: " + e.getCause().getMessage());
    }
  }

  static String spriteVertex(String v) {
    return v.replaceAll("\\bvPos\\b", "vertex")
        .replaceAll("\\bvUV\\b", "uv")
        .replaceAll("\\bvCol\\b", "boneWeights");
  }

  static String vbo(String v) {
    v =
        v.replaceAll("\\bin\\s+float\\s+aDepth\\s*;", "in vec3 normal;")
            .replaceAll("\\baDepth\\b", "normal.x");
    return v.replaceAll("\\baPosition\\b", "vertex")
        .replaceAll("\\baColor\\b", "boneWeights")
        .replaceAll("\\baUV1\\b", "uv");
  }

  public static void reloading(zombie.core.opengl.ShaderProgram shader) {
    deleted((int) ItemCpuAssets.field(shader, "shaderId"));
  }

  public static void deleted(int program) {
    if (OwnedWorldSession.enabled()) ActorBatchSession.boundary("shader deletion");
    synchronized (compiler) {
      jobs.keySet().removeIf(k -> k.id == program);
    }
  }

  static void close() {
    compiler.close(
        () -> {
          WorldD24FloatPrograms.close();
          jobs.clear();
          owned.clear();
          rawExtraUv.clear();
        });
  }
}
