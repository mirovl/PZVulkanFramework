// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL45.*;

import org.lwjgl.glfw.GLFW;
import org.lwjgl.opengl.GL;

/** Metadata-only lease identity. No destination pixels are read by this class. */
final class WorldRetainedTarget {
  private WorldRetainedTarget() {}

  /**
   * Actual level-zero storage, not an assumption based on an unsized enum. The attachment keeps its
   * original reported GL_RGBA format in its identity.
   */
  record RgbaStorageProof(
      int target,
      int redBits,
      int greenBits,
      int blueBits,
      int alphaBits,
      int redType,
      int greenType,
      int blueType,
      int alphaType,
      int compressed,
      int colorEncoding) {
    boolean eligible() {
      return target == GL_TEXTURE_2D
          && redBits == 8
          && greenBits == 8
          && blueBits == 8
          && alphaBits == 8
          && redType == GL_UNSIGNED_NORMALIZED
          && greenType == GL_UNSIGNED_NORMALIZED
          && blueType == GL_UNSIGNED_NORMALIZED
          && alphaType == GL_UNSIGNED_NORMALIZED
          && compressed == GL_FALSE
          && colorEncoding == GL_LINEAR;
    }
  }

  static boolean unsizedRgbaEnabled() {
    return Boolean.getBoolean("pz.vulkan.retainUnsizedRgbaDestination") && WorldRetention.enabled();
  }

  /** Samples are normalized to one for ordinary non-multisample storage. */
  record Attachment(
      int type,
      int id,
      int level,
      int layer,
      int cubeFace,
      boolean layered,
      int format,
      int width,
      int height,
      int depth,
      int samples,
      RgbaStorageProof storageProof) {
    /** Preserve the old constructor and its absence of unsized-format proof. */
    Attachment(
        int type,
        int id,
        int level,
        int layer,
        int cubeFace,
        boolean layered,
        int format,
        int width,
        int height,
        int depth,
        int samples) {
      this(type, id, level, layer, cubeFace, layered, format, width, height, depth, samples, null);
    }

    static Attachment none() {
      return new Attachment(GL_NONE, 0, 0, 0, 0, false, 0, 0, 0, 0, 0);
    }

    boolean absent() {
      return equals(none());
    }

    boolean eligible(int w, int h) {
      return (type == GL_TEXTURE || type == GL_RENDERBUFFER)
          && id > 0
          && level == 0
          && layer == 0
          && cubeFace == 0
          && !layered
          && width == w
          && height == h
          && depth == 1
          && samples == 1;
    }

    boolean rgbaColor() {
      return format == GL_RGBA8 && storageProof == null
          || format == GL_RGBA
              && type == GL_TEXTURE
              && storageProof != null
              && storageProof.eligible();
    }

    Attachment withStorage(RgbaStorageProof proof) {
      return new Attachment(
          type, id, level, layer, cubeFace, layered, format, width, height, depth, samples, proof);
    }
  }

  /** Public constructors of the nested records are intentionally pure for CPU tests. */
  record Snapshot(
      Object capabilities,
      long context,
      long mutationEpoch,
      long device,
      long queue,
      int family,
      int framebuffer,
      int readFramebuffer,
      int width,
      int height,
      int samples,
      int drawBuffer,
      int readBuffer,
      int colorEncoding,
      Attachment color,
      Attachment depth,
      Attachment stencilAttachment) {
    boolean stencil() {
      return depth != null
          && (depth.format() == GL_DEPTH32F_STENCIL8 || depth.format() == GL_DEPTH24_STENCIL8);
    }

    boolean eligible() {
      return eligible(false);
    }

    boolean eligible(boolean allowD24) {
      if (capabilities == null
          || context == 0
          || mutationEpoch < 0
          || device == 0
          || queue == 0
          || family < 0
          || framebuffer <= 0
          || readFramebuffer != framebuffer
          || width < 1
          || height < 1
          || width > 8192
          || height > 8192
          || samples != 1
          || drawBuffer != GL_COLOR_ATTACHMENT0
          || readBuffer != GL_COLOR_ATTACHMENT0
          || colorEncoding != GL_LINEAR
          || color == null
          || depth == null
          || stencilAttachment == null
          || !color.eligible(width, height)
          || !depth.eligible(width, height)
          || !color.rgbaColor()) return false;
      long aw = Math.max(1, Integer.highestOneBit(width - 1) << 1),
          ah = Math.max(1, Integer.highestOneBit(height - 1) << 1);
      if (aw * ah > 4194304) return false;
      if (depth.format() == GL_DEPTH_COMPONENT32F) return stencilAttachment.absent();
      return (depth.format() == GL_DEPTH32F_STENCIL8
              || allowD24 && depth.format() == GL_DEPTH24_STENCIL8)
          && depth.equals(stencilAttachment);
    }

    boolean same(Snapshot other) {
      return other != null && capabilities == other.capabilities && equals(other);
    }

    boolean unsizedRgba() {
      return color != null
          && color.format() == GL_RGBA
          && color.type() == GL_TEXTURE
          && color.storageProof() != null
          && color.storageProof().eligible();
    }

    boolean aliases(int glId) {
      if (glId <= 0) return false;
      return textureAlias(color, glId)
          || textureAlias(depth, glId)
          || textureAlias(stencilAttachment, glId);
    }

    private static boolean textureAlias(Attachment attachment, int glId) {
      return attachment != null && attachment.type() == GL_TEXTURE && attachment.id() == glId;
    }

    boolean matchesCurrent(ModelInterop host) {
      boolean d24 = depth != null && depth.format() == GL_DEPTH24_STENCIL8;
      if (!eligible(d24)) return false;
      // A previously admitted unsized lease must still materialize after
      // either opt-in is disabled. Identity inspection never admits work.
      return same(
          captureIdentity(
              new WorldFramePacket.Contract(framebuffer, depth.format(), width, height),
              host,
              d24,
              unsizedRgba()));
    }
  }

  static Snapshot capture(WorldFramePacket.Contract contract, ModelInterop host) {
    return capture(contract, host, false);
  }

  static Snapshot capture(WorldFramePacket.Contract contract, ModelInterop host, boolean allowD24) {
    return captureIdentity(contract, host, allowD24, unsizedRgbaEnabled());
  }

  private static Snapshot captureIdentity(
      WorldFramePacket.Contract contract,
      ModelInterop host,
      boolean allowD24,
      boolean allowUnsizedRgba) {
    if (contract == null
        || host == null
        || host.device == null
        || host.queue == null
        || Thread.currentThread() != host.owner) return null;
    try {
      var capabilities = GL.getCapabilities();
      if (!capabilities.OpenGL45) return null;
      int fbo = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
      // Restrict the first slice to equal read/draw bindings. This avoids
      // temporarily rebinding a framebuffer during identity inspection.
      int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
      if (fbo <= 0
          || fbo != contract.framebuffer()
          || read != fbo
          || glIsEnabled(GL_FRAMEBUFFER_SRGB)
          || glGetInteger(GL_SAMPLE_BUFFERS) != 0
          || glGetInteger(GL_SAMPLES) != 0
          || glCheckNamedFramebufferStatus(fbo, GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
        return null;
      for (int i = 1, n = glGetInteger(GL_MAX_DRAW_BUFFERS); i < n; i++)
        if (glGetInteger(GL_DRAW_BUFFER0 + i) != GL_NONE) return null;
      int format = contract.depthFormat();
      if (format != GL_DEPTH_COMPONENT32F
          && format != GL_DEPTH32F_STENCIL8
          && !(allowD24 && format == GL_DEPTH24_STENCIL8)) return null;
      var color = attachment(fbo, GL_COLOR_ATTACHMENT0);
      var depth = attachment(fbo, GL_DEPTH_ATTACHMENT);
      var stencil = attachment(fbo, GL_STENCIL_ATTACHMENT);
      int encoding =
          glGetNamedFramebufferAttachmentParameteri(
              fbo, GL_COLOR_ATTACHMENT0, GL_FRAMEBUFFER_ATTACHMENT_COLOR_ENCODING);
      if (color.format() == GL_RGBA) {
        if (!allowUnsizedRgba
            || color.type() != GL_TEXTURE
            || !color.eligible(contract.width(), contract.height())) return null;
        color = color.withStorage(rgbaStorage(color.id(), encoding));
      }
      var result =
          new Snapshot(
              capabilities,
              GLFW.glfwGetCurrentContext(),
              WorldRetention.epoch(),
              host.device.address(),
              host.queue.address(),
              host.family,
              fbo,
              read,
              contract.width(),
              contract.height(),
              1,
              glGetInteger(GL_DRAW_BUFFER0),
              glGetInteger(GL_READ_BUFFER),
              encoding,
              color,
              depth,
              stencil);
      return depth.format() == format && result.eligible(allowD24) ? result : null;
    } catch (RuntimeException unsupported) {
      return null;
    }
  }

  /** GL 4.5 DSA queries only. No binding, allocation, pixel access or error drain. */
  private static RgbaStorageProof rgbaStorage(int texture, int encoding) {
    return new RgbaStorageProof(
        glGetTextureParameteri(texture, GL_TEXTURE_TARGET),
        glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_RED_SIZE),
        glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_GREEN_SIZE),
        glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_BLUE_SIZE),
        glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_ALPHA_SIZE),
        glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_RED_TYPE),
        glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_GREEN_TYPE),
        glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_BLUE_TYPE),
        glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_ALPHA_TYPE),
        glGetTextureLevelParameteri(texture, 0, GL_TEXTURE_COMPRESSED),
        encoding);
  }

  private static Attachment attachment(int fbo, int point) {
    int type =
        glGetNamedFramebufferAttachmentParameteri(
            fbo, point, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
    if (type == GL_NONE) return Attachment.none();
    int id =
        glGetNamedFramebufferAttachmentParameteri(
            fbo, point, GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
    if (type == GL_TEXTURE) {
      int level =
          glGetNamedFramebufferAttachmentParameteri(
              fbo, point, GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LEVEL);
      int layer =
          glGetNamedFramebufferAttachmentParameteri(
              fbo, point, GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_LAYER);
      int cube =
          glGetNamedFramebufferAttachmentParameteri(
              fbo, point, GL_FRAMEBUFFER_ATTACHMENT_TEXTURE_CUBE_MAP_FACE);
      boolean layered =
          glGetNamedFramebufferAttachmentParameteri(fbo, point, GL_FRAMEBUFFER_ATTACHMENT_LAYERED)
              != 0;
      if (id <= 0 || level != 0 || layer != 0 || cube != 0 || layered)
        return new Attachment(type, id, level, layer, cube, layered, 0, 0, 0, 0, 0);
      return new Attachment(
          type,
          id,
          level,
          layer,
          cube,
          layered,
          glGetTextureLevelParameteri(id, 0, GL_TEXTURE_INTERNAL_FORMAT),
          glGetTextureLevelParameteri(id, 0, GL_TEXTURE_WIDTH),
          glGetTextureLevelParameteri(id, 0, GL_TEXTURE_HEIGHT),
          glGetTextureLevelParameteri(id, 0, GL_TEXTURE_DEPTH),
          1);
    }
    if (type == GL_RENDERBUFFER && id > 0) {
      // DSA avoids disturbing the native renderbuffer binding.
      return new Attachment(
          type,
          id,
          0,
          0,
          0,
          false,
          glGetNamedRenderbufferParameteri(id, GL_RENDERBUFFER_INTERNAL_FORMAT),
          glGetNamedRenderbufferParameteri(id, GL_RENDERBUFFER_WIDTH),
          glGetNamedRenderbufferParameteri(id, GL_RENDERBUFFER_HEIGHT),
          1,
          glGetNamedRenderbufferParameteri(id, GL_RENDERBUFFER_SAMPLES) == 0 ? 1 : 0);
    }
    return new Attachment(type, id, 0, 0, 0, false, 0, 0, 0, 0, 0);
  }
}
