// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.opengl.GL11.*;
import static org.lwjgl.opengl.GL12.*;
import static org.lwjgl.opengl.GL13.*;
import static org.lwjgl.opengl.GL14.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

import org.lwjgl.opengl.*;

/** Read-only current native sampling state; GPU pixels never visit Java memory. */
record NativeModelTexture(
    int id,
    int width,
    int height,
    int levels,
    boolean minLinear,
    boolean magLinear,
    boolean mipLinear,
    boolean repeat,
    int layers,
    boolean array) {
  NativeModelTexture(
      int id,
      int width,
      int height,
      int levels,
      boolean minLinear,
      boolean magLinear,
      boolean mipLinear,
      boolean repeat) {
    this(id, width, height, levels, minLinear, magLinear, mipLinear, repeat, 1, false);
  }

  static final Object[] KEYS = new Object[10];

  static {
    KEYS[0] = SharedModelTarget.TEXTURE_KEY;
    for (int i = 1; i < 10; i++) KEYS[i] = new Object();
  }

  boolean sameShape(NativeModelTexture other) {
    return other != null
        && width == other.width
        && height == other.height
        && levels == other.levels
        && layers == other.layers
        && array == other.array;
  }

  long bytes() {
    return (long) width * height * layers * (levels > 1 ? 6 : 4);
  }

  static NativeModelTexture capture(int program, String name) {
    return capture(program, name, false);
  }

  static NativeModelTexture capture(int program, String name, boolean array) {
    int target = array ? GL_TEXTURE_2D_ARRAY : GL_TEXTURE_2D;
    int location = glGetUniformLocation(program, name);
    if (location < 0) return null;
    int unit = glGetUniformi(program, location), active = glGetInteger(GL_ACTIVE_TEXTURE);
    try {
      if (unit < 0 || unit >= glGetInteger(GL_MAX_COMBINED_TEXTURE_IMAGE_UNITS))
        throw new UnsupportedOperationException("native texture unit");
      glActiveTexture(GL_TEXTURE0 + unit);
      int id = glGetInteger(array ? GL_TEXTURE_BINDING_2D_ARRAY : GL_TEXTURE_BINDING_2D),
          w = glGetTexLevelParameteri(target, 0, GL_TEXTURE_WIDTH),
          h = glGetTexLevelParameteri(target, 0, GL_TEXTURE_HEIGHT),
          format = glGetTexLevelParameteri(target, 0, GL_TEXTURE_INTERNAL_FORMAT);
      int layers = array ? glGetTexLevelParameteri(target, 0, GL_TEXTURE_DEPTH) : 1;
      boolean rgba8 =
          format == GL_RGBA8
              || (format == GL_RGBA
                  && glGetTexLevelParameteri(target, 0, GL_TEXTURE_RED_SIZE) == 8
                  && glGetTexLevelParameteri(target, 0, GL_TEXTURE_GREEN_SIZE) == 8
                  && glGetTexLevelParameteri(target, 0, GL_TEXTURE_BLUE_SIZE) == 8
                  && glGetTexLevelParameteri(target, 0, GL_TEXTURE_ALPHA_SIZE) == 8);
      if (id <= 0
          || w < 1
          || h < 1
          || (!array && ((w & (w - 1)) != 0 || (h & (h - 1)) != 0))
          || layers < 1
          || layers > 128
          || (long) w * h * layers > 4194304
          || !rgba8)
        throw new UnsupportedOperationException(
            "native texture format/size " + format + " " + w + "x" + h);
      int min = glGetTexParameteri(target, GL_TEXTURE_MIN_FILTER),
          mag = glGetTexParameteri(target, GL_TEXTURE_MAG_FILTER),
          wrap = glGetTexParameteri(target, GL_TEXTURE_WRAP_S);
      boolean mips = min >= GL_NEAREST_MIPMAP_NEAREST && min <= GL_LINEAR_MIPMAP_LINEAR;
      if ((!mips && min != GL_NEAREST && min != GL_LINEAR)
          || (mag != GL_NEAREST && mag != GL_LINEAR)
          || (wrap != GL_REPEAT && wrap != GL_CLAMP_TO_EDGE)
          || wrap != glGetTexParameteri(target, GL_TEXTURE_WRAP_T))
        throw new UnsupportedOperationException("native texture filtering");
      if (glGetInteger(GL33.GL_SAMPLER_BINDING) != 0
          || glGetTexParameteri(target, GL_TEXTURE_BASE_LEVEL) != 0
          || glGetTexParameterf(target, GL_TEXTURE_LOD_BIAS) != 0
          || glGetTexParameterf(target, GL_TEXTURE_MIN_LOD) > 0)
        throw new UnsupportedOperationException("native sampler/LOD");
      if (GL.getCapabilities().GL_EXT_texture_filter_anisotropic
          && glGetTexParameterf(target, EXTTextureFilterAnisotropic.GL_TEXTURE_MAX_ANISOTROPY_EXT)
              > 1) throw new UnsupportedOperationException("native anisotropic sampler");
      int last = 31 - Integer.numberOfLeadingZeros(Math.max(w, h));
      float max = glGetTexParameterf(target, GL_TEXTURE_MAX_LOD);
      if (mips && max < last && max != (int) max)
        throw new UnsupportedOperationException("native fractional LOD");
      int levels =
          mips
              ? Math.min(
                      last, Math.min(glGetTexParameteri(target, GL_TEXTURE_MAX_LEVEL), (int) max))
                  + 1
              : 1;
      if (levels < 1) throw new UnsupportedOperationException("native mip range");
      for (int l = 1; l < levels; l++)
        if (glGetTexLevelParameteri(target, l, GL_TEXTURE_WIDTH) != Math.max(1, w >> l)
            || glGetTexLevelParameteri(target, l, GL_TEXTURE_HEIGHT) != Math.max(1, h >> l))
          throw new UnsupportedOperationException("native mip chain incomplete");
      return new NativeModelTexture(
          id,
          w,
          h,
          levels,
          min == GL_LINEAR || min == GL_LINEAR_MIPMAP_NEAREST || min == GL_LINEAR_MIPMAP_LINEAR,
          mag == GL_LINEAR,
          min == GL_NEAREST_MIPMAP_LINEAR || min == GL_LINEAR_MIPMAP_LINEAR,
          wrap == GL_REPEAT,
          layers,
          array);
    } finally {
      glActiveTexture(active);
    }
  }

  void sampling(SharedModelTarget.Source source) {
    source.linear = magLinear;
    source.minLinear = minLinear;
    source.mipLinear = mipLinear;
    source.repeat = repeat;
  }
}
