// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.lang.reflect.Field;
import zombie.core.opengl.ShaderUniformSetter;

/** Read-only bridge to B42's pooled uniform chain. Never invokes or releases the game setters. */
final class TileUniformChain {
  interface Consumer {
    void uniform(int location, int components, float number, int integer);
  }

  private static Field field(String name) {
    try {
      var f = ShaderUniformSetter.class.getDeclaredField(name);
      f.setAccessible(true);
      return f;
    } catch (Exception e) {
      throw new IllegalStateException("B42 uniform layout changed: " + name, e);
    }
  }

  private static final Field TYPE = field("type"),
      LOC = field("location"),
      F1 = field("f1"),
      I1 = field("i1"),
      NEXT = field("next");

  static void read(Object head, Consumer consumer) {
    if (!(head instanceof ShaderUniformSetter))
      throw new UnsupportedOperationException("custom shader drawer");
    try {
      int count = 0;
      for (Object value = head; value != null; value = NEXT.get(value)) {
        if (++count > 256)
          throw new UnsupportedOperationException("oversized/cyclic uniform chain");
        int loc = LOC.getInt(value);
        String type = String.valueOf(TYPE.get(value));
        if (loc < 0 || type.equals("NIL")) continue;
        if (type.equals("Uniform1f")) consumer.uniform(loc, 1, F1.getFloat(value), 0);
        else if (type.equals("Uniform1i")) consumer.uniform(loc, -1, 0, I1.getInt(value));
        else throw new UnsupportedOperationException("tile uniform " + type);
      }
    } catch (IllegalAccessException e) {
      throw new UnsupportedOperationException("B42 uniform layout", e);
    }
  }
}
