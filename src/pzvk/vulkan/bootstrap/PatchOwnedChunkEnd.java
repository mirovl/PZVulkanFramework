// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.iso.fboRenderChunk.FBORenderChunk", methodName = "endRenderThread")
public final class PatchOwnedChunkEnd {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter(@Patch.This zombie.iso.fboRenderChunk.FBORenderChunk chunk) {
    return pzvk.vulkan.OwnedChunks.skipEnd(chunk);
  }
}
