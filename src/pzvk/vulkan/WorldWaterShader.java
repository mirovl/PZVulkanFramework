// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.*;
import java.util.regex.*;

/**
 * Exact installed water input dialect over the common immutable64-byte ABI. Narrow precision
 * transforms retain the measured native operation association.
 */
public final class WorldWaterShader {
  private WorldWaterShader() {}

  /**
   * Native GL drops this unused legacy input before link validation. The generic SPIR-V interface
   * mapper sees declarations first, so remove only that dead declaration. Any actual use stays
   * unsupported; never invent a normal value.
   */
  public static String deadNormal(String source) {
    if (source == null) throw new IllegalArgumentException("Water fragment shader contract");
    Pattern declaration = Pattern.compile("(?m)^\\s*(?:varying|in)\\s+vec3\\s+vertNormal\\s*;");
    Matcher match = declaration.matcher(source);
    int found = 0;
    while (match.find()) found++;
    if (found != 1) throw new IllegalArgumentException("Water unused normal declaration changed");
    String value = declaration.matcher(source).replaceAll("");
    if (Pattern.compile("\\bvertNormal\\b").matcher(value).find())
      throw new IllegalArgumentException("Water active normal varying unsupported");
    return value;
  }

  private static String exact(String source, String pattern, String replacement) {
    var compiled = Pattern.compile(pattern);
    var found = compiled.matcher(source);
    int count = 0;
    while (found.find()) count++;
    if (count != 1) throw new IllegalArgumentException("Water precision expression contract");
    return compiled.matcher(source).replaceFirst(replacement);
  }

  public static String fragment(String source) {
    String value = deadNormal(source);
    Pattern uv =
        Pattern.compile(
            "\\bvec2\\s+uv\\s*=\\s*vec2\\s*\\(\\s*fragCoord\\.x\\s*\\*\\s*WOffset\\.z\\s*\\*\\s*0\\.0*8\\s*,\\s*fragCoord\\.y\\s*\\*\\s*WOffset\\.a\\s*\\*\\s*0\\.0*8\\s*\\)\\s*\\+\\s*WOffset\\.xy\\s*\\*\\s*0\\.0*8\\s*;");
    value =
        exact(
            value,
            uv.pattern(),
            "precise vec2 _pzWaterPixel=fragCoord*WOffset.zw; precise vec2"
                + " _pzWaterWorld=WOffset.xy*0.0008; precise vec2"
                + " uv=fma(_pzWaterPixel,vec2(0.0008),_pzWaterWorld);");
    value =
        exact(
            value,
            "\\bfloat\\s+h\\s*=\\s*dot\\s*\\(\\s*p\\s*,\\s*vec2\\s*\\(\\s*127\\.1\\s*,\\s*311\\.7\\s*\\)\\s*\\)\\s*;",
            "precise float h=fma(p.y,311.7,p.x*127.1);");
    value =
        exact(
            value,
            "\\bvec3\\s+p\\s*=\\s*ro\\s*\\+\\s*rd\\s*\\*\\s*t\\s*;",
            "precise vec3 p=fma(rd,vec3(t),ro);");
    value =
        exact(
            value,
            "42\\.0\\s*\\*\\s*uv\\.x\\s*\\+\\s*18\\.0\\s*\\*\\s*uv\\.y",
            "fma(18.0,uv.y,42.0*uv.x)");
    return value;
  }

  private static final String[] NAMES = {
    "vertex", "color", "aDepth", "aFlow", "aSpeed", "aExternal", "aFragDepth"
  };
  private static final String[] TYPES = {
    "vec2", "vec4", "float", "float", "float", "float", "float"
  };
  private static final String[] VALUES = {
    "vertex.xy", "boneWeights", "normal.x", "normal.y", "normal.z", "uv.x", "uv.y"
  };

  public static String vertex(String source) {
    if (source == null
        || !source.contains("waterDepth")
        || !source.contains("waterFlow")
        || !source.contains("waterSpeed")
        || !source.contains("isExternal")
        || !source.contains("vDepth")
        || !source.contains("ModelViewProjection")
        || source.contains("gl_InstanceID")
        || source.contains("gl_InstanceIndex"))
      throw new IllegalArgumentException("Water vertex shader contract");
    String value = source;
    for (int i = 0; i < NAMES.length; i++) {
      Pattern declaration =
          Pattern.compile(
              "(?m)^\\s*(?:layout\\s*\\([^\\r\\n]*\\)\\s*)?in\\s+"
                  + TYPES[i]
                  + "\\s+"
                  + NAMES[i]
                  + "\\s*;");
      Matcher match = declaration.matcher(value);
      int found = 0;
      while (match.find()) found++;
      if (found != 1) throw new IllegalArgumentException("Water vertex input " + NAMES[i]);
      value = declaration.matcher(value).replaceAll("");
    }
    // Reject any unaccounted vertex attributes before injecting canonical ones.
    if (Pattern.compile("(?m)^\\s*(?:layout\\s*\\([^\\r\\n]*\\)\\s*)?(?:in|attribute)\\s+")
        .matcher(value)
        .find()) throw new IllegalArgumentException("Water extra vertex input");
    // Rewrite references only after declarations are removed. The original vec2
    // position remains a vec2 expression; vec4(vertex.xy,0,1) is unchanged.
    for (int i = 0; i < NAMES.length; i++)
      value = value.replaceAll("\\b" + NAMES[i] + "\\b", Matcher.quoteReplacement("_pzWater" + i));
    for (int i = 0; i < NAMES.length; i++) value = value.replace("_pzWater" + i, VALUES[i]);
    String inputs = "in vec3 vertex;\nin vec3 normal;\nin vec2 uv;\nin vec4 boneWeights;\n";
    Matcher version = Pattern.compile("(?m)^\\s*#version[^\\r\\n]*(?:\\r?\\n|$)").matcher(value);
    if (version.find())
      return value.substring(0, version.end()) + inputs + value.substring(version.end());
    return inputs + value;
  }
}
