// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.*;
import java.util.concurrent.*;

/** CPU-only immutable snapshots cross the Lua/render thread boundary. */
public final class EffectRegistry {
  public record Parameter(String name, float value, float min, float max) {}

  public record Definition(
      String modId,
      String id,
      String name,
      String category,
      int order,
      List<String> sources,
      List<Parameter> parameters) {
    public Definition(
        String modId,
        String id,
        String name,
        String category,
        int order,
        String source,
        List<Parameter> parameters) {
      this(modId, id, name, category, order, List.of(source), parameters);
    }

    public String key() {
      return modId + ":" + id;
    }
  }

  public record Pass(String key, List<byte[]> spirv, float[] values, String[] bindings) {
    public Pass(String key, byte[] spirv, float[] values) {
      this(key, List.of(spirv), values, new String[4]);
    }

    public Pass(String key, byte[] spirv, float[] values, String[] bindings) {
      this(key, List.of(spirv), values, bindings);
    }
  }

  public record Status(String key, String category, boolean enabled, String state, String error) {}

  private static final class Entry {
    final String[] bindings = new String[4];
    final Definition def;
    final float[] values = new float[16];
    boolean enabled;
    String state = "registered", error = "";
    List<byte[]> spirv;
    boolean queued;

    Entry(Definition def) {
      this.def = def;
      for (int i = 0; i < def.parameters.size(); i++) values[i] = def.parameters.get(i).value;
    }
  }

  private final Map<String, Entry> entries = new LinkedHashMap<>();
  private final ThreadPoolExecutor compiler =
      new ThreadPoolExecutor(
          1,
          1,
          0L,
          TimeUnit.MILLISECONDS,
          new ArrayBlockingQueue<>(64),
          r -> {
            Thread t = new Thread(r, "PZ Vulkan shader compiler");
            t.setDaemon(true);
            return t;
          });
  private volatile List<Pass> passes = List.of();
  private boolean master = true;
  private long generation;
  private boolean closed;

  public synchronized String register(Definition d) {
    checkId(d.modId);
    checkId(d.id);
    if (d.name == null || d.name.length() > 128)
      throw new IllegalArgumentException("Invalid display name");
    if (!Set.of("effect", "visual_overhaul").contains(d.category))
      throw new IllegalArgumentException("category must be effect or visual_overhaul");
    if (d.sources == null || d.sources.isEmpty() || d.sources.size() > 4)
      throw new IllegalArgumentException("Effect packages need 1..4 passes");
    for (String source : d.sources)
      if (source == null || source.isBlank() || source.length() > 65536)
        throw new IllegalArgumentException("Shader source must contain 1..65536 characters");
    if (d.parameters.size() > 16) throw new IllegalArgumentException("At most 16 parameters");
    Set<String> names = new HashSet<>();
    for (var p : d.parameters) {
      checkId(p.name);
      if (!names.add(p.name)
          || !Float.isFinite(p.value)
          || !Float.isFinite(p.min)
          || !Float.isFinite(p.max)
          || p.min > p.max
          || p.value < p.min
          || p.value > p.max) throw new IllegalArgumentException("Invalid parameter: " + p.name);
    }
    if (closed) throw new IllegalStateException("Registry closed");
    if (entries.containsKey(d.key()))
      throw new IllegalArgumentException("Already registered: " + d.key());
    if (entries.size() >= 64)
      throw new IllegalArgumentException("64-effect registration budget reached");
    entries.put(
        d.key(),
        new Entry(
            new Definition(
                d.modId,
                d.id,
                d.name,
                d.category,
                Math.max(-10000, Math.min(10000, d.order)),
                List.copyOf(d.sources),
                List.copyOf(d.parameters))));
    return d.key();
  }

  private static void checkId(String id) {
    if (id == null || !id.matches("[A-Za-z0-9_.-]{1,96}"))
      throw new IllegalArgumentException("IDs use 1..96 letters, digits, _, . or -");
  }

  private Entry entry(String key) {
    Entry e = entries.get(key);
    if (e == null) throw new IllegalArgumentException("Unknown effect: " + key);
    return e;
  }

  public synchronized void enable(String key, boolean value) {
    Entry e = entry(key);
    if (value && !e.enabled) {
      long active =
          entries.values().stream()
              .filter(
                  x ->
                      x.enabled
                          && !(e.def.category.equals("visual_overhaul")
                              && x.def.category.equals("visual_overhaul")))
              .count();
      if (active >= 8) throw new IllegalArgumentException("At most 8 simultaneous effects");
    }
    if (value && e.def.category.equals("visual_overhaul"))
      for (var x : entries.values())
        if (x != e && x.def.category.equals("visual_overhaul")) x.enabled = false;
    e.enabled = value;
    if (value && e.spirv == null && !e.queued && e.error.isEmpty()) queue(e);
    publish();
  }

  private void queue(Entry e) {
    e.queued = true;
    e.state = "compiling";
    long version = generation;
    try {
      compiler.submit(
          () -> {
            List<byte[]> code = null;
            String error = "";
            try {
              List<byte[]> compiled = new ArrayList<>(e.def.sources.size());
              for (int i = 0; i < e.def.sources.size(); i++)
                compiled.add(EffectCompiler.compile(e.def.key() + "#" + i, e.def.sources.get(i)));
              code = List.copyOf(compiled);
            } catch (Throwable ex) {
              error = ex.getMessage() == null ? ex.toString() : ex.getMessage();
              if (error.length() > 4096) error = error.substring(0, 4096);
            }
            synchronized (this) {
              if (closed || generation != version || entries.get(e.def.key()) != e) return;
              e.queued = false;
              e.spirv = code;
              e.error = error;
              e.state = code == null ? "error" : "ready";
              publish();
            }
          });
    } catch (RejectedExecutionException ex) {
      e.queued = false;
      e.state = "error";
      e.error =
          "Shader compilation queue is full; unregister and register again after pending jobs"
              + " finish";
    }
  }

  public synchronized void bind(String key, int slot, String handle, ResourceRegistry resources) {
    Entry e = entry(key);
    if (slot < 0 || slot > 3) throw new IllegalArgumentException("Binding slot is 0..3");
    if (handle != null) resources.validateBinding(e.def.modId, handle);
    e.bindings[slot] = handle;
    publish();
  }

  public synchronized void parameter(String key, String name, float value) {
    Entry e = entry(key);
    if (!Float.isFinite(value)) throw new IllegalArgumentException("Parameter must be finite");
    for (int i = 0; i < e.def.parameters.size(); i++) {
      var p = e.def.parameters.get(i);
      if (p.name.equals(name)) {
        e.values[i] = Math.max(p.min, Math.min(p.max, value));
        publish();
        return;
      }
    }
    throw new IllegalArgumentException("Unknown parameter: " + name);
  }

  public synchronized void master(boolean enabled) {
    master = enabled;
    publish();
  }

  public synchronized void unregister(String key) {
    entries.remove(key);
    publish();
  }

  public synchronized void unregisterMod(String owner) {
    entries.values().removeIf(e -> e.def.modId.equals(owner));
    publish();
  }

  public synchronized void reset() {
    generation++;
    compiler.getQueue().clear();
    entries.clear();
    passes = List.of();
    master = true;
  }

  public synchronized void fail(String key, String message) {
    Entry e = entries.get(key);
    if (e != null) {
      e.state = "error";
      e.error = message;
      publish();
    }
  }

  public synchronized Status status(String key) {
    var e = entry(key);
    return new Status(key, e.def.category, e.enabled, e.state, e.error);
  }

  public synchronized List<Status> statuses() {
    return entries.keySet().stream().map(this::status).toList();
  }

  public List<Pass> snapshot() {
    return passes;
  }

  private void publish() {
    if (!master) {
      passes = List.of();
      return;
    }
    passes =
        entries.values().stream()
            .filter(e -> e.enabled && e.spirv != null && e.error.isEmpty())
            .sorted(
                Comparator.<Entry>comparingInt(
                        e -> e.def.category.equals("visual_overhaul") ? 0 : 1)
                    .thenComparingInt(e -> e.def.order)
                    .thenComparing(e -> e.def.key()))
            .map(e -> new Pass(e.def.key(), e.spirv, e.values.clone(), e.bindings.clone()))
            .toList();
  }

  public synchronized void close() {
    closed = true;
    generation++;
    entries.clear();
    passes = List.of();
    compiler.shutdownNow();
  }
}
