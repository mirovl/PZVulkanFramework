// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.bootstrap;

import me.zed_0xff.zombie_buddy.Patch;

@Patch(className = "zombie.iso.fboRenderChunk.FBORenderChunk", methodName = "beginRenderThread")
public final class PatchOwnedChunkBegin {
  @Patch.OnEnter(skipOn = true)
  public static boolean enter(
      @Patch.This zombie.iso.fboRenderChunk.FBORenderChunk chunk,
      @Patch.Argument(0) boolean clear) {
    return pzvk.vulkan.OwnedChunks.begin(chunk, clear);
  }
}
