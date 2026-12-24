// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Bounded observations of exact cutaway-program validation only. These are not timings or GL-query
 * counts for the entire tile adapter or frame.
 */
final class CutawayProfileDiagnostics {
  enum Reason {
    PROGRAM_LAYOUT("program-layout"),
    ATTACHED_COUNT("attached-count"),
    COMPILE_STATUS("compile-status"),
    SOURCE_BOUNDS("source-bounds"),
    STAGE_LAYOUT("stage-layout"),
    SOURCE_MISMATCH("source-mismatch"),
    UNEXPECTED_FAILURE("unexpected-failure");
    final String label;

    Reason(String label) {
      this.label = label;
    }
  }

  private static final class Counters {
    long calls, accepted, rejected, glQueries, sourceBytes, nanos, maxNanos;
    String lastReason = "none";
    final EnumMap<Reason, Long> reasons = new EnumMap<>(Reason.class);
    final EnumSet<Reason> logged = EnumSet.noneOf(Reason.class);
  }

  private static final Map<String, Counters> families = new LinkedHashMap<>();

  static {
    families.put("CircleStencil", new Counters());
    families.put("CutawayAttached", new Counters());
  }

  record Snapshot(
      long calls,
      long accepted,
      long rejected,
      long glQueries,
      long sourceBytes,
      long nanos,
      long maxNanos,
      int loggedReasons,
      String lastReason,
      Map<String, Long> reasons) {}

  private CutawayProfileDiagnostics() {}

  private static Counters family(String name) {
    Counters counters = families.get(name);
    if (counters == null)
      throw new IllegalArgumentException("Unknown cutaway profile family " + name);
    return counters;
  }

  static Sample begin(String family) {
    synchronized (CutawayProfileDiagnostics.class) {
      family(family);
    }
    return new Sample(family);
  }

  static final class Sample {
    final String family;
    final long started = System.nanoTime();
    long queries, bytes;
    Reason reason;
    String detail;
    boolean finished;

    Sample(String family) {
      this.family = family;
    }

    void query() {
      queries++;
    }

    void source(String source) {
      bytes += source.getBytes(StandardCharsets.UTF_8).length;
    }

    UnsupportedOperationException reject(Reason reason, String detail) {
      this.reason = reason;
      this.detail = detail;
      return new UnsupportedOperationException(family + " " + reason.label + ": " + detail);
    }

    void finish(boolean accepted) {
      if (finished) return;
      finished = true;
      complete(this, accepted, Math.max(0, System.nanoTime() - started));
    }
  }

  private static synchronized void complete(Sample sample, boolean accepted, long nanos) {
    Counters counters = family(sample.family);
    counters.calls++;
    counters.glQueries += sample.queries;
    counters.sourceBytes += sample.bytes;
    counters.nanos += nanos;
    counters.maxNanos = Math.max(counters.maxNanos, nanos);
    if (accepted) {
      counters.accepted++;
      return;
    }
    counters.rejected++;
    Reason reason = sample.reason == null ? Reason.UNEXPECTED_FAILURE : sample.reason;
    String detail = sample.detail == null ? "validation did not complete" : sample.detail;
    if (detail.length() > 256) detail = detail.substring(0, 256);
    counters.lastReason = sample.family + " " + reason.label + ": " + detail;
    counters.reasons.merge(reason, 1L, Long::sum);
    // The two known families and fixed reason enum bound this to 14 lines for
    // a process lifetime. Repeated groups still increase the corresponding count.
    if (counters.logged.add(reason))
      System.out.println("[PZVulkanFramework] Cutaway profile fallback: " + counters.lastReason);
  }

  static synchronized Snapshot snapshot(String family) {
    Counters counters = family(family);
    Map<String, Long> reasons = new LinkedHashMap<>();
    for (var entry : counters.reasons.entrySet())
      reasons.put(entry.getKey().label, entry.getValue());
    return new Snapshot(
        counters.calls,
        counters.accepted,
        counters.rejected,
        counters.glQueries,
        counters.sourceBytes,
        counters.nanos,
        counters.maxNanos,
        counters.logged.size(),
        counters.lastReason,
        Collections.unmodifiableMap(reasons));
  }

  static synchronized String stats() {
    long calls = 0, accepted = 0, rejected = 0, queries = 0, bytes = 0, nanos = 0, max = 0;
    Map<String, Map<String, Long>> reasons = new LinkedHashMap<>();
    Map<String, String> last = new LinkedHashMap<>();
    for (String name : families.keySet()) {
      Snapshot value = snapshot(name);
      calls += value.calls;
      accepted += value.accepted;
      rejected += value.rejected;
      queries += value.glQueries;
      bytes += value.sourceBytes;
      nanos += value.nanos;
      max = Math.max(max, value.maxNanos);
      reasons.put(name, value.reasons);
      if (value.rejected > 0) last.put(name, value.lastReason);
    }
    return "cutawayProfileCalls="
        + calls
        + " cutawayProfileAccepted="
        + accepted
        + " cutawayProfileRejected="
        + rejected
        + " cutawayProfileGLQueries="
        + queries
        + " cutawayProfileSourceBytes="
        + bytes
        + " cutawayProfileValidationNanos="
        + nanos
        + " cutawayProfileMaxValidationNanos="
        + max
        + " cutawayProfileReasons="
        + reasons
        + " cutawayProfileLast="
        + last;
  }
}
