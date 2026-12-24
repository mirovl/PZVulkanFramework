// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;
import static pzvk.vulkan.VulkanPresenter.check;

/** Temporary single boundary around a whole ordered world/model interval. */
final class WorldFrameBridge implements AutoCloseable {
  WorldRetainedBridge retention;
  WorldD24Transfer d24Transfer;
  WorldD24Gl d24Gl;
  boolean closed;
  final ModelInterop host;
  final FoundationDevice device;
  final WorldFrameRaster raster;
  ChunkTransfer transfer;
  ChunkSceneGl gl;
  WorldStencilGl maskGl;
  WorldD16Gl d16Gl;
  int bw, bh;
  boolean glOwned;
  long consumed, windows, mixed;

  WorldFrameBridge(ModelInterop host, FoundationDevice device) {
    this.host = host;
    this.device = device;
    raster = new WorldFrameRaster(host, device);
  }

  void await() {
    device.owner();
    if (transfer != null && !transfer.ready())
      check(
          vkWaitForFences(host.device, transfer.fence, true, 2_000_000_000L),
          "world interval fence");
    if (consumed != 0) {
      int result = glClientWaitSync(consumed, GL_SYNC_FLUSH_COMMANDS_BIT, 2_000_000_000L);
      if (result == GL_TIMEOUT_EXPIRED || result == GL_WAIT_FAILED)
        throw new IllegalStateException("World GL consumer fence");
      glDeleteSync(consumed);
      consumed = 0;
    }
  }

  void open() {
    if (closed) throw new IllegalStateException("World frame bridge closed");
  }

  boolean retain(WorldFramePacket frame) {
    open();
    if (!WorldRetention.enabled()) {
      materialize();
      return false;
    }
    WorldRetention.enterInternal();
    try {
      if (retention == null) retention = new WorldRetainedBridge(this);
      return retention.retain(frame);
    } finally {
      WorldRetention.exitInternal();
    }
  }

  boolean retained() {
    return retention != null && retention.retained();
  }

  boolean aliases(int id) {
    return retained() && retention.aliases(id);
  }

  boolean pinsSafe(WorldFramePacket frame) {
    return retention == null || retention.pinsSafe(frame);
  }

  void materialize() {
    open();
    if (retention == null) return;
    WorldRetention.enterInternal();
    try {
      retention.materialize();
    } finally {
      WorldRetention.exitInternal();
    }
  }

  WorldStencilGl mask() {
    if (maskGl == null) maskGl = new WorldStencilGl(bw, bh);
    return maskGl;
  }

  void clearD24() {
    if (d24Gl != null) {
      d24Gl.close();
      d24Gl = null;
    }
    if (d24Transfer != null) {
      d24Transfer.close();
      d24Transfer = null;
    }
  }

  void ensureD24(int width, int height) {
    if (d24Transfer != null && (d24Transfer.w != width || d24Transfer.h != height)) clearD24();
    if (d24Transfer != null) return;
    var conversion =
        new WorldD24Transfer(host, width, height, transfer.capacity, transfer.allocated);
    try {
      d24Gl = new WorldD24Gl(width, height);
      d24Transfer = conversion;
    } catch (Throwable error) {
      conversion.close();
      throw error;
    }
  }

  void prepare(WorldFramePacket frame) {
    materialize();
    prepareRaw(frame);
  }

  void prepareRaw(WorldFramePacket frame) {
    prepareRaw(frame, false);
  }

  void prepareRaw(WorldFramePacket frame, boolean fullCanvas) {
    prepareRaw(frame, fullCanvas, false);
  }

  void prepareRaw(WorldFramePacket frame, boolean fullCanvas, boolean nativeD24) {
    prepareRaw(frame, fullCanvas, nativeD24, false);
  }

  void prepareRaw(WorldFramePacket frame, boolean fullCanvas, boolean nativeD24, boolean floatD24) {
    open();
    await();
    if (!nativeD24
        || d24Transfer != null
            && (d24Transfer.w != frame.contract.width()
                || d24Transfer.h != frame.contract.height())) clearD24();
    int format = frame.contract.depthFormat();
    if (format != GL_DEPTH_COMPONENT16
        && format != GL_DEPTH24_STENCIL8
        && format != GL_DEPTH32F_STENCIL8
        && format != GL_DEPTH_COMPONENT32F)
      throw new IllegalArgumentException("World destination depth");
    raster.prepare(frame, nativeD24, floatD24);
    int transportW = fullCanvas ? frame.contract.width() : frame.width(),
        transportH = fullCanvas ? frame.contract.height() : frame.height();
    if (transfer == null || transportW > bw || transportH > bh) {
      if (transfer != null) {
        transfer.close();
        transfer = null;
      }
      if (gl != null) {
        gl.close();
        gl = null;
      }
      if (maskGl != null) {
        maskGl.close();
        maskGl = null;
      }
      if (d16Gl != null) {
        d16Gl.close();
        d16Gl = null;
      }
      glOwned = false;
      bw = SharedModelTarget.allocationExtent(transportW);
      bh = SharedModelTarget.allocationExtent(transportH);
      transfer = new ChunkTransfer(host, (long) bw * bh * 9);
      gl = new ChunkSceneGl(bw, bh);
    }
    if (format == GL_DEPTH_COMPONENT16 && d16Gl == null) d16Gl = new WorldD16Gl(bw, bh);
    if (frame.usesStencil() && !nativeD24) {
      if (frame.contract.depthFormat() == GL_DEPTH_COMPONENT16
          || frame.contract.depthFormat() == GL_DEPTH_COMPONENT32F)
        throw new IllegalArgumentException("Stencil transfer destination has no stencil");
      if (maskGl == null) maskGl = new WorldStencilGl(bw, bh);
    }
  }

  void draw(WorldFramePacket frame) {
    materialize();
    if (glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING) != frame.contract.framebuffer())
      throw new IllegalStateException("World target changed without boundary");
    var cmd = transfer.begin(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
    raster.actors.importDestination(
        cmd, transfer.buffer, frame.width(), frame.height(), frame.usesStencil());
    raster.record(cmd, frame);
    raster.actors.exportDestination(
        cmd, transfer.buffer, frame.width(), frame.height(), frame.usesStencil());
    if (!glOwned) {
      await();
      transfer.beginGl();
      glOwned = true;
    }
    var region = ChunkSceneRegion.full(frame.width(), frame.height());
    if (frame.usesStencil()) maskGl.capture(transfer.glBuffer, frame.x, frame.y, region);
    else if (frame.contract.depthFormat() == GL_DEPTH_COMPONENT16)
      d16Gl.capture(transfer.glBuffer, frame.x, frame.y, region);
    else gl.capture(transfer.glBuffer, frame.x, frame.y, region);
    transfer.endGl();
    glOwned = false;
    transfer.submit(VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT);
    await();
    transfer.beginGl();
    glOwned = true;
    if (frame.usesStencil()) maskGl.apply(transfer.glBuffer, frame.x, frame.y, region);
    else if (frame.contract.depthFormat() == GL_DEPTH_COMPONENT16)
      d16Gl.apply(transfer.glBuffer, frame.x, frame.y, region);
    else gl.apply(transfer.glBuffer, frame.x, frame.y, region);
    consumed = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
    glFlush();
    windows++;
    if (frame.mixed()) mixed++;
  }

  public void close() {
    if (closed) return;
    Throwable cleanupFailure = null;
    if (retention != null) {
      WorldRetention.enterInternal();
      try {
        retention.close();
      } catch (Throwable error) {
        if (!retention.safeToDestroy()) throw error;
        cleanupFailure = error;
      } finally {
        WorldRetention.exitInternal();
      }
      retention = null;
    }
    try {
      await();
    } catch (Throwable error) {
      if (cleanupFailure != null) error.addSuppressed(cleanupFailure);
      throw error;
    }
    clearD24();
    raster.close();
    if (transfer != null) {
      transfer.close();
      transfer = null;
    }
    if (gl != null) {
      gl.close();
      gl = null;
    }
    if (maskGl != null) {
      maskGl.close();
      maskGl = null;
    }
    if (d16Gl != null) {
      d16Gl.close();
      d16Gl = null;
    }
    closed = true;
    if (cleanupFailure != null) {
      if (cleanupFailure instanceof RuntimeException e) throw e;
      if (cleanupFailure instanceof Error e) throw e;
      throw new IllegalStateException(cleanupFailure);
    }
  }
}
