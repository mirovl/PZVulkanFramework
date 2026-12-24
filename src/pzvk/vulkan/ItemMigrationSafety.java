// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/** Standalone GPU checks require explicit Vulkan validation outside the active renderer. */
public final class ItemMigrationSafety {
  private ItemMigrationSafety() {}

  public static boolean quarantined() {
    if (Stage3Runtime.appearanceAllowed()) return false;
    String layers = System.getenv("VK_INSTANCE_LAYERS");
    return !Boolean.getBoolean("pz.vulkan.stage3Validation")
        || layers == null
        || !layers.contains("VK_LAYER_KHRONOS_validation");
  }

  public static void requireGpuAllowed() {
    if (quarantined())
      throw new IllegalStateException(
          "Stage 3 GPU execution requires the isolated validation runner");
  }
}
