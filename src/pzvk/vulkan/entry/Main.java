// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.entry;

import pzvk.vulkan.*;
import zombie.core.Core;

/**
 * Isolated entry package. ZombieBuddy scans it automatically, even when the version gate declines.
 */
public final class Main {
  private Main() {}

  public static void main(String[] args) {
    try {
      String version = Core.getInstance().getVersionNumber();
      String revision = Core.getGitRevisionString();
      if (!"42.23.0".equals(version) || !"bda9fe80f6".equals(revision)) {
        System.err.println(
            "[PZVulkanFramework] Unsupported game "
                + version
                + " "
                + revision
                + ". Keeping the stock renderer.");
        return;
      }
      VulkanRuntime.configure();
      PatchDiscovery.install("pzvk.vulkan.bootstrap");
      MenuBridge.load();
      Stage3Runtime.load();
    } catch (Exception | LinkageError failure) {
      System.err.println("[PZVulkanFramework] Startup failed: " + failure);
    }
  }
}
