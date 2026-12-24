// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;

/** A timeout is not completion and must never authorize freeing queued resources. */
final class GpuCompletion {
  private boolean pending;

  void submitted() {
    pending = true;
  }

  boolean pending() {
    return pending;
  }

  void observed(int result) {
    if (result == VK_SUCCESS) pending = false;
  }

  boolean mayRelease() {
    return !pending;
  }
}
