// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/** Exact stock attached-sprite pass paired with CircleStencil walls. */
final class CutawayAttachedProfile {
  private CutawayAttachedProfile() {}

  static void requireStock(int program) {
    CircleStencilProfile.requireStock(
        program,
        "CutawayAttached",
        "206d6aeeb327a846494203d76be6a029bcbc2c75d8aea24aa9122fcbd640a8cc",
        "0ab2174dc83b14e2e21842fcd1a329bb537d7707af8d9a8d9a287fb235686146");
  }
}
