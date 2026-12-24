// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL30.*;
import static org.lwjgl.vulkan.VK10.*;
import static org.lwjgl.vulkan.VK11.*;
import static pzvk.vulkan.VulkanPresenter.check;

import java.nio.*;
import org.lwjgl.opengl.*;
import org.lwjgl.system.*;
import org.lwjgl.vulkan.*;

/** Dedicated export allocations; GL owns copies/composition, Vulkan owns model rasterization. */
final class SharedModelTarget implements AutoCloseable {
  static final Object TEXTURE_KEY = new Object();

  // AMD's GL external-image import crashes for some NPOT packed-depth extents.
  // Keep the allocation POT in both APIs; viewport/copies retain the logical dimensions.
  static int allocationExtent(int logical) {
    return Integer.highestOneBit(logical - 1) << 1;
  }

  final ModelInterop context;
  final int allocW, allocH, depthFormat, depthGlFormat, depthAspect;
  int width, height;
  final java.util.List<Image> extras = new java.util.ArrayList<>();
  final java.util.List<Source> extraSources = new java.util.ArrayList<>();
  NativeModelTexture[] shapes = new NativeModelTexture[0];
  Image color, depth, texture;
  int fbo, sourceFbo;
  long consumerFence;
  final Source textureSource;

  /**
   * Last GL texture IDs already mirrored into the shared images; -1 means empty. Avoids re-copying
   * unchanged skins every draw.
   */
  int mirroredTexture = -1;

  final int[] mirroredExtras = new int[8];
  static final boolean CACHE_TEXTURES = !Boolean.getBoolean("pz.vulkan.modelTextureCacheOff");

  static final class Source implements UiFrame.TextureSource {
    final Image image;
    boolean linear, repeat, minLinear, mipLinear;

    Source(Image image) {
      this.image = image;
    }

    public int width() {
      return image.width;
    }

    public int height() {
      return image.height;
    }

    public boolean linear() {
      return linear;
    }

    public boolean repeat() {
      return repeat;
    }

    public boolean dynamic() {
      return false;
    }

    public void read(ByteBuffer b) {
      throw new IllegalStateException("Shared GPU texture must not be read back");
    }
  }

  SharedModelTarget(ModelInterop c, int w, int h, int glDepth, int tw, int th) {
    this(c, w, h, glDepth, tw, th, 1);
  }

  SharedModelTarget(ModelInterop c, int w, int h, int glDepth, int tw, int th, int levels) {
    this(c, w, h, glDepth, tw, th, levels, new NativeModelTexture[0]);
  }

  SharedModelTarget(
      ModelInterop c,
      int w,
      int h,
      int glDepth,
      int tw,
      int th,
      int levels,
      NativeModelTexture[] additional) {
    context = c;
    width = w;
    height = h;
    allocW = Math.max(1, allocationExtent(w));
    allocH = Math.max(1, allocationExtent(h));
    depthGlFormat = glDepth;
    shapes = additional.clone();
    java.util.Arrays.fill(mirroredExtras, -1);
    depthFormat =
        switch (glDepth) {
          case GL_DEPTH_COMPONENT16 -> VK_FORMAT_D16_UNORM;
          case org.lwjgl.opengl.GL14.GL_DEPTH_COMPONENT24 -> VK_FORMAT_X8_D24_UNORM_PACK32;
          case GL_DEPTH_COMPONENT32F -> VK_FORMAT_D32_SFLOAT;
          case GL_DEPTH24_STENCIL8 -> VK_FORMAT_D24_UNORM_S8_UINT;
          case GL_DEPTH32F_STENCIL8 -> VK_FORMAT_D32_SFLOAT_S8_UINT;
          default -> throw new UnsupportedOperationException("native depth format " + glDepth);
        };
    depthAspect =
        VK_IMAGE_ASPECT_DEPTH_BIT
            | (glDepth == GL_DEPTH24_STENCIL8 || glDepth == GL_DEPTH32F_STENCIL8
                ? VK_IMAGE_ASPECT_STENCIL_BIT
                : 0);
    // Query every required format before importing even the first GL allocation.
    checkFormat(VK_FORMAT_R8G8B8A8_UNORM, VK_IMAGE_ASPECT_COLOR_BIT);
    checkFormat(depthFormat, depthAspect);
    int old = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING),
        oldRead = glGetInteger(GL_READ_FRAMEBUFFER_BINDING);
    try {
      color =
          new Image(allocW, allocH, VK_FORMAT_R8G8B8A8_UNORM, GL_RGBA8, VK_IMAGE_ASPECT_COLOR_BIT);
      depth = new Image(allocW, allocH, depthFormat, glDepth, depthAspect);
      texture =
          new Image(tw, th, VK_FORMAT_R8G8B8A8_UNORM, GL_RGBA8, VK_IMAGE_ASPECT_COLOR_BIT, levels);
      for (var shape : shapes) {
        var image =
            new Image(
                shape.width(),
                shape.height(),
                VK_FORMAT_R8G8B8A8_UNORM,
                GL_RGBA8,
                VK_IMAGE_ASPECT_COLOR_BIT,
                shape.levels(),
                shape.layers(),
                shape.array());
        extras.add(image);
        extraSources.add(new Source(image));
      }
      fbo = glGenFramebuffers();
      sourceFbo = glGenFramebuffers();
      glBindFramebuffer(GL_FRAMEBUFFER, fbo);
      glFramebufferTexture2D(
          GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, color.glTexture, 0);
      glFramebufferTexture2D(
          GL_FRAMEBUFFER,
          (depthAspect & VK_IMAGE_ASPECT_STENCIL_BIT) != 0
              ? GL_DEPTH_STENCIL_ATTACHMENT
              : GL_DEPTH_ATTACHMENT,
          GL_TEXTURE_2D,
          depth.glTexture,
          0);
      if (glCheckFramebufferStatus(GL_FRAMEBUFFER) != GL_FRAMEBUFFER_COMPLETE)
        throw new UnsupportedOperationException("shared framebuffer incomplete");
      checkGl("shared framebuffer");
      textureSource = new Source(texture);
    } catch (Throwable e) {
      close();
      throw e;
    } finally {
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, old);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, oldRead);
    }
  }

  boolean sameExtras(NativeModelTexture[] other) {
    if (other.length != shapes.length) return false;
    for (int i = 0; i < other.length; i++) if (!shapes[i].sameShape(other[i])) return false;
    return true;
  }

  boolean fits(int w, int h) {
    return w >= 1 && h >= 1 && w <= allocW && h <= allocH;
  }

  /**
   * Reuse a larger POT allocation for a smaller logical draw without reallocating export memory.
   */
  void reshape(int w, int h) {
    if (!fits(w, h)) throw new IllegalArgumentException("reshape exceeds allocation");
    width = w;
    height = h;
  }

  boolean awaitConsumption(long nanos) {
    if (consumerFence == 0) return true;
    int state =
        GL32.glClientWaitSync(consumerFence, GL32.GL_SYNC_FLUSH_COMMANDS_BIT, Math.max(0, nanos));
    if (state == GL32.GL_WAIT_FAILED)
      throw new IllegalStateException("Model consumer fence failed");
    return state == GL32.GL_ALREADY_SIGNALED
        || state == GL32.GL_CONDITION_SATISFIED
        || (state == GL32.GL_TIMEOUT_EXPIRED && consumptionFinished());
  }

  Image[] images() {
    var all = new java.util.ArrayList<Image>();
    all.add(color);
    all.add(depth);
    all.add(texture);
    all.addAll(extras);
    return all.toArray(Image[]::new);
  }

  java.nio.IntBuffer glTextures(MemoryStack s) {
    var out = s.mallocInt(3 + extras.size());
    for (var i : images()) out.put(i.glTexture);
    return out.flip();
  }

  java.nio.IntBuffer glLayouts(MemoryStack s) {
    var out = s.mallocInt(3 + extras.size());
    while (out.hasRemaining()) out.put(EXTSemaphore.GL_LAYOUT_GENERAL_EXT);
    return out.flip();
  }

  /** Destination depth format for blit checks. Never invents D24S8→D32FS8 compatibility. */
  static int destinationDepthFormat(int destination) {
    if (destination == 0) return DirectModels.defaultFramebufferDepthFormat();
    int draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    try {
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, destination);
      return DirectModels.depthTarget(destination).format();
    } finally {
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
    }
  }

  /**
   * Full depth/stencil blit only when formats match. Mismatched window D24S8 vs shared D32FS8 uses
   * color-only + clear.
   */
  boolean depthBlitCompatible(int destination) {
    return destinationDepthFormat(destination) == depthGlFormat;
  }

  int transferMask(int destination) {
    int mask = GL_COLOR_BUFFER_BIT;
    if (depthBlitCompatible(destination)) {
      mask |= GL_DEPTH_BUFFER_BIT;
      if ((depthAspect & VK_IMAGE_ASPECT_STENCIL_BIT) != 0) mask |= GL_STENCIL_BUFFER_BIT;
    }
    return mask;
  }

  void clearSharedDepth() {
    boolean depthMask = glGetBoolean(GL_DEPTH_WRITEMASK);
    int stencilMask = glGetInteger(GL_STENCIL_WRITEMASK);
    try {
      glDepthMask(true);
      glStencilMask(~0);
      glClearDepth(1);
      glClearStencil(0);
      glClear(
          GL_DEPTH_BUFFER_BIT
              | ((depthAspect & VK_IMAGE_ASPECT_STENCIL_BIT) != 0 ? GL_STENCIL_BUFFER_BIT : 0));
    } finally {
      glDepthMask(depthMask);
      glStencilMask(stencilMask);
    }
  }

  void copyIn(int destination, int source, int x, int y) {
    copyIn(destination, source, x, y, new int[0]);
  }

  void copyIn(int destination, int source, int x, int y, int[] additional) {
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
    int mask = transferMask(destination);
    try {
      glDisable(GL_SCISSOR_TEST);
      // Color/depth change every draw; diffuse skins usually do not. Skip full mip uploads when the
      // GL id is unchanged.
      if (CACHE_TEXTURES && source == mirroredTexture) {
          /* keep */
        ;
      } else {
        for (int level = 0; level < texture.levels; level++)
          GL43.glCopyImageSubData(
              source,
              GL_TEXTURE_2D,
              level,
              0,
              0,
              0,
              texture.glTexture,
              GL_TEXTURE_2D,
              level,
              0,
              0,
              0,
              Math.max(1, texture.width >> level),
              Math.max(1, texture.height >> level),
              1);
        mirroredTexture = source;
      }
      for (int i = 0; i < extras.size(); i++) {
        int id = additional[i];
        if (CACHE_TEXTURES && i < mirroredExtras.length && mirroredExtras[i] == id) continue;
        var image = extras.get(i);
        for (int level = 0; level < image.levels; level++)
          GL43.glCopyImageSubData(
              id,
              image.array ? GL_TEXTURE_2D_ARRAY : GL_TEXTURE_2D,
              level,
              0,
              0,
              0,
              image.glTexture,
              image.array ? GL_TEXTURE_2D_ARRAY : GL_TEXTURE_2D,
              level,
              0,
              0,
              0,
              Math.max(1, image.width >> level),
              Math.max(1, image.height >> level),
              image.layers);
        if (i < mirroredExtras.length) mirroredExtras[i] = id;
      }
      glBindFramebuffer(GL_READ_FRAMEBUFFER, destination);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, fbo);
      glBlitFramebuffer(x, y, x + width, y + height, 0, 0, width, height, mask, GL_NEAREST);
      checkGl("model input copy");
      // Preview/default FB often cannot share D24S8; keep a clean depth for Vulkan without a blind
      // format blit.
      if ((mask & GL_DEPTH_BUFFER_BIT) == 0) clearSharedDepth();
    } finally {
      if (scissor) glEnable(GL_SCISSOR_TEST);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
    }
  }

  void copyOut(int destination, int x, int y) {
    int read = glGetInteger(GL_READ_FRAMEBUFFER_BINDING),
        draw = glGetInteger(GL_DRAW_FRAMEBUFFER_BINDING);
    boolean scissor = glIsEnabled(GL_SCISSOR_TEST);
    int mask = transferMask(destination);
    try {
      glDisable(GL_SCISSOR_TEST);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, fbo);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, destination);
      glBlitFramebuffer(0, 0, width, height, x, y, x + width, y + height, mask, GL_NEAREST);
      checkGl("model output copy");
    } finally {
      if (scissor) glEnable(GL_SCISSOR_TEST);
      glBindFramebuffer(GL_READ_FRAMEBUFFER, read);
      glBindFramebuffer(GL_DRAW_FRAMEBUFFER, draw);
      markConsumed();
    }
  }

  void markConsumed() {
    if (consumerFence != 0) GL32.glDeleteSync(consumerFence);
    consumerFence = GL32.glFenceSync(GL32.GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
  }

  boolean consumptionFinished() {
    if (consumerFence == 0) return false;
    int state = GL32.glClientWaitSync(consumerFence, 0, 0);
    if (state == GL32.GL_WAIT_FAILED)
      throw new IllegalStateException("Model consumer fence failed");
    return state == GL32.GL_ALREADY_SIGNALED || state == GL32.GL_CONDITION_SATISFIED;
  }

  void acquire(VkCommandBuffer cmd, int family) {
    barriers(cmd, family, true);
  }

  void release(VkCommandBuffer cmd, int family) {
    barriers(cmd, family, false);
  }

  void initialize(VkCommandBuffer cmd, int family) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      Image[] images = images();
      var b = VkImageMemoryBarrier.calloc(images.length, s);
      for (int i = 0; i < images.length; i++) {
        b.get(i)
            .sType$Default()
            .image(images[i].image)
            .oldLayout(VK_IMAGE_LAYOUT_UNDEFINED)
            .newLayout(VK_IMAGE_LAYOUT_GENERAL)
            .srcQueueFamilyIndex(family)
            .dstQueueFamilyIndex(VK_QUEUE_FAMILY_EXTERNAL)
            .srcAccessMask(0)
            .dstAccessMask(0);
        b.get(i)
            .subresourceRange()
            .aspectMask(images[i].aspect)
            .levelCount(images[i].levels)
            .layerCount(images[i].layers);
      }
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_TOP_OF_PIPE_BIT,
          VK_PIPELINE_STAGE_BOTTOM_OF_PIPE_BIT,
          0,
          null,
          null,
          b);
    }
  }

  void barriers(VkCommandBuffer cmd, int family, boolean acquire) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      Image[] images = images();
      var b = VkImageMemoryBarrier.calloc(images.length, s);
      for (int i = 0; i < images.length; i++) {
        b.get(i)
            .sType$Default()
            .image(images[i].image)
            .oldLayout(VK_IMAGE_LAYOUT_GENERAL)
            .newLayout(VK_IMAGE_LAYOUT_GENERAL)
            .srcQueueFamilyIndex(acquire ? VK_QUEUE_FAMILY_EXTERNAL : family)
            .dstQueueFamilyIndex(acquire ? family : VK_QUEUE_FAMILY_EXTERNAL)
            .srcAccessMask(acquire ? 0 : VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT)
            .dstAccessMask(acquire ? VK_ACCESS_MEMORY_WRITE_BIT | VK_ACCESS_MEMORY_READ_BIT : 0);
        b.get(i)
            .subresourceRange()
            .aspectMask(images[i].aspect)
            .levelCount(images[i].levels)
            .layerCount(images[i].layers);
      }
      vkCmdPipelineBarrier(
          cmd,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          VK_PIPELINE_STAGE_ALL_COMMANDS_BIT,
          0,
          null,
          null,
          b);
    }
  }

  static void checkGl(String where) {
    int e = glGetError();
    if (e != GL_NO_ERROR) throw new IllegalStateException(where + " GL error " + e);
  }

  private static int usage(int aspect) {
    return VK_IMAGE_USAGE_TRANSFER_SRC_BIT
        | VK_IMAGE_USAGE_TRANSFER_DST_BIT
        | VK_IMAGE_USAGE_SAMPLED_BIT
        | (aspect == VK_IMAGE_ASPECT_COLOR_BIT
            ? VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_STORAGE_BIT
            : VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT);
  }

  void checkFormat(int format, int aspect) {
    try (MemoryStack s = MemoryStack.stackPush()) {
      var ext =
          VkPhysicalDeviceExternalImageFormatInfo.calloc(s)
              .sType$Default()
              .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
      var out = VkExternalImageFormatProperties.calloc(s).sType$Default();
      var props = VkImageFormatProperties2.calloc(s).sType$Default().pNext(out);
      int result =
          vkGetPhysicalDeviceImageFormatProperties2(
              context.physical,
              VkPhysicalDeviceImageFormatInfo2.calloc(s)
                  .sType$Default()
                  .format(format)
                  .type(VK_IMAGE_TYPE_2D)
                  .tiling(VK_IMAGE_TILING_OPTIMAL)
                  .usage(usage(aspect))
                  .pNext(ext),
              props);
      if (result != VK_SUCCESS
          || (out.externalMemoryProperties().externalMemoryFeatures()
                  & VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT)
              == 0) throw new UnsupportedOperationException("shared format unsupported " + format);
    }
  }

  final class Image implements AutoCloseable {
    final int width, height, aspect, levels, layers;
    final boolean array;
    long image, memory, view, exportHandle;
    int glMemory, glTexture;

    Image(int w, int h, int format, int glFormat, int aspect) {
      this(w, h, format, glFormat, aspect, 1);
    }

    Image(int w, int h, int format, int glFormat, int aspect, int levels) {
      this(w, h, format, glFormat, aspect, levels, 1, false);
    }

    Image(
        int w, int h, int format, int glFormat, int aspect, int levels, int layers, boolean array) {
      width = w;
      height = h;
      this.aspect = aspect;
      this.levels = levels;
      this.layers = layers;
      this.array = array;
      try (MemoryStack s = MemoryStack.stackPush()) {
        int usage =
            VK_IMAGE_USAGE_TRANSFER_SRC_BIT
                | VK_IMAGE_USAGE_TRANSFER_DST_BIT
                | VK_IMAGE_USAGE_SAMPLED_BIT
                | (aspect == VK_IMAGE_ASPECT_COLOR_BIT
                    ? VK_IMAGE_USAGE_COLOR_ATTACHMENT_BIT | VK_IMAGE_USAGE_STORAGE_BIT
                    : VK_IMAGE_USAGE_DEPTH_STENCIL_ATTACHMENT_BIT);
        var external =
            VkPhysicalDeviceExternalImageFormatInfo.calloc(s)
                .sType$Default()
                .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        var outExternal = VkExternalImageFormatProperties.calloc(s).sType$Default();
        var outProps = VkImageFormatProperties2.calloc(s).sType$Default().pNext(outExternal);
        int supported =
            vkGetPhysicalDeviceImageFormatProperties2(
                context.physical,
                VkPhysicalDeviceImageFormatInfo2.calloc(s)
                    .sType$Default()
                    .format(format)
                    .type(VK_IMAGE_TYPE_2D)
                    .tiling(VK_IMAGE_TILING_OPTIMAL)
                    .usage(usage)
                    .pNext(external),
                outProps);
        if (supported != VK_SUCCESS
            || (outExternal.externalMemoryProperties().externalMemoryFeatures()
                    & VK_EXTERNAL_MEMORY_FEATURE_EXPORTABLE_BIT)
                == 0)
          throw new UnsupportedOperationException("shared format unsupported " + format);
        var ext =
            VkExternalMemoryImageCreateInfo.calloc(s)
                .sType$Default()
                .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT);
        var ci =
            VkImageCreateInfo.calloc(s)
                .sType$Default()
                .pNext(ext)
                .imageType(VK_IMAGE_TYPE_2D)
                .format(format)
                .mipLevels(levels)
                .arrayLayers(layers)
                .samples(VK_SAMPLE_COUNT_1_BIT)
                .tiling(VK_IMAGE_TILING_OPTIMAL)
                .usage(usage)
                .sharingMode(VK_SHARING_MODE_EXCLUSIVE)
                .initialLayout(VK_IMAGE_LAYOUT_UNDEFINED);
        ci.extent().set(w, h, 1);
        var out = s.mallocLong(1);
        check(vkCreateImage(context.device, ci, null, out), "shared image");
        image = out.get(0);
        var req = VkMemoryRequirements.calloc(s);
        vkGetImageMemoryRequirements(context.device, image, req);
        var props = VkPhysicalDeviceMemoryProperties.calloc(s);
        vkGetPhysicalDeviceMemoryProperties(context.physical, props);
        int type = -1;
        for (int i = 0; i < props.memoryTypeCount(); i++)
          if ((req.memoryTypeBits() & (1 << i)) != 0
              && (props.memoryTypes(i).propertyFlags() & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT)
                  != 0) {
            type = i;
            break;
          }
        if (type < 0) throw new UnsupportedOperationException("shared memory type");
        var dedicated = VkMemoryDedicatedAllocateInfo.calloc(s).sType$Default().image(image);
        var export =
            VkExportMemoryAllocateInfo.calloc(s)
                .sType$Default()
                .handleTypes(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT)
                .pNext(dedicated.address());
        check(
            vkAllocateMemory(
                context.device,
                VkMemoryAllocateInfo.calloc(s)
                    .sType$Default()
                    .pNext(export.address())
                    .allocationSize(req.size())
                    .memoryTypeIndex(type),
                null,
                out),
            "shared memory");
        memory = out.get(0);
        check(vkBindImageMemory(context.device, image, memory, 0), "shared bind");
        var vi =
            VkImageViewCreateInfo.calloc(s)
                .sType$Default()
                .image(image)
                .viewType(array ? VK_IMAGE_VIEW_TYPE_2D_ARRAY : VK_IMAGE_VIEW_TYPE_2D)
                .format(format);
        vi.subresourceRange().aspectMask(aspect).levelCount(levels).layerCount(layers);
        check(vkCreateImageView(context.device, vi, null, out), "shared view");
        view = out.get(0);
        var handle = s.mallocPointer(1);
        check(
            KHRExternalMemoryWin32.vkGetMemoryWin32HandleKHR(
                context.device,
                VkMemoryGetWin32HandleInfoKHR.calloc(s)
                    .sType$Default()
                    .memory(memory)
                    .handleType(VK_EXTERNAL_MEMORY_HANDLE_TYPE_OPAQUE_WIN32_BIT),
                handle),
            "shared handle");
        exportHandle = handle.get(0);
        glMemory = EXTMemoryObject.glCreateMemoryObjectsEXT();
        EXTMemoryObject.glMemoryObjectParameteriEXT(
            glMemory, EXTMemoryObject.GL_DEDICATED_MEMORY_OBJECT_EXT, 1);
        EXTMemoryObjectWin32.glImportMemoryWin32HandleEXT(
            glMemory,
            req.size(),
            EXTMemoryObjectWin32.GL_HANDLE_TYPE_OPAQUE_WIN32_EXT,
            exportHandle);
        int target = array ? GL_TEXTURE_2D_ARRAY : GL_TEXTURE_2D,
            old = glGetInteger(array ? GL_TEXTURE_BINDING_2D_ARRAY : GL_TEXTURE_BINDING_2D);
        try {
          glTexture = glGenTextures();
          glBindTexture(target, glTexture);
          if (array)
            EXTMemoryObject.glTexStorageMem3DEXT(
                target, levels, glFormat, w, h, layers, glMemory, 0);
          else EXTMemoryObject.glTexStorageMem2DEXT(target, levels, glFormat, w, h, glMemory, 0);
          glTexParameteri(target, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
          glTexParameteri(target, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
        } finally {
          glBindTexture(target, old);
        }
        checkGl("shared image import");
      } catch (Throwable e) {
        close();
        throw e;
      }
    }

    public void close() {
      if (glTexture != 0) glDeleteTextures(glTexture);
      if (glMemory != 0) EXTMemoryObject.glDeleteMemoryObjectsEXT(glMemory);
      if (view != 0) vkDestroyImageView(context.device, view, null);
      if (image != 0) vkDestroyImage(context.device, image, null);
      if (memory != 0) vkFreeMemory(context.device, memory, null);
      ModelInterop.closeHandle(exportHandle);
    }
  }

  public void close() {
    mirroredTexture = -1;
    java.util.Arrays.fill(mirroredExtras, -1);
    if (consumerFence != 0) {
      GL32.glDeleteSync(consumerFence);
      consumerFence = 0;
    }
    for (var image : extras) image.close();
    extras.clear();
    extraSources.clear();
    if (fbo != 0) glDeleteFramebuffers(fbo);
    if (sourceFbo != 0) glDeleteFramebuffers(sourceFbo);
    if (color != null) color.close();
    if (depth != null) depth.close();
    if (texture != null) texture.close();
  }
}
