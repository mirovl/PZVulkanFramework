// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.*;

/** Bounded producer -> render-owner handoff. Overflow is explicit, never unbounded latency. */
public final class FoundationQueue implements AutoCloseable {
  public enum Status {
    QUEUED,
    SUBMITTED,
    COMPLETE,
    REJECTED
  }

  public static final class Ticket {
    public volatile Status status = Status.QUEUED;
    public volatile long serial;
    public volatile String error;

    void reject(Throwable e) {
      error = e.toString();
      status = Status.REJECTED;
    }
  }

  record Job(FoundationFrame frame, Ticket ticket) {}

  private final ArrayDeque<Job> jobs = new ArrayDeque<>();
  private int bytes;
  private boolean closed;

  public synchronized Ticket submit(FoundationFrame frame) {
    Objects.requireNonNull(frame);
    if (closed) throw new IllegalStateException("Queue closed");
    if (jobs.size() >= 4 || bytes + (long) frame.uploadBytes > 32L * 1024 * 1024) return null;
    Ticket t = new Ticket();
    jobs.add(new Job(frame, t));
    bytes += frame.uploadBytes;
    return t;
  }

  synchronized Job take() {
    Job j = jobs.poll();
    if (j != null) bytes -= j.frame.uploadBytes;
    return j;
  }

  public synchronized int pending() {
    return jobs.size();
  }

  public synchronized int queuedBytes() {
    return bytes;
  }

  public synchronized void close() {
    closed = true;
    while (!jobs.isEmpty())
      jobs.remove().ticket.reject(new IllegalStateException("Queue closed before submission"));
    bytes = 0;
  }
}
