// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.iso.fboRenderChunk.FBORenderChunk", methodName = "beginRenderThread")
public final class PatchTileRevision {
  @Patch.OnEnter
  public static void enter(@Patch.This zombie.iso.fboRenderChunk.FBORenderChunk chunk) {
    pzvk.vulkan.TileBridge.changed(chunk);
  }
}
