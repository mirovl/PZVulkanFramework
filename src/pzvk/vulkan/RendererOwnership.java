// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/** Must precede any graphics work. */
public final class RendererOwnership {
  public static final String ID = "PZVulkanFramework";

  public static boolean claim() {
    var p = System.getProperties();
    synchronized (p) {
      String owner = p.getProperty("pz.renderer.owner", "");
      if (!owner.isEmpty() && !owner.equals(ID)) return false;
      p.setProperty("pz.renderer.owner", ID);
      p.setProperty("pz.vulkan.framework.enabled", "true");
      return true;
    }
  }

  private RendererOwnership() {}
}
