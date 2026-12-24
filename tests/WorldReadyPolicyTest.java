// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/** CPU checks for menu admission and output limits before the world is ready. */
public final class WorldReadyPolicyTest {
  private static final String FLAG = "pz.vulkan.fullFrameAlpha";
  private static int checks;

  private WorldReadyPolicyTest() {}

  private static void check(boolean ok, String reason) {
    if (!ok) throw new AssertionError(reason);
    checks++;
  }

  public static void main(String[] args) {
    String previous = System.getProperty(FLAG);
    try {
      System.setProperty(FLAG, "false");
      check(!FullFrameMode.requested(), "test inherited configured full-frame mode");
      check(OwnedWorldSession.routeAvailable(), "legacy route disabled with alpha OFF");
      check(FullFrameMode.roundedCanvasBudget(1920, 1080), "existing legacy 1080p budget changed");
      check(
          FullFrameMode.roundedCanvasBudget(2048, 2048), "existing legacy allocation edge changed");
      check(
          !FullFrameMode.roundedCanvasBudget(2049, 2048),
          "power-of-two legacy allocation over budget admitted");
      check(
          !FullFrameMode.roundedCanvasBudget(3840, 2160),
          "legacy 4K transport incorrectly admitted");

      System.setProperty(FLAG, "true");
      check(FullFrameMode.requested(), "full-frame option was not selected");
      check(
          !WorldPresenter.worldReady() && !FullFrameMode.enabled(),
          "CPU test accidentally has a ready world");
      check(
          !OwnedWorldSession.routeAvailable(),
          "alpha request stole native menu/loading render admission");
      check(
          FullFrameMode.roundedCanvasBudget(1920, 1080),
          "readiness check changed the legacy capacity query");
      check(
          !FullFrameMode.roundedCanvasBudget(2049, 2048),
          "alpha request relaxed the pre-ready transport edge");
      check(
          !FullFrameMode.roundedCanvasBudget(3840, 2160),
          "alpha request relaxed the actual failing 4K transport");
      check(
          !OwnedWorldSession.admitsCanvas(1920, 1080, false),
          "alpha menu fell through to a legacy draw");
      check(
          !OwnedWorldSession.admitsCanvas(3840, 2160, false),
          "legacy route accepted alpha-sized allocation");
      check(
          OwnedWorldSession.admitsCanvas(3840, 2160, true),
          "committed full-frame route lost its 4K budget");
      check(!FullFrameMode.outputTooLarge(1920, 1080), "1920x1080 output rejected");
      check(!FullFrameMode.outputTooLarge(1280, 720), "720p output rejected");
      check(
          !FullFrameMode.outputTooLarge(0, 0),
          "hidden output confused with an oversized framebuffer");
      check(FullFrameMode.outputTooLarge(1921, 1080), "output width above the limit accepted");
      check(FullFrameMode.outputTooLarge(1920, 1081), "output height above the limit accepted");
      check(
          FullFrameMode.outputTooLarge(2560, 720),
          "ultrawide output above the width limit accepted");
      check(FullFrameMode.outputTooLarge(3840, 2160), "4K output accepted");
      check(
          !OwnedWorldSession.hasPending() && !OwnedWorldSession.faulted(),
          "pre-ready query changed live packet/failure state");
      System.out.println(
          "WORLD READY POLICY PASS checks="
              + checks
              + " requestedDoesNotExpandLegacyBudget=true legacy1080pUnchanged=true"
              + " preReady4KRejected=true nativeMenuLoadingRoute=true");
    } finally {
      if (previous == null) System.clearProperty(FLAG);
      else System.setProperty(FLAG, previous);
    }
  }
}
