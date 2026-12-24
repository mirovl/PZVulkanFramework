// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;
import static org.lwjgl.vulkan.VK10.*;

import org.lwjgl.vulkan.VkCommandBuffer;

/** One private destination, serialized packets, and balanced external ownership cycles. */
final class WorldRetainedBridge implements AutoCloseable {
  private static final int ACCESS = VK_ACCESS_TRANSFER_READ_BIT | VK_ACCESS_TRANSFER_WRITE_BIT;
  final WorldFrameBridge bridge;
  WorldFrameCommands commands;
  WorldRetainedTarget.Snapshot target;
  WorldFramePacket externalFrame;
  boolean dirty, externalPending, failed;
  boolean nativeD24Target, floatD24Target;
  WorldD24FloatProfile floatProfile;
  private int d24Width, d24Height;
  private boolean d24Probed, d24Supported;
  long d24Probes;
  long packets, privatePackets, captures, applies, imports, exports;
  long capturedPixels, appliedPixels, legacyRegionPixels;

  WorldRetainedBridge(WorldFrameBridge bridge) {
    this.bridge = bridge;
  }

  private void owner() {
    bridge.device.owner();
  }

  boolean retained() {
    return dirty;
  }

  boolean safeToDestroy() {
    return !externalPending && (commands == null || !commands.hasPending());
  }

  boolean aliases(int id) {
    return dirty && target.aliases(id);
  }

  boolean pinsSafe(WorldFramePacket frame) {
    return !(externalPending && externalFrame == frame)
        && (commands == null || commands.pinsSafe(frame));
  }

  static boolean floatPrograms(WorldFramePacket frame) {
    if (frame.chunks.isEmpty() && frame.actors.layers.isEmpty()) return false;
    if (!frame.chunks.isEmpty()) {
      if (!WorldD24ChunkPolicy.enabled()) return false;
      // This first exact compositor slice qualifies nearest L0 sources only.
      for (var d : frame.chunks)
        if (d.quad().minLinear() || d.quad().magLinear() || d.quad().mipLinear()) return false;
      int proven = 0;
      for (var op : frame.ops)
        if (op.chunks()) {
          if (!WorldD24ChunkPolicy.current(op.depthProof())) return false;
          proven += op.end() - op.first();
        }
      if (proven != frame.chunks.size()) return false;
    }
    for (var layer : frame.actors.layers)
      if (!WorldD24FloatProfile.current(layer.floatDepthState)) return false;
    for (var layer : frame.actors.layers)
      for (var draw : layer.draws)
        if (draw.count() > 0) {
          var program = draw.material().nativeProgram;
          if (!WorldPrograms.owns(program) || !WorldD24FloatPrograms.eligible(program))
            return false;
        }
    return true;
  }

  boolean retain(WorldFramePacket frame) {
    owner();
    if (failed)
      throw new IllegalStateException("Retained destination failed; native replay forbidden");
    if (!WorldRetention.enabled()) {
      materialize();
      return false;
    }
    boolean d24 = frame.contract.depthFormat() == GL_DEPTH24_STENCIL8;
    boolean floatD24 = false;
    WorldRetainedTarget.Snapshot next = null;
    if (d24 && WorldD24FloatProfile.enabled() && floatPrograms(frame)) {
      next = WorldRetainedTarget.capture(frame.contract, bridge.host, true);
      if (next != null) {
        // A new probe/admission must not replace the active lease profile
        // before the old destination has been materialized.
        if (dirty && !target.same(next)) materialize();
        if (floatProfile == null) floatProfile = new WorldD24FloatProfile(bridge.host);
        floatD24 = floatProfile.eligible(next);
      }
    }
    boolean nativeD24 = d24 && !floatD24;
    if (nativeD24) {
      if (!WorldD24Transfer.enabled()) {
        materialize();
        return false;
      }
      if (!d24Probed
          || d24Width != frame.contract.width()
          || d24Height != frame.contract.height()) {
        d24Width = frame.contract.width();
        d24Height = frame.contract.height();
        d24Supported = WorldD24Transfer.supported(bridge.host, d24Width, d24Height);
        d24Probed = true;
        d24Probes++;
      }
      if (!d24Supported) {
        materialize();
        return false;
      }
    }
    if (next == null) next = WorldRetainedTarget.capture(frame.contract, bridge.host, d24);
    if (next == null) {
      materialize();
      return false;
    }
    if (dirty && (!target.same(next) || nativeD24Target != nativeD24 || floatD24Target != floatD24))
      materialize();
    if (dirty && !target.matchesCurrent(bridge.host))
      throw new IllegalStateException("Retained destination changed without materialization");
    if (commands != null) commands.await();
    bridge.prepareRaw(frame, true, nativeD24, floatD24);
    if (floatD24) {
      if (bridge.raster.actors.depthFormat() != VK_FORMAT_D32_SFLOAT_S8_UINT
          || !bridge.raster.actors.d24Float())
        throw new IllegalStateException("Float D24 target policy lost before ownership");
      bridge.mask();
    }
    if (nativeD24)
      try {
        bridge.ensureD24(frame.contract.width(), frame.contract.height());
      } catch (UnsupportedOperationException unavailable) {
        materialize();
        return false;
      }
    if (!dirty) {
      // Preparation can create private GL transport objects; freeze the real target afterwards.
      next = WorldRetainedTarget.capture(frame.contract, bridge.host, d24);
      if (next == null) return false;
      if (floatD24 && !floatProfile.matches(next)) return false;
      target = next;
      nativeD24Target = nativeD24;
      floatD24Target = floatD24;
      try {
        if (!bridge.glOwned) {
          bridge.await();
          bridge.transfer.beginGl();
          bridge.glOwned = true;
        }
        var region = ChunkSceneRegion.full(target.width(), target.height());
        if (nativeD24) bridge.d24Gl.capture(bridge.transfer.glBuffer, 0, 0, region);
        else if (floatD24)
          WorldD24FloatGl.capture(bridge.mask(), bridge.transfer.glBuffer, 0, 0, region);
        else if (target.stencil()) bridge.mask().capture(bridge.transfer.glBuffer, 0, 0, region);
        else bridge.gl.capture(bridge.transfer.glBuffer, 0, 0, region);
        captures++;
        capturedPixels += (long) target.width() * target.height();
        bridge.transfer.endGl();
        bridge.glOwned = false;
        VkCommandBuffer cmd = bridge.transfer.begin(ACCESS);
        bridge.raster.actors.destinationX = bridge.raster.actors.destinationY = 0;
        if (nativeD24)
          bridge.d24Transfer.importDestination(cmd, bridge.raster.actors, bridge.transfer.buffer);
        else
          bridge.raster.actors.importDestination(
              cmd, bridge.transfer.buffer, target.width(), target.height(), target.stencil());
        imports++;
        bridge.raster.record(cmd, frame);
        externalFrame = frame;
        externalPending = true;
        bridge.transfer.submit(ACCESS);
        bridge.await();
        externalPending = false;
        externalFrame = null;
        // Consume toGl now. The buffer stays owned by GL during private raster work.
        bridge.transfer.beginGl();
        bridge.glOwned = true;
        dirty = true;
      } catch (Throwable error) {
        failed = true;
        throw error;
      }
    } else {
      try {
        if (commands == null) commands = new WorldFrameCommands(bridge.host, bridge.device);
        commands.run(bridge.raster, frame);
        privatePackets++;
      } catch (Throwable error) {
        failed = true;
        throw error;
      }
    }
    packets++;
    legacyRegionPixels += (long) frame.width() * frame.height();
    bridge.windows++;
    if (frame.mixed()) bridge.mixed++;
    return true;
  }

  void materialize() {
    owner();
    if (failed)
      throw new IllegalStateException("Retained destination failed; native replay forbidden");
    if (!dirty) return;
    if (commands != null) commands.await();
    if (!target.matchesCurrent(bridge.host))
      throw new IllegalStateException(
          "Native target changed before retained destination materialization");
    if (floatD24Target && (floatProfile == null || !floatProfile.matches(target)))
      throw new IllegalStateException("Float D24 native profile changed before materialization");
    try {
      if (!bridge.glOwned) throw new IllegalStateException("Retained transport owner lost");
      // Fresh signal/wait pair: never reuse the already consumed initial toGl signal.
      bridge.transfer.endGl();
      bridge.glOwned = false;
      var cmd = bridge.transfer.begin(ACCESS);
      bridge.raster.actors.destinationX = bridge.raster.actors.destinationY = 0;
      boolean nativeD24 = nativeD24Target;
      if (nativeD24)
        bridge.d24Transfer.exportDestination(cmd, bridge.raster.actors, bridge.transfer.buffer);
      else
        bridge.raster.actors.exportDestination(
            cmd, bridge.transfer.buffer, target.width(), target.height(), target.stencil());
      exports++;
      bridge.transfer.submit(ACCESS);
      bridge.await();
      bridge.transfer.beginGl();
      bridge.glOwned = true;
      var region = ChunkSceneRegion.full(target.width(), target.height());
      if (nativeD24) bridge.d24Gl.apply(bridge.transfer.glBuffer, 0, 0, region);
      else if (floatD24Target)
        WorldD24FloatGl.apply(bridge.mask(), bridge.transfer.glBuffer, 0, 0, region);
      else if (target.stencil()) bridge.mask().apply(bridge.transfer.glBuffer, 0, 0, region);
      else bridge.gl.apply(bridge.transfer.glBuffer, 0, 0, region);
      applies++;
      appliedPixels += (long) target.width() * target.height();
      bridge.consumed = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
      glFlush();
      dirty = false;
      target = null;
      nativeD24Target = false;
      floatD24Target = false;
    } catch (Throwable error) {
      failed = true;
      throw error;
    }
  }

  public void close() {
    owner();
    if (commands != null) commands.await();
    if (externalPending) {
      bridge.await();
      externalPending = false;
      if (externalFrame != null) externalFrame.close();
      externalFrame = null;
    }
    // A failed ownership interval cannot be replayed or presented as a successful frame.
    try {
      if (!failed) materialize();
    } catch (Throwable error) {
      failed = true;
      throw error;
    } finally {
      // No command is pending here. Invalid native metadata must not leak
      // the private command/fence or prevent safe canvas teardown.
      if (commands != null) {
        commands.close();
        commands = null;
      }
      if (floatProfile != null) {
        floatProfile.close();
        floatProfile = null;
      }
    }
  }
}
