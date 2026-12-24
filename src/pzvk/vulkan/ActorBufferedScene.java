// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

import org.lwjgl.vulkan.*;

/**
 * Private Vulkan destination; existing color/depth GPU-buffer boundary for legacy world. Only
 * accepts inert stencil. It neither imports nor changes the world's stencil attachment.
 */
final class ActorBufferedScene implements AutoCloseable {
  final ModelInterop host;
  final ActorSceneRaster raster;
  ChunkTransfer transfer;
  ChunkSceneGl gl;
  ActorScenePixels pixels;
  ActorScenePixels.Region pixelRegion;
  int w, h, bufferW, bufferH, offsetX, offsetY;
  boolean glOwned;
  long consumed;
  FoundationSpriteRaster spriteRaster;
  long spritePass;

  ActorBufferedScene(ModelInterop h) {
    host = h;
    raster = new ActorSceneRaster(h.device, h.physical, h.pipelineCacheHandle());
  }

  void await() {
    if (host.owner != Thread.currentThread()) throw new IllegalStateException("Actor buffer owner");
    if (transfer != null && !transfer.ready())
      check(
          vkWaitForFences(host.device, transfer.fence, true, 2_000_000_000L),
          "actor destination buffer completion");
    if (consumed != 0) {
      int result = glClientWaitSync(consumed, GL_SYNC_FLUSH_COMMANDS_BIT, 2_000_000_000L);
      if (result == GL_TIMEOUT_EXPIRED || result == GL_WAIT_FAILED)
        throw new IllegalStateException("Actor destination GL consumer completion");
      glDeleteSync(consumed);
      consumed = 0;
    }
  }

  void prepare(SceneFrame f, int vx, int vy, int vw, int vh) {
    prepare(f, vx, vy, vw, vh, 0, 0, f.width, f.height);
  }

  void prepare(SceneFrame f, int vx, int vy, int vw, int vh, int x, int y, int width, int height) {
    prepare(f, vx, vy, vw, vh, x, y, width, height, false);
  }

  void prepare(
      SceneFrame f,
      int vx,
      int vy,
      int vw,
      int vh,
      int x,
      int y,
      int width,
      int height,
      boolean sprite) {
    await();
    if ((long) width * height > 4_194_304L
        || x < 0
        || y < 0
        || x + f.width > width
        || y + f.height > height) throw new IllegalArgumentException("Actor private scene budget");
    if (width > w || height > h) {
      if (pixelRegion != null) {
        pixelRegion.close();
        pixelRegion = null;
      }
      if (spriteRaster != null) {
        spriteRaster.close();
        spriteRaster = null;
        spritePass = 0;
      }
      int nextW = SharedModelTarget.allocationExtent(width),
          nextH = SharedModelTarget.allocationExtent(height);
      if ((long) nextW * nextH > 4_194_304L)
        throw new IllegalArgumentException("Actor private allocation budget");
      raster.usePrivate(nextW, nextH);
      w = nextW;
      h = nextH;
    }
    if (transfer == null || f.width > bufferW || f.height > bufferH) {
      if (transfer != null) {
        transfer.close();
        transfer = null;
      }
      if (gl != null) {
        gl.close();
        gl = null;
      }
      glOwned = false;
      bufferW = SharedModelTarget.allocationExtent(f.width);
      bufferH = SharedModelTarget.allocationExtent(f.height);
      transfer = new ChunkTransfer(host, (long) bufferW * bufferH * 8);
      gl = new ChunkSceneGl(bufferW, bufferH);
    }
    offsetX = x;
    offsetY = y;
    raster.destinationX = x;
    raster.destinationY = y;
    raster.renderX = x;
    raster.renderY = y;
    raster.renderW = f.width;
    raster.renderH = f.height;
    raster.viewport(vx, vy, vw, vh);
    if (!sprite) raster.prepare(f);
  }

  void draw(SceneFrame f, int x, int y, boolean style) {
    draw(f, x, y, style, null);
  }

  void prepareSprite(FoundationResources.Target image) {
    if (!image.spriteCutout
        || image.d.device.address() != host.device.address()
        || image.d.queue.address() != host.queue.address()
        || image.d.raster.depthFormat != VK_FORMAT_D32_SFLOAT)
      throw new IllegalArgumentException(
          "Unqualified actor sprite or foreign queue/depth contract");
    if (spriteRaster == null) {
      spriteRaster = new FoundationSpriteRaster(image.d.raster, raster.passHandle());
      spritePass = raster.passHandle();
    }
  }

  void draw(SceneFrame f, int x, int y, boolean style, FoundationResources.Target sprite) {
    boolean pixelize = style && (long) f.width * f.height <= 128L * 128L;
    if (pixelize && pixels == null) pixels = new ActorScenePixels(host);
    if (pixelize && pixelRegion == null) pixelRegion = pixels.new Region(raster);
    var cmd = transfer.begin(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
    raster.importDestination(cmd, transfer.buffer, f.width, f.height);
    if (pixelize) pixelRegion.capture(cmd, offsetX, offsetY, f.width, f.height);
    int sx = f.sx, sy = f.sy;
    f.sx += offsetX;
    f.sy += offsetY;
    try {
      if (sprite == null) raster.record(cmd, 0, f);
      else
        spriteRaster.recordExternal(
            cmd,
            raster.framebufferHandle(),
            raster.width(),
            raster.height(),
            sprite,
            offsetX,
            offsetY,
            f.sx,
            f.sy,
            f.sw,
            f.sh);
    } finally {
      f.sx = sx;
      f.sy = sy;
    }
    if (pixelize)
      pixelRegion.apply(cmd, x - offsetX, y - offsetY, offsetX, offsetY, f.width, f.height);
    raster.exportDestination(cmd, transfer.buffer, f.width, f.height);
    if (!glOwned) {
      await();
      transfer.beginGl();
      glOwned = true;
    }
    var region = ChunkSceneRegion.full(f.width, f.height);
    gl.capture(transfer.glBuffer, x, y, region);
    transfer.endGl();
    glOwned = false;
    transfer.submit(VK_ACCESS_TRANSFER_WRITE_BIT);
    await();
    transfer.beginGl();
    glOwned = true;
    gl.apply(transfer.glBuffer, x, y, region);
    consumed = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    glFlush();
  }

  void release() {
    await();
    if (spriteRaster != null) {
      spriteRaster.close();
      spriteRaster = null;
      spritePass = 0;
    }
    if (pixelRegion != null) {
      pixelRegion.close();
      pixelRegion = null;
    }
    raster.releaseTargets();
    if (transfer != null) {
      transfer.close();
      transfer = null;
    }
    if (gl != null) {
      gl.close();
      gl = null;
    }
    glOwned = false;
    w = h = bufferW = bufferH = 0;
  }

  public void close() {
    release();
    if (pixels != null) {
      pixels.close();
      pixels = null;
    }
    raster.close();
  }
}
