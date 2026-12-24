// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.Locale;

/** Fixed-memory frame-gap histogram; no allocations, sorting or file access per frame. */
public final class FramePacing {
  public static final class Histogram {
    final long[] buckets = new long[2001];
    long count, total, max, over33, over100;

    public void add(long ns) {
      if (ns < 0) return;
      count++;
      total += ns;
      max = Math.max(max, ns);
      if (ns > 33_333_333) over33++;
      if (ns > 100_000_000) over100++;
      buckets[(int) Math.min(2000, (ns + 499999) / 500000)]++;
    }

    public double percentile(double fraction) {
      if (count == 0) return 0;
      long goal = (long) Math.ceil(count * fraction), seen = 0;
      for (int i = 0; i < buckets.length; i++) {
        seen += buckets[i];
        if (seen >= goal) return i == 2000 ? max / 1e6 : i * .5;
      }
      return max / 1e6;
    }

    public String summary() {
      return String.format(
          Locale.ROOT,
          "n=%d fps=%.2f meanMs=%.3f p95UpperMs=%.1f p99UpperMs=%.1f maxMs=%.3f over33=%d"
              + " over100=%d",
          count,
          total == 0 ? 0 : count * 1e9 / total,
          count == 0 ? 0 : total / 1e6 / count,
          percentile(.95),
          percentile(.99),
          max / 1e6,
          over33,
          over100);
    }
  }

  private static final Histogram cold = new Histogram(), steady = new Histogram();
  private static long last, start, report;
  private static boolean active;

  public static void tick(boolean world) {
    long now = System.nanoTime();
    if (!world) {
      last = 0;
      return;
    }
    if (start == 0) {
      start = now;
      report = now;
    }
    if (last != 0) {
      long ns = now - last;
      (now - start < 5_000_000_000L ? cold : steady).add(ns);
    }
    last = now;
    active = true;
    if (now - report > 10_000_000_000L) {
      report = now;
      MenuBridge.log("FRAME PACING steady " + steady.summary());
    }
  }

  public static String status() {
    return steady.summary();
  }

  public static void close() {
    var context = ModelInterop.sharedContext();
    if (context != null)
      MenuBridge.log(
          "MODEL CACHE budgetMiB="
              + (context.targetBudget / 1048576)
              + " reservedMiB="
              + (context.reservedBytes / 1048576)
              + " retired="
              + context.retired
              + " busy="
              + context.busy
              + " slots="
              + context.slots.size());
    if (active) {
      MenuBridge.log("FRAME PACING cold " + cold.summary());
      MenuBridge.log("FRAME PACING steady " + steady.summary());
    }
    active = false;
    last = 0;
  }
}
