// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.vulkan.VK10.*;

import org.lwjgl.vulkan.*;

/**
 * One Vulkan destination and command stream for interleaved resident world and actors. Destination
 * transport/presentation is deliberately outside this consumer.
 */
final class WorldFrameRaster implements AutoCloseable {
  final FoundationDevice device;
  final ModelInterop host;
  final ActorSceneRaster actors;
  WorldChunkRaster chunks;
  ActorScenePixels pixels;
  ActorScenePixels.Region pixelRegion;
  int w, h, format;
  boolean floatDepthPolicy;
  long frames, mixed, chunkDraws, actorLayers;

  WorldFrameRaster(ModelInterop host, FoundationDevice d) {
    this.host = host;
    device = d;
    if (host.device.address() != d.device.address() || host.queue.address() != d.queue.address())
      throw new IllegalArgumentException("World owner mismatch");
    actors = new ActorSceneRaster(d.device, d.physical, host.pipelineCacheHandle());
  }

  void prepare(WorldFramePacket frame) {
    prepare(frame, false);
  }

  void prepare(WorldFramePacket frame, boolean nativeD24) {
    prepare(frame, nativeD24, false);
  }

  void prepare(WorldFramePacket frame, boolean nativeD24, boolean floatD24) {
    device.owner();
    frame.seal();
    int width = SharedModelTarget.allocationExtent(frame.contract.width()),
        height = SharedModelTarget.allocationExtent(frame.contract.height());
    if ((long) width * height > 4194304)
      throw new IllegalArgumentException("World rounded canvas budget");
    if (nativeD24 && (frame.contract.depthFormat() != 35056 || !WorldD24Transfer.enabled()))
      throw new IllegalArgumentException("Retained D24 selection");
    if (floatD24
        && (nativeD24
            || frame.contract.depthFormat() != 35056
            || !WorldD24FloatProfile.enabled()
            || !WorldRetainedBridge.floatPrograms(frame)))
      throw new IllegalArgumentException("Float D24 qualified explicit-depth selection");
    int nextFormat =
        floatD24
            ? VK_FORMAT_D32_SFLOAT_S8_UINT
            : nativeD24
                ? VK_FORMAT_D24_UNORM_S8_UINT
                : frame.contract.depthFormat() == 33189
                    ? VK_FORMAT_D16_UNORM
                    : WorldStencil.formatSupported(device.physical)
                        ? VK_FORMAT_D32_SFLOAT_S8_UINT
                        : VK_FORMAT_D32_SFLOAT;
    if (w != width || h != height || format != nextFormat || floatDepthPolicy != floatD24) {
      if (chunks != null) {
        chunks.close();
        chunks = null;
      }
      if (pixelRegion != null) {
        pixelRegion.close();
        pixelRegion = null;
      }
      if (floatD24) actors.usePrivateD24Float(width, height);
      else actors.usePrivate(width, height, nextFormat);
      w = width;
      h = height;
      format = nextFormat;
      floatDepthPolicy = floatD24;
    }
    if (!frame.chunks.isEmpty()) {
      if (chunks == null) chunks = new WorldChunkRaster(device, actors);
      chunks.prepare(frame.chunks);
    }
    if (!frame.actors.layers.isEmpty()) {
      var f = frame.actors.pack();
      actors.retainTextures(f.textures.keySet());
      actors.prepare(f);
      if (frame.actors.layers.stream().anyMatch(l -> l.style)) {
        if (pixels == null) pixels = new ActorScenePixels(host);
        if (pixelRegion == null) pixelRegion = pixels.new Region(actors);
      }
    }
    actors.destinationX = frame.x;
    actors.destinationY = frame.y;
  }

  void record(VkCommandBuffer cmd, WorldFramePacket frame) {
    int draw = 0;
    for (var op : frame.ops) {
      if (op.chunks()) {
        chunks.record(
            cmd,
            frame.chunks,
            op.first(),
            op.end(),
            op.vw(),
            op.vh(),
            frame.x,
            frame.y,
            frame.width(),
            frame.height());
        continue;
      }
      actors.viewport(op.vx(), op.vy(), op.vw(), op.vh());
      actors.renderX = frame.x;
      actors.renderY = frame.y;
      actors.renderW = frame.width();
      actors.renderH = frame.height();
      for (int layer = op.first(); layer < op.end(); ) {
        var l = frame.actors.layers.get(layer);
        int end = draw + l.draws.size();
        if (l.style) {
          pixelRegion.capture(cmd, l.x, l.y, l.w, l.h);
          actors.recordRange(cmd, 0, frame.actors.pack(), draw, end);
          pixelRegion.apply(cmd, 0, 0, l.x, l.y, l.w, l.h);
          layer++;
        } else {
          int next = layer + 1;
          while (next < op.end() && !frame.actors.layers.get(next).style) {
            end += frame.actors.layers.get(next).draws.size();
            next++;
          }
          actors.recordRange(cmd, 0, frame.actors.pack(), draw, end);
          layer = next;
        }
        draw = end;
      }
    }
    frames++;
    if (frame.mixed()) mixed++;
    chunkDraws += frame.chunks.size();
    actorLayers += frame.actors.layers.size();
  }

  public void close() {
    device.owner();
    if (pixelRegion != null) {
      pixelRegion.close();
      pixelRegion = null;
    }
    if (pixels != null) {
      pixels.close();
      pixels = null;
    }
    if (chunks != null) {
      chunks.close();
      chunks = null;
    }
    actors.close();
  }
}
