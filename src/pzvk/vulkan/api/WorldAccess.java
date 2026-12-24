// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.api;

/**
 * Lua API v3 world/history diagnostics. Capabilities are honest about the live Windows effect path.
 */
public final class WorldAccess {
  public record Capabilities(
      boolean worldColor,
      boolean worldDepth,
      boolean frameHistory,
      boolean multiPass,
      boolean managedBatches,
      String detail) {}

  public record Diagnostics(
      Capabilities capabilities,
      String effects,
      pzvk.vulkan.VulkanAssets.Status assets,
      long historyFrames,
      boolean historyReady) {}

  public static Capabilities capabilities() {
    boolean windows = System.getProperty("os.name", "").startsWith("Windows");
    String detail =
        windows
            ? "0.11: world color/depth sampled from the post-composition destination FBO on the"
                  + " Windows effect path; one-frame history; multi-pass packages; modId-owned"
                  + " batches"
            : "0.11: world color/depth/history require the Windows effect transport; managed"
                  + " resources still register on other platforms";
    return new Capabilities(windows, windows, windows, true, true, detail);
  }

  public static Diagnostics diagnostics() {
    return new Diagnostics(
        capabilities(),
        pzvk.vulkan.Effects.status(),
        pzvk.vulkan.VulkanAssets.status(),
        1L,
        pzvk.vulkan.Effects.historyReady());
  }

  private WorldAccess() {}
}
