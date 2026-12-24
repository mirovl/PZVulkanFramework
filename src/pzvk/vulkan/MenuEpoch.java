// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/** The small lock protects publication only. GPU/Win32 work must stay outside it. */
final class MenuEpoch {
  private volatile long revision;

  synchronized long request(boolean menu, Runnable publish) {
    revision = ((revision >>> 1) + 1) * 2 + (menu ? 1 : 0);
    publish.run();
    return revision;
  }

  long revision() {
    return revision;
  }

  boolean menu() {
    return (revision & 1) != 0;
  }

  synchronized boolean publish(long expected, Runnable publish) {
    if (expected != revision || (expected & 1) == 0) return false;
    publish.run();
    return true;
  }
}
