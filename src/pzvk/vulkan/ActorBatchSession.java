// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL33.*;

import java.util.*;
import zombie.core.skinnedmodel.model.*;

/**
 * Guarded normal-character scope. Never spans an actor, native draw, read, FBO change, resource
 * revision or debug/outline boundary. A group fault cannot resume native drawing.
 */
public final class ActorBatchSession {
  static Thread renderOwner;
  static ModelSlotRenderData scope;
  static ActorBatchPacket pending;
  static ActorBatchBridge bridge;
  static boolean busy, failed;
  static long accepted, groups, groupedLayers, maxLayers, transportPixels, cancellations;
  static final Map<String, Long> reasons = new LinkedHashMap<>();
  private static Boolean pendingFullFrame;

  public static boolean enabled() {
    return OwnedActorScene.enabled()
        && Boolean.getBoolean("pz.vulkan.actorBatch")
        && !failed
        && OwnedWorldSession.routeAvailable();
  }

  public static boolean active(ModelSlotRenderData slot) {
    return enabled() && scope == slot && !busy;
  }

  public static boolean faulted() {
    return failed;
  }

  public static void begin(ModelSlotRenderData slot) {
    if (!enabled() || slot.IsRenderingToCard()) return;
    if (scope != null) throw new IllegalStateException("Nested actor batch scope");
    scope = slot;
    renderOwner = Thread.currentThread();
  }

  public static void end(Throwable error) {
    try {
      if (error == null) boundary("scope end");
      else discard();
    } finally {
      scope = null;
      renderOwner = null;
    }
  }

  static void discard() {
    if (pending != null) {
      pending.close();
      pending = null;
      pendingFullFrame = null;
      cancellations++;
    }
  }

  static boolean enqueue(
      ModelSlotRenderData slot,
      ModelInstanceRenderData data,
      ActorBatchPacket.Contract contract,
      SceneFrame frame,
      int x,
      int y,
      boolean style) {
    if (!active(slot)) return false;
    boolean fullFrame = FullFrameMode.enabled();
    if (!OwnedWorldSession.admitsCanvas(contract.canvasW(), contract.canvasH(), fullFrame)
        || fullFrame && !OwnedWorldSession.enabled()) return false;
    if (pending != null
        && (!Objects.equals(pendingFullFrame, fullFrame)
            || !pending.contract.equals(contract)
            || !pending.fits(frame))) boundary("contract or capacity");
    if (pending == null) {
      pending = new ActorBatchPacket(contract);
      pendingFullFrame = fullFrame;
    }
    try {
      pending.add(frame, x, y, style);
    } catch (IllegalArgumentException e) {
      if (pending.layers.isEmpty()) discard();
      else boundary("layer rejection");
      return false;
    }
    accepted++;
    return true;
  }

  public static void resourceBoundary(OwnedWorldSession.ResourceBoundary kind) {
    java.util.Objects.requireNonNull(kind);
    if (!WorldRetention.enabled()) {
      boundary(kind.reason);
      return;
    }
    if (busy) return;
    if (pending != null) flush();
    OwnedWorldSession.resourceBoundary(kind);
  }

  public static void nativeBoundary() {
    if (OwnedWorldSession.hasWork() && OwnedChunks.skipDraw()) return;
    boundary("native draw");
  }

  public static void boundary(String why) {
    if (busy) return;
    if (pending != null) {
      if (renderOwner != Thread.currentThread())
        throw new IllegalStateException("Actor boundary outside render owner");
      if (reasons.size() < 16 || reasons.containsKey(why)) reasons.merge(why, 1L, Long::sum);
      flush();
    }
    if (!why.equals("camera end") && !why.equals("scope end")) OwnedWorldSession.boundary(why);
  }

  public static void flush() {
    if (pending == null || busy) return;
    ActorBatchPacket packet = pending;
    Boolean fullFrame = pendingFullFrame;
    pending = null;
    pendingFullFrame = null;
    busy = true;
    try {
      if (fullFrame == null
          ? OwnedWorldSession.actors(packet)
          : OwnedWorldSession.queuedActors(packet, fullFrame)) {
        groups++;
        groupedLayers += packet.layers.size();
        maxLayers = Math.max(maxLayers, packet.layers.size());
        return;
      }
      if (bridge == null)
        bridge = new ActorBatchBridge(LiveActorMaterials.host, LiveActorMaterials.gpu);
      bridge.prepare(packet);
      bridge.draw(packet);
      bridge.await();
      groups++;
      groupedLayers += packet.layers.size();
      maxLayers = Math.max(maxLayers, packet.layers.size());
      transportPixels += (long) packet.width() * packet.height();
    } catch (Throwable e) {
      failed = true;
      throw new IllegalStateException(
          "Actor batch failed; native replay is forbidden after ownership", e);
    } finally {
      packet.close();
      busy = false;
    }
  }

  public static String stats() {
    return "batchAccepted="
        + accepted
        + " batchGroups="
        + groups
        + " batchLayers="
        + groupedLayers
        + " batchMax="
        + maxLayers
        + " batchPixels="
        + transportPixels
        + " batchCancelled="
        + cancellations
        + " batchPending="
        + (pending == null ? 0 : pending.layers.size())
        + " batchFailed="
        + failed
        + " boundaries="
        + reasons;
  }

  public static void close() {
    if (pending != null || OwnedWorldSession.hasWork()) boundary("close");
    if (bridge != null) {
      bridge.close();
      bridge = null;
    }
    scope = null;
  }
}
