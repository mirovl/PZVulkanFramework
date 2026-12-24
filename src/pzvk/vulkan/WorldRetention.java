// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

/**
 * Explicit opt-in for the bounded retained destination experiment. Registration is separate from
 * the original actor hooks. Native-only LWJGL entry points cannot accept bytecode advice; known
 * vanilla callers are hooked.
 */
public final class WorldRetention {
  private static volatile boolean installed;
  private static volatile long mutationEpoch;
  private static Thread internalOwner;
  private static int internalDepth;
  // The bounded slice admits no conditional native draws. One tracked scope
  // is sufficient for its single render owner; nested/foreign/unknown scopes
  // permanently fail closed rather than losing an unobservable GL condition.
  private static Thread conditionalOwner;
  private static long conditionalContext;
  private static boolean conditionalUncertain;

  private WorldRetention() {}

  public static synchronized void install(ClassLoader loader) {
    if (installed) return;
    if (!Boolean.getBoolean("pz.vulkan.retainWorldDestination")) return;
    if (loader == null) throw new IllegalArgumentException("Retained boundary loader");
    PatchDiscovery.install("pzvk.vulkan.retainedbootstrap");
    installed = true;
  }

  public static void install() {
    install(WorldRetention.class.getClassLoader());
  }

  public static boolean enabled() {
    return installed && Boolean.getBoolean("pz.vulkan.retainWorldDestination");
  }

  public static boolean installed() {
    return installed;
  }

  public static long epoch() {
    return mutationEpoch;
  }

  /** Explicit transport scope, including direct bridge tests outside a session. */
  static synchronized void enterInternal() {
    Thread current = Thread.currentThread();
    if (internalDepth != 0 && internalOwner != current)
      throw new IllegalStateException("Retained transport owner changed");
    if (internalDepth == 0) internalOwner = current;
    internalDepth = Math.addExact(internalDepth, 1);
  }

  static synchronized void exitInternal() {
    if (internalDepth == 0 || internalOwner != Thread.currentThread())
      throw new IllegalStateException("Unbalanced retained transport scope");
    if (--internalDepth == 0) internalOwner = null;
  }

  static synchronized boolean internal() {
    return internalDepth > 0 && internalOwner == Thread.currentThread();
  }

  /**
   * Called before the actual Java GL30 begin wrapper. The old destination must be visible before
   * the native condition starts suppressing draws.
   */
  public static void conditionalBegin() {
    nativeBoundary("retained glBeginConditionalRender");
    synchronized (WorldRetention.class) {
      if (!installed || internal()) return;
      if (conditionalOwner != null) {
        conditionalUncertain = true;
        return;
      }
      conditionalOwner = Thread.currentThread();
      conditionalContext = 0;
      // A fully disabled scope performs no GL query or heap allocation.
      // Its context is deliberately unknown, so a later enable cannot
      // inherit a fabricated proof that the condition has ended.
      if (!enabled() && !Boolean.getBoolean("pz.vulkan.retainD24FloatDestination")) return;
      try {
        conditionalContext = org.lwjgl.glfw.GLFW.glfwGetCurrentContext();
        if (conditionalContext == 0) conditionalUncertain = true;
      } catch (RuntimeException absent) {
        conditionalUncertain = true;
      }
    }
  }

  /** Java failure does not prove that the native begin was never consumed. */
  public static synchronized void conditionalBeginExit(Throwable error) {
    if (error != null && installed && !internal()) conditionalUncertain = true;
  }

  /**
   * The end wrapper clears admission only after a balanced, same-context native call returned.
   * Cleanup still checks a known scope if flags change.
   */
  public static synchronized void conditionalEnd(Throwable error) {
    if (!installed || internal()) return;
    if (error != null || conditionalOwner != Thread.currentThread()) {
      conditionalUncertain = true;
      return;
    }
    if (conditionalContext == 0) {
      conditionalUncertain = true;
      conditionalOwner = null;
      return;
    }
    try {
      if (org.lwjgl.glfw.GLFW.glfwGetCurrentContext() != conditionalContext) {
        conditionalUncertain = true;
        return;
      }
    } catch (RuntimeException absent) {
      conditionalUncertain = true;
      return;
    }
    conditionalOwner = null;
    conditionalContext = 0;
  }

  /** Pure cached query: every active or uncertain native condition rejects. */
  static synchronized boolean conditionalBlocked() {
    return conditionalOwner != null || conditionalUncertain;
  }

  public static void nativeBoundary() {
    nativeBoundary("retained native work");
  }

  /** Exact wrapper arguments are checked; other overloads retain their boundary. */
  public static Object sourceReadEnter(String wrapper, Object[] arguments) {
    Object permit = WorldSourceRead.enter(wrapper, arguments);
    if (permit == null) permit = WorldMipRead.enter(wrapper, arguments);
    if (permit == null) nativeBoundary("retained glGetTexImage");
    return permit;
  }

  public static void sourceReadExit(Object permit, Throwable error) {
    WorldSourceRead.exit(permit, error);
    WorldMipRead.exit(permit, error);
  }

  public static void nativeBoundary(String reason) {
    WorldSourceRead.invalidate();
    WorldMipRead.invalidate();
    if (!installed
        || (!enabled() && !OwnedWorldSession.hasRetained())
        || OwnedWorldSession.busy
        || internal()) return;
    ActorBatchSession.boundary(reason);
  }

  public static void mutationBoundary() {
    mutationBoundary("retained destination mutation");
  }

  public static void mutationBoundary(String reason) {
    WorldSourceRead.invalidate();
    WorldMipRead.invalidate();
    if (!installed
        || (!enabled() && !OwnedWorldSession.hasRetained())
        || OwnedWorldSession.busy
        || internal()) return;
    // This must happen before mutation: a recycled GL name cannot recover
    // the old destination after deletion or attachment/storage replacement.
    ActorBatchSession.boundary(reason);
    mutationEpoch = Math.addExact(mutationEpoch, 1);
  }
}
