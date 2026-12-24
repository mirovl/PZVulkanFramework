// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.vulkan.*;

/**
 * One legacy destination import/export per bounded ordered group. Geometry stays in one owned
 * Vulkan canvas between layers. Native D24/D32 destinations use the existing normalized-float
 * transfer contract; the full group is compared against actual native depth behavior on each
 * qualified GPU.
 */
final class ActorBatchBridge implements AutoCloseable {
  final ModelInterop host;
  final FoundationDevice resources;
  final ActorSceneRaster raster;
  ChunkTransfer transfer;
  ChunkSceneGl floatGl;
  ActorScenePixels pixels;
  ActorScenePixels.Region pixelRegion;
  WorldFrameBridge stencilBridge;
  WorldFramePacket stencilFrame;
  int w, h, bw, bh, format;
  boolean glOwned;
  long consumed;
  long groups, layers, importPixels;

  ActorBatchBridge(ModelInterop host, FoundationDevice resources) {
    if (host.device.address() != resources.device.address()
        || host.queue.address() != resources.queue.address())
      throw new IllegalArgumentException("Actor batch owner/queue");
    this.host = host;
    this.resources = resources;
    raster = new ActorSceneRaster(host.device, host.physical, host.pipelineCacheHandle());
  }

  void await() {
    resources.owner();
    if (stencilBridge != null) stencilBridge.await();
    if (transfer != null && !transfer.ready())
      check(
          vkWaitForFences(host.device, transfer.fence, true, 2_000_000_000L), "actor group fence");
    if (consumed != 0) {
      int result = glClientWaitSync(consumed, GL_SYNC_FLUSH_COMMANDS_BIT, 2_000_000_000L);
      if (result == GL_TIMEOUT_EXPIRED || result == GL_WAIT_FAILED)
        throw new IllegalStateException("Actor group GL consumer fence");
      glDeleteSync(consumed);
      consumed = 0;
    }
  }

  void prepare(ActorBatchPacket batch) {
    await();
    if (stencilFrame != null) {
      stencilFrame.close();
      stencilFrame = null;
    }
    if (batch.usesStencil() || batch.contract.depthFormat() == GL_DEPTH_COMPONENT16) {
      if (stencilBridge == null) stencilBridge = new WorldFrameBridge(host, resources);
      var c = batch.contract;
      stencilFrame =
          new WorldFramePacket(
              new WorldFramePacket.Contract(
                  c.framebuffer(), c.depthFormat(), c.canvasW(), c.canvasH()));
      stencilFrame.addActors(batch);
      stencilBridge.prepare(stencilFrame);
      return;
    }
    var c = batch.contract;
    int nextW = SharedModelTarget.allocationExtent(c.canvasW()),
        nextH = SharedModelTarget.allocationExtent(c.canvasH()),
        nextFormat = VK_FORMAT_D32_SFLOAT;
    if (c.depthFormat() != GL_DEPTH24_STENCIL8
        && c.depthFormat() != GL_DEPTH32F_STENCIL8
        && c.depthFormat() != GL_DEPTH_COMPONENT32F)
      throw new IllegalArgumentException("Actor batch destination format");
    if ((long) nextW * nextH > 4194304)
      throw new IllegalArgumentException("Actor batch rounded canvas budget");
    if (w < nextW || h < nextH || format != nextFormat) {
      if (pixelRegion != null) {
        pixelRegion.close();
        pixelRegion = null;
      }
      raster.usePrivate(nextW, nextH, nextFormat);
      w = nextW;
      h = nextH;
      format = nextFormat;
    }
    if (transfer == null || batch.width() > bw || batch.height() > bh) {
      if (transfer != null) {
        transfer.close();
        transfer = null;
      }
      if (floatGl != null) {
        floatGl.close();
        floatGl = null;
      }
      bw = SharedModelTarget.allocationExtent(batch.width());
      bh = SharedModelTarget.allocationExtent(batch.height());
      transfer = new ChunkTransfer(host, (long) bw * bh * 8);
      glOwned = false;
    }
    if (floatGl == null) floatGl = new ChunkSceneGl(bw, bh);
    var frame = batch.pack();
    raster.destinationX = batch.x;
    raster.destinationY = batch.y;
    raster.renderX = batch.x;
    raster.renderY = batch.y;
    raster.renderW = batch.width();
    raster.renderH = batch.height();
    raster.viewport(c.vx(), c.vy(), c.vw(), c.vh());
    raster.retainTextures(frame.textures.keySet());
    raster.prepare(frame);
    if (batch.layers.stream().anyMatch(l -> l.style)) {
      if (pixels == null) pixels = new ActorScenePixels(host);
      if (pixelRegion == null) pixelRegion = pixels.new Region(raster);
    }
  }

  void draw(ActorBatchPacket batch) {
    if (stencilFrame != null) {
      stencilBridge.draw(stencilFrame);
      groups++;
      layers += batch.layers.size();
      return;
    }
    var c = batch.contract;
    if (glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != c.framebuffer())
      throw new IllegalStateException("Actor batch framebuffer changed without boundary");
    var frame = batch.pack();
    int count = Math.multiplyExact(batch.width(), batch.height());
    var cmd = transfer.begin(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
    raster.importDestination(cmd, transfer.buffer, batch.width(), batch.height());
    int draw = 0;
    for (int i = 0; i < batch.layers.size(); ) {
      var layer = batch.layers.get(i);
      int end = draw + layer.draws.size();
      raster.renderX = batch.x;
      raster.renderY = batch.y;
      raster.renderW = batch.width();
      raster.renderH = batch.height();
      if (layer.style) {
        pixelRegion.capture(cmd, layer.x, layer.y, layer.w, layer.h);
        raster.recordRange(cmd, 0, frame, draw, end);
        pixelRegion.apply(cmd, 0, 0, layer.x, layer.y, layer.w, layer.h);
        i++;
      } else {
        int next = i + 1;
        while (next < batch.layers.size() && !batch.layers.get(next).style) {
          end += batch.layers.get(next).draws.size();
          next++;
        }
        raster.recordRange(cmd, 0, frame, draw, end);
        i = next;
      }
      draw = end;
    }
    raster.exportDestination(cmd, transfer.buffer, batch.width(), batch.height());
    if (!glOwned) {
      await();
      transfer.beginGl();
      glOwned = true;
    }
    var region = ChunkSceneRegion.full(batch.width(), batch.height());
    floatGl.capture(transfer.glBuffer, batch.x, batch.y, region);
    transfer.endGl();
    glOwned = false;
    transfer.submit(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
    await();
    transfer.beginGl();
    glOwned = true;
    floatGl.apply(transfer.glBuffer, batch.x, batch.y, region);
    consumed = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    glFlush();
    groups++;
    layers += batch.layers.size();
    importPixels += count;
  }

  public void close() {
    await();
    if (stencilFrame != null) {
      stencilFrame.close();
      stencilFrame = null;
    }
    if (stencilBridge != null) {
      stencilBridge.close();
      stencilBridge = null;
    }
    if (pixelRegion != null) {
      pixelRegion.close();
      pixelRegion = null;
    }
    if (pixels != null) {
      pixels.close();
      pixels = null;
    }
    raster.close();
    if (transfer != null) {
      transfer.close();
      transfer = null;
    }
    if (floatGl != null) {
      floatGl.close();
      floatGl = null;
    }
  }
}
