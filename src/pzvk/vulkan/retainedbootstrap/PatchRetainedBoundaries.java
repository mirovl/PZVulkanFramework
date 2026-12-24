// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan.retainedbootstrap;

import me.zed_0xff.zombie_buddy.Patch;
import pzvk.vulkan.WorldRetention;

/**
 * Conservative Java-wrapper boundaries for the retained destination slice. JNI-native C entry
 * points are excluded; the two vanilla direct-C depth blit callers are covered explicitly.
 * Arbitrary native-call mods are out of scope.
 */
public final class PatchRetainedBoundaries {
  private PatchRetainedBoundaries() {}

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glEnable", strictMatch = false)
  public static final class EnableFramebufferSrgb {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int cap) {
      if (cap == org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_SRGB)
        WorldRetention.nativeBoundary("retained framebuffer sRGB enable");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glDisable", strictMatch = false)
  public static final class DisableFramebufferSrgb {
    @Patch.OnEnter
    public static void enter(@Patch.Argument(0) int cap) {
      if (cap == org.lwjgl.opengl.GL30.GL_FRAMEBUFFER_SRGB)
        WorldRetention.nativeBoundary("retained framebuffer sRGB disable");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glBlitFramebuffer",
      strictMatch = false)
  public static final class ArbBlit {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained ARB blit");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glBindFramebuffer",
      strictMatch = false)
  public static final class B0 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glBindFramebuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glDeleteFramebuffers",
      strictMatch = false)
  public static final class B1 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteFramebuffers");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glDeleteRenderbuffers",
      strictMatch = false)
  public static final class B2 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteRenderbuffers");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glFramebufferRenderbuffer",
      strictMatch = false)
  public static final class B3 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferRenderbuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glFramebufferTexture1D",
      strictMatch = false)
  public static final class B4 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferTexture1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glFramebufferTexture2D",
      strictMatch = false)
  public static final class B5 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferTexture2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glFramebufferTexture3D",
      strictMatch = false)
  public static final class B6 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferTexture3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glFramebufferTextureLayer",
      strictMatch = false)
  public static final class B7 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferTextureLayer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glGenerateMipmap",
      strictMatch = false)
  public static final class B8 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glGenerateMipmap");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glRenderbufferStorage",
      strictMatch = false)
  public static final class B9 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glRenderbufferStorage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.ARBFramebufferObject",
      methodName = "glRenderbufferStorageMultisample",
      strictMatch = false)
  public static final class B10 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glRenderbufferStorageMultisample");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.EXTFramebufferObject",
      methodName = "glDeleteFramebuffersEXT",
      strictMatch = false)
  public static final class B11 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteFramebuffersEXT");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.EXTFramebufferObject",
      methodName = "glDeleteRenderbuffersEXT",
      strictMatch = false)
  public static final class B12 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteRenderbuffersEXT");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL", methodName = "setCapabilities", strictMatch = false)
  public static final class B13 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained setCapabilities");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glBitmap", strictMatch = false)
  public static final class B14 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glBitmap");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glCallLists", strictMatch = false)
  public static final class B15 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glCallLists");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glClear", strictMatch = false)
  public static final class B16 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClear");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glCopyTexImage1D", strictMatch = false)
  public static final class B17 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCopyTexImage1D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glCopyTexImage2D", strictMatch = false)
  public static final class B18 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCopyTexImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL11",
      methodName = "glCopyTexSubImage1D",
      strictMatch = false)
  public static final class B19 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCopyTexSubImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL11",
      methodName = "glCopyTexSubImage2D",
      strictMatch = false)
  public static final class B20 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCopyTexSubImage2D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glDeleteTextures", strictMatch = false)
  public static final class B21 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteTextures");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glDrawArrays", strictMatch = false)
  public static final class B22 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawArrays");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glDrawBuffer", strictMatch = false)
  public static final class B23 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDrawBuffer");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glDrawElements", strictMatch = false)
  public static final class B24 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElements");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glDrawPixels", strictMatch = false)
  public static final class B25 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawPixels");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glGetTexImage", strictMatch = false)
  public static final class B26 {
    @Patch.OnEnter
    public static void enter(
        @Patch.AllArguments Object[] arguments, @Patch.Local("retainedSourceRead") Object permit) {
      permit = WorldRetention.sourceReadEnter("GL11", arguments);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(
        @Patch.Local("retainedSourceRead") Object permit, @Patch.Thrown Throwable error) {
      WorldRetention.sourceReadExit(permit, error);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glReadBuffer", strictMatch = false)
  public static final class B27 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glReadBuffer");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glReadPixels", strictMatch = false)
  public static final class B28 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glReadPixels");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glTexImage1D", strictMatch = false)
  public static final class B29 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexImage1D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glTexImage2D", strictMatch = false)
  public static final class B30 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexImage2D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glTexSubImage1D", strictMatch = false)
  public static final class B31 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexSubImage1D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11", methodName = "glTexSubImage2D", strictMatch = false)
  public static final class B32 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexSubImage2D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glDeleteTextures", strictMatch = false)
  public static final class B33 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteTextures");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glDrawElements", strictMatch = false)
  public static final class B34 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElements");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glGetTexImage", strictMatch = false)
  public static final class B35 {
    @Patch.OnEnter
    public static void enter(
        @Patch.AllArguments Object[] arguments, @Patch.Local("retainedSourceRead") Object permit) {
      permit = WorldRetention.sourceReadEnter("GL11C", arguments);
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(
        @Patch.Local("retainedSourceRead") Object permit, @Patch.Thrown Throwable error) {
      WorldRetention.sourceReadExit(permit, error);
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glReadPixels", strictMatch = false)
  public static final class B36 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glReadPixels");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glTexImage1D", strictMatch = false)
  public static final class B37 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexImage1D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glTexImage2D", strictMatch = false)
  public static final class B38 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexImage2D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glTexSubImage1D", strictMatch = false)
  public static final class B39 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexSubImage1D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL11C", methodName = "glTexSubImage2D", strictMatch = false)
  public static final class B40 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexSubImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL12",
      methodName = "glCopyTexSubImage3D",
      strictMatch = false)
  public static final class B41 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCopyTexSubImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL12",
      methodName = "glDrawRangeElements",
      strictMatch = false)
  public static final class B42 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawRangeElements");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL12", methodName = "glTexImage3D", strictMatch = false)
  public static final class B43 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexImage3D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL12", methodName = "glTexSubImage3D", strictMatch = false)
  public static final class B44 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexSubImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL12C",
      methodName = "glDrawRangeElements",
      strictMatch = false)
  public static final class B45 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawRangeElements");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL12C", methodName = "glTexImage3D", strictMatch = false)
  public static final class B46 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexImage3D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL12C", methodName = "glTexSubImage3D", strictMatch = false)
  public static final class B47 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexSubImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13",
      methodName = "glCompressedTexImage1D",
      strictMatch = false)
  public static final class B48 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13",
      methodName = "glCompressedTexImage2D",
      strictMatch = false)
  public static final class B49 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13",
      methodName = "glCompressedTexImage3D",
      strictMatch = false)
  public static final class B50 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13",
      methodName = "glCompressedTexSubImage1D",
      strictMatch = false)
  public static final class B51 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexSubImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13",
      methodName = "glCompressedTexSubImage2D",
      strictMatch = false)
  public static final class B52 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexSubImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13",
      methodName = "glCompressedTexSubImage3D",
      strictMatch = false)
  public static final class B53 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexSubImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13C",
      methodName = "glCompressedTexImage1D",
      strictMatch = false)
  public static final class B54 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13C",
      methodName = "glCompressedTexImage2D",
      strictMatch = false)
  public static final class B55 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13C",
      methodName = "glCompressedTexImage3D",
      strictMatch = false)
  public static final class B56 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13C",
      methodName = "glCompressedTexSubImage1D",
      strictMatch = false)
  public static final class B57 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexSubImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13C",
      methodName = "glCompressedTexSubImage2D",
      strictMatch = false)
  public static final class B58 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexSubImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL13C",
      methodName = "glCompressedTexSubImage3D",
      strictMatch = false)
  public static final class B59 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTexSubImage3D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL14", methodName = "glMultiDrawArrays", strictMatch = false)
  public static final class B60 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawArrays");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL14",
      methodName = "glMultiDrawElements",
      strictMatch = false)
  public static final class B61 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawElements");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL14C",
      methodName = "glMultiDrawArrays",
      strictMatch = false)
  public static final class B62 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawArrays");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL14C",
      methodName = "glMultiDrawElements",
      strictMatch = false)
  public static final class B63 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawElements");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL15", methodName = "glBeginQuery", strictMatch = false)
  public static final class B64 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glBeginQuery");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL15", methodName = "glEndQuery", strictMatch = false)
  public static final class B65 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glEndQuery");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL20", methodName = "glDrawBuffers", strictMatch = false)
  public static final class B66 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDrawBuffers");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL20C", methodName = "glDrawBuffers", strictMatch = false)
  public static final class B67 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDrawBuffers");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glBeginConditionalRender",
      strictMatch = false)
  public static final class B68 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.conditionalBegin();
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.Thrown Throwable error) {
      WorldRetention.conditionalBeginExit(error);
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glBeginTransformFeedback",
      strictMatch = false)
  public static final class B69 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glBeginTransformFeedback");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30", methodName = "glBindFramebuffer", strictMatch = false)
  public static final class B70 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glBindFramebuffer");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30", methodName = "glBlitFramebuffer", strictMatch = false)
  public static final class B71 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glBlitFramebuffer");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30", methodName = "glClearBufferfi", strictMatch = false)
  public static final class B72 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearBufferfi");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30", methodName = "glClearBufferfv", strictMatch = false)
  public static final class B73 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearBufferfv");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30", methodName = "glClearBufferiv", strictMatch = false)
  public static final class B74 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearBufferiv");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30", methodName = "glClearBufferuiv", strictMatch = false)
  public static final class B75 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearBufferuiv");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glDeleteFramebuffers",
      strictMatch = false)
  public static final class B76 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteFramebuffers");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glDeleteRenderbuffers",
      strictMatch = false)
  public static final class B77 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteRenderbuffers");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glEndConditionalRender",
      strictMatch = false)
  public static final class B78 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glEndConditionalRender");
    }

    @Patch.OnExit(onThrowable = Throwable.class)
    public static void exit(@Patch.Thrown Throwable error) {
      WorldRetention.conditionalEnd(error);
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glEndTransformFeedback",
      strictMatch = false)
  public static final class B79 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glEndTransformFeedback");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glFramebufferRenderbuffer",
      strictMatch = false)
  public static final class B80 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferRenderbuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glFramebufferTexture1D",
      strictMatch = false)
  public static final class B81 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferTexture1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glFramebufferTexture2D",
      strictMatch = false)
  public static final class B82 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferTexture2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glFramebufferTexture3D",
      strictMatch = false)
  public static final class B83 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferTexture3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glFramebufferTextureLayer",
      strictMatch = false)
  public static final class B84 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferTextureLayer");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30", methodName = "glGenerateMipmap", strictMatch = false)
  public static final class B85 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glGenerateMipmap");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glRenderbufferStorage",
      strictMatch = false)
  public static final class B86 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glRenderbufferStorage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30",
      methodName = "glRenderbufferStorageMultisample",
      strictMatch = false)
  public static final class B87 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glRenderbufferStorageMultisample");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30C", methodName = "glClearBufferfv", strictMatch = false)
  public static final class B88 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearBufferfv");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30C", methodName = "glClearBufferiv", strictMatch = false)
  public static final class B89 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearBufferiv");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL30C", methodName = "glClearBufferuiv", strictMatch = false)
  public static final class B90 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearBufferuiv");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30C",
      methodName = "glDeleteFramebuffers",
      strictMatch = false)
  public static final class B91 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteFramebuffers");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL30C",
      methodName = "glDeleteRenderbuffers",
      strictMatch = false)
  public static final class B92 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glDeleteRenderbuffers");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL31",
      methodName = "glDrawArraysInstanced",
      strictMatch = false)
  public static final class B93 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawArraysInstanced");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL31",
      methodName = "glDrawElementsInstanced",
      strictMatch = false)
  public static final class B94 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsInstanced");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL31C",
      methodName = "glDrawElementsInstanced",
      strictMatch = false)
  public static final class B95 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsInstanced");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL32",
      methodName = "glDrawElementsBaseVertex",
      strictMatch = false)
  public static final class B96 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsBaseVertex");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL32",
      methodName = "glDrawElementsInstancedBaseVertex",
      strictMatch = false)
  public static final class B97 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsInstancedBaseVertex");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL32",
      methodName = "glDrawRangeElementsBaseVertex",
      strictMatch = false)
  public static final class B98 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawRangeElementsBaseVertex");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL32",
      methodName = "glFramebufferTexture",
      strictMatch = false)
  public static final class B99 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glFramebufferTexture");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL32",
      methodName = "glMultiDrawElementsBaseVertex",
      strictMatch = false)
  public static final class B100 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawElementsBaseVertex");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL32C",
      methodName = "glDrawElementsBaseVertex",
      strictMatch = false)
  public static final class B101 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsBaseVertex");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL32C",
      methodName = "glDrawElementsInstancedBaseVertex",
      strictMatch = false)
  public static final class B102 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsInstancedBaseVertex");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL32C",
      methodName = "glDrawRangeElementsBaseVertex",
      strictMatch = false)
  public static final class B103 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawRangeElementsBaseVertex");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL32C",
      methodName = "glMultiDrawElementsBaseVertex",
      strictMatch = false)
  public static final class B104 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawElementsBaseVertex");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL40",
      methodName = "glDrawArraysIndirect",
      strictMatch = false)
  public static final class B105 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawArraysIndirect");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL40",
      methodName = "glDrawElementsIndirect",
      strictMatch = false)
  public static final class B106 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsIndirect");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL40C",
      methodName = "glDrawArraysIndirect",
      strictMatch = false)
  public static final class B107 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawArraysIndirect");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL40C",
      methodName = "glDrawElementsIndirect",
      strictMatch = false)
  public static final class B108 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsIndirect");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL42",
      methodName = "glDrawArraysInstancedBaseInstance",
      strictMatch = false)
  public static final class B109 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawArraysInstancedBaseInstance");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL42",
      methodName = "glDrawElementsInstancedBaseInstance",
      strictMatch = false)
  public static final class B110 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsInstancedBaseInstance");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL42",
      methodName = "glDrawElementsInstancedBaseVertexBaseInstance",
      strictMatch = false)
  public static final class B111 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsInstancedBaseVertexBaseInstance");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL42", methodName = "glTexStorage1D", strictMatch = false)
  public static final class B112 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexStorage1D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL42", methodName = "glTexStorage2D", strictMatch = false)
  public static final class B113 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexStorage2D");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL42", methodName = "glTexStorage3D", strictMatch = false)
  public static final class B114 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexStorage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL42C",
      methodName = "glDrawElementsInstancedBaseInstance",
      strictMatch = false)
  public static final class B115 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsInstancedBaseInstance");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL42C",
      methodName = "glDrawElementsInstancedBaseVertexBaseInstance",
      strictMatch = false)
  public static final class B116 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDrawElementsInstancedBaseVertexBaseInstance");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43",
      methodName = "glCopyImageSubData",
      strictMatch = false)
  public static final class B117 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCopyImageSubData");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL43", methodName = "glDispatchCompute", strictMatch = false)
  public static final class B118 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDispatchCompute");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43",
      methodName = "glDispatchComputeIndirect",
      strictMatch = false)
  public static final class B119 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glDispatchComputeIndirect");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43",
      methodName = "glInvalidateFramebuffer",
      strictMatch = false)
  public static final class B120 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glInvalidateFramebuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43",
      methodName = "glInvalidateSubFramebuffer",
      strictMatch = false)
  public static final class B121 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glInvalidateSubFramebuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43",
      methodName = "glMultiDrawArraysIndirect",
      strictMatch = false)
  public static final class B122 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawArraysIndirect");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43",
      methodName = "glMultiDrawElementsIndirect",
      strictMatch = false)
  public static final class B123 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawElementsIndirect");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43",
      methodName = "glTexStorage2DMultisample",
      strictMatch = false)
  public static final class B124 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexStorage2DMultisample");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43",
      methodName = "glTexStorage3DMultisample",
      strictMatch = false)
  public static final class B125 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTexStorage3DMultisample");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL43", methodName = "glTextureView", strictMatch = false)
  public static final class B126 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureView");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43C",
      methodName = "glInvalidateFramebuffer",
      strictMatch = false)
  public static final class B127 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glInvalidateFramebuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43C",
      methodName = "glInvalidateSubFramebuffer",
      strictMatch = false)
  public static final class B128 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glInvalidateSubFramebuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43C",
      methodName = "glMultiDrawArraysIndirect",
      strictMatch = false)
  public static final class B129 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawArraysIndirect");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL43C",
      methodName = "glMultiDrawElementsIndirect",
      strictMatch = false)
  public static final class B130 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glMultiDrawElementsIndirect");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL44", methodName = "glClearTexImage", strictMatch = false)
  public static final class B131 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glClearTexImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL44",
      methodName = "glClearTexSubImage",
      strictMatch = false)
  public static final class B132 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glClearTexSubImage");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL44C", methodName = "glClearTexImage", strictMatch = false)
  public static final class B133 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glClearTexImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL44C",
      methodName = "glClearTexSubImage",
      strictMatch = false)
  public static final class B134 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glClearTexSubImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glBlitNamedFramebuffer",
      strictMatch = false)
  public static final class B135 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glBlitNamedFramebuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glClearNamedFramebufferfi",
      strictMatch = false)
  public static final class B136 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearNamedFramebufferfi");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glClearNamedFramebufferfv",
      strictMatch = false)
  public static final class B137 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearNamedFramebufferfv");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glClearNamedFramebufferiv",
      strictMatch = false)
  public static final class B138 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearNamedFramebufferiv");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glClearNamedFramebufferuiv",
      strictMatch = false)
  public static final class B139 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearNamedFramebufferuiv");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glCompressedTextureSubImage1D",
      strictMatch = false)
  public static final class B140 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTextureSubImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glCompressedTextureSubImage2D",
      strictMatch = false)
  public static final class B141 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTextureSubImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glCompressedTextureSubImage3D",
      strictMatch = false)
  public static final class B142 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTextureSubImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glCopyTextureSubImage1D",
      strictMatch = false)
  public static final class B143 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCopyTextureSubImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glCopyTextureSubImage2D",
      strictMatch = false)
  public static final class B144 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCopyTextureSubImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glCopyTextureSubImage3D",
      strictMatch = false)
  public static final class B145 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCopyTextureSubImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glGenerateTextureMipmap",
      strictMatch = false)
  public static final class B146 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glGenerateTextureMipmap");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glGetCompressedTextureImage",
      strictMatch = false)
  public static final class B147 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glGetCompressedTextureImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glGetCompressedTextureSubImage",
      strictMatch = false)
  public static final class B148 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glGetCompressedTextureSubImage");
    }
  }

  @Patch(className = "org.lwjgl.opengl.GL45", methodName = "glGetTextureImage", strictMatch = false)
  public static final class B149 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glGetTextureImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glGetTextureSubImage",
      strictMatch = false)
  public static final class B150 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glGetTextureSubImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glInvalidateNamedFramebufferData",
      strictMatch = false)
  public static final class B151 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glInvalidateNamedFramebufferData");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glInvalidateNamedFramebufferSubData",
      strictMatch = false)
  public static final class B152 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glInvalidateNamedFramebufferSubData");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glNamedFramebufferDrawBuffer",
      strictMatch = false)
  public static final class B153 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glNamedFramebufferDrawBuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glNamedFramebufferDrawBuffers",
      strictMatch = false)
  public static final class B154 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glNamedFramebufferDrawBuffers");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glNamedFramebufferReadBuffer",
      strictMatch = false)
  public static final class B155 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glNamedFramebufferReadBuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glNamedFramebufferRenderbuffer",
      strictMatch = false)
  public static final class B156 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glNamedFramebufferRenderbuffer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glNamedFramebufferTexture",
      strictMatch = false)
  public static final class B157 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glNamedFramebufferTexture");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glNamedFramebufferTextureLayer",
      strictMatch = false)
  public static final class B158 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glNamedFramebufferTextureLayer");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glNamedRenderbufferStorage",
      strictMatch = false)
  public static final class B159 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glNamedRenderbufferStorage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glNamedRenderbufferStorageMultisample",
      strictMatch = false)
  public static final class B160 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glNamedRenderbufferStorageMultisample");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glTextureStorage1D",
      strictMatch = false)
  public static final class B161 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureStorage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glTextureStorage2D",
      strictMatch = false)
  public static final class B162 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureStorage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glTextureStorage2DMultisample",
      strictMatch = false)
  public static final class B163 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureStorage2DMultisample");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glTextureStorage3D",
      strictMatch = false)
  public static final class B164 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureStorage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glTextureStorage3DMultisample",
      strictMatch = false)
  public static final class B165 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureStorage3DMultisample");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glTextureSubImage1D",
      strictMatch = false)
  public static final class B166 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureSubImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glTextureSubImage2D",
      strictMatch = false)
  public static final class B167 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureSubImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45",
      methodName = "glTextureSubImage3D",
      strictMatch = false)
  public static final class B168 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureSubImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glClearNamedFramebufferfv",
      strictMatch = false)
  public static final class B169 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearNamedFramebufferfv");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glClearNamedFramebufferiv",
      strictMatch = false)
  public static final class B170 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearNamedFramebufferiv");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glClearNamedFramebufferuiv",
      strictMatch = false)
  public static final class B171 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glClearNamedFramebufferuiv");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glCompressedTextureSubImage1D",
      strictMatch = false)
  public static final class B172 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTextureSubImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glCompressedTextureSubImage2D",
      strictMatch = false)
  public static final class B173 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTextureSubImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glCompressedTextureSubImage3D",
      strictMatch = false)
  public static final class B174 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glCompressedTextureSubImage3D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glGetCompressedTextureImage",
      strictMatch = false)
  public static final class B175 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glGetCompressedTextureImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glGetCompressedTextureSubImage",
      strictMatch = false)
  public static final class B176 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glGetCompressedTextureSubImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glGetTextureImage",
      strictMatch = false)
  public static final class B177 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glGetTextureImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glGetTextureSubImage",
      strictMatch = false)
  public static final class B178 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained glGetTextureSubImage");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glInvalidateNamedFramebufferData",
      strictMatch = false)
  public static final class B179 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glInvalidateNamedFramebufferData");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glInvalidateNamedFramebufferSubData",
      strictMatch = false)
  public static final class B180 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glInvalidateNamedFramebufferSubData");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glNamedFramebufferDrawBuffers",
      strictMatch = false)
  public static final class B181 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glNamedFramebufferDrawBuffers");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glTextureSubImage1D",
      strictMatch = false)
  public static final class B182 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureSubImage1D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glTextureSubImage2D",
      strictMatch = false)
  public static final class B183 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureSubImage2D");
    }
  }

  @Patch(
      className = "org.lwjgl.opengl.GL45C",
      methodName = "glTextureSubImage3D",
      strictMatch = false)
  public static final class B184 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained glTextureSubImage3D");
    }
  }

  @Patch(className = "org.lwjglx.opengl.Display", methodName = "create", strictMatch = false)
  public static final class B185 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained create");
    }
  }

  @Patch(className = "org.lwjglx.opengl.Display", methodName = "destroy", strictMatch = false)
  public static final class B186 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained destroy");
    }
  }

  @Patch(className = "org.lwjglx.opengl.Display", methodName = "makeCurrent", strictMatch = false)
  public static final class B187 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained makeCurrent");
    }
  }

  @Patch(
      className = "org.lwjglx.opengl.Display",
      methodName = "releaseContext",
      strictMatch = false)
  public static final class B188 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained releaseContext");
    }
  }

  @Patch(
      className = "org.lwjglx.opengl.Display",
      methodName = "setDisplayMode",
      strictMatch = false)
  public static final class B189 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained setDisplayMode");
    }
  }

  @Patch(
      className = "org.lwjglx.opengl.Display",
      methodName = "setDisplayModeAndFullscreen",
      strictMatch = false)
  public static final class B190 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained setDisplayModeAndFullscreen");
    }
  }

  @Patch(className = "org.lwjglx.opengl.Display", methodName = "setFullscreen", strictMatch = false)
  public static final class B191 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained setFullscreen");
    }
  }

  @Patch(className = "org.lwjglx.opengl.Display", methodName = "setResizable", strictMatch = false)
  public static final class B192 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.mutationBoundary("retained setResizable");
    }
  }

  @Patch(className = "org.lwjglx.opengl.Display", methodName = "swapBuffers", strictMatch = false)
  public static final class B193 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained swapBuffers");
    }
  }

  @Patch(
      className = "zombie.core.textures.TextureFBO",
      methodName = "blitDepth",
      strictMatch = false)
  public static final class B194 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained blitDepth");
    }
  }

  @Patch(
      className = "zombie.core.textures.TextureFBODepth",
      methodName = "blitDepth",
      strictMatch = false)
  public static final class B195 {
    @Patch.OnEnter
    public static void enter() {
      WorldRetention.nativeBoundary("retained blitDepth");
    }
  }
}
