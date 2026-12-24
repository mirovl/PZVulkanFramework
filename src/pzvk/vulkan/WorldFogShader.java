// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.regex.*;

/**
 * Preserve measured fog coordinate/border associations. The default-off precision path normalizes
 * noise and isolates side-width quotient refinement; original native shaders and output tolerances
 * are unchanged.
 */
final class WorldFogShader {
  private static final Pattern NORMALIZATION =
      Pattern.compile(
          "\\bvalue\\s*=\\s*0\\.5\\s*\\+\\s*\\(\\s*0\\.50\\s*\\*\\s*\\(\\s*value\\s*/\\s*ampTot\\s*\\)\\s*\\)\\s*;");
  private static final Pattern SIDES_DIVIDE =
      Pattern.compile("\\bsidesWidth\\s*/=\\s*recDim\\s*\\.\\s*x\\s*;");
  private static final Pattern SIDES_WIDTH =
      Pattern.compile(
          "\\bfloat\\s+sidesWidth\\s*=\\s*\\(\\s*32\\.0\\s*\\*\\s*textureInfo\\s*\\.\\s*w\\s*\\)\\s*/\\s*screenInfo\\s*\\.\\s*x\\s*;");
  private static final Pattern BORDER =
      Pattern.compile("\\bfloat\\s+alphaBorders\\s*\\([^)]*\\)\\s*\\{");
  private static final Pattern COORD =
      Pattern.compile(
          "vec2\\s*\\(\\s*fcoord\\.x\\s*\\*\\s*screenInfo\\.x\\s*\\*\\s*scaling\\s*,\\s*fcoord\\.y\\s*\\*\\s*screenInfo\\.y\\s*\\*\\s*scaling\\s*\\)\\s*\\+\\s*worldOffset\\.xy\\s*\\*\\s*scaling");
  private static final Pattern CAMERA =
      Pattern.compile("\\buv\\.[xy]\\s*\\+=\\s*cameraInfo\\.w\\s*;");
  private static final Pattern RECTANGLE_COORD =
      Pattern.compile(
          "\\bvec2\\s+recCoord\\s*=\\s*rectangleInfo\\.xy\\s*/\\s*screenInfo\\.xy\\s*;");
  private static final Pattern RECTANGLE_FLIP =
      Pattern.compile("\\brecCoord\\.y\\s*=\\s*1\\.0\\s*-\\s*recCoord\\.y\\s*;");
  private static final Pattern RECTANGLE_WRITE =
      Pattern.compile("\\brecCoord(?:\\s*\\.[xy]{1,2})?\\s*(?:[+*/-]?=|\\+\\+|--)");
  private static final Pattern DIMENSION =
      Pattern.compile(
          "\\bvec2\\s+recDim\\s*=\\s*vec2\\s*\\(\\s*rectangleInfo\\.z\\s*,\\s*rectangleInfo\\.w\\s*\\)\\s*/\\s*screenInfo\\.xy\\s*;");
  private static final Pattern DIMENSION_WRITE =
      Pattern.compile("\\brecDim(?:\\s*\\.[xy]{1,2})?\\s*(?:[+*/-]?=|\\+\\+|--)");
  private static final Pattern BORDER_Y =
      Pattern.compile(
          "\\bp\\.y\\s*=\\s*\\(\\s*recCoord\\.y\\s*-\\s*coord\\.y\\s*\\)\\s*/\\s*recDim\\.y\\s*;");
  private static final Pattern TOP_HEIGHT =
      Pattern.compile(
          "\\bfloat\\s+height\\s*=\\s*paramInfo\\.x\\s*-\\s*\\(\\s*\\(\\s*paramInfo\\.x\\s*\\*\\s*0\\.5\\s*\\)\\s*\\*\\s*n\\s*\\)\\s*;");
  private static final Pattern BOTTOM_HEIGHT =
      Pattern.compile(
          "\\bheight\\s*=\\s*paramInfo\\.y\\s*-\\s*\\(\\s*\\(\\s*paramInfo\\.y\\s*\\*\\s*0\\.5\\s*\\)\\s*\\*\\s*n2\\s*\\)\\s*;");

  static String coordinates(String source) {
    if (!source.contains("NoiseTexture")
        || !source.contains("fogNoise")
        || !source.contains("alphaBorders")) return source;
    var header = BORDER.matcher(source);
    if (!header.find()) throw new UnsupportedOperationException("Fog border signature changed");
    int begin = header.end(), end = begin, depth = 1;
    for (; end < source.length() && depth > 0; end++) {
      char c = source.charAt(end);
      if (c == '{') depth++;
      else if (c == '}') depth--;
    }
    if (depth != 0) throw new UnsupportedOperationException("Fog border body changed");
    String body = source.substring(begin, end - 1);
    var coord = COORD.matcher(body);
    int count = 0;
    while (coord.find()) count++;
    var camera = CAMERA.matcher(body);
    int offsets = 0;
    while (camera.find()) offsets++;
    if (count != 2 || offsets != 4 || !body.matches("(?s).*\\bvec2\\s+uv\\s*=.*"))
      throw new UnsupportedOperationException("Fog coordinate contract changed");
    body = borders(body);
    String sidesHelper = "";
    if (Boolean.getBoolean("pz.vulkan.exactFogNormalization")) {
      if (source.contains("_pzFogSideQuotient")
          || count(SIDES_WIDTH, body) != 1
          || count(SIDES_DIVIDE, body) != 1)
        throw new UnsupportedOperationException("Fog sides quotient contract changed");
      body =
          SIDES_DIVIDE
              .matcher(body)
              .replaceAll("sidesWidth=_pzFogSideQuotient(sidesWidth,recDim.x);");
      sidesHelper =
          "float _pzFogSideQuotient(float numerator,float denominator){ precise float"
              + " q=numerator/denominator; precise float reciprocal=1.0/denominator; precise float"
              + " residual=fma(-q,denominator,numerator); precise float"
              + " result=fma(residual,reciprocal,q); return result; }\n";
    }
    body =
        COORD
            .matcher(body)
            .replaceAll(
                "fma(_pzFogPixel,vec2(scaling),fma(worldOffset.xy,vec2(scaling),vec2(cameraInfo.w)))");
    body =
        CAMERA.matcher(body).replaceAll("").replaceFirst("\\bvec2\\s+uv\\s*=", "precise vec2 uv =");
    if (!sidesHelper.isEmpty())
      return noise(
          source.substring(0, header.start())
              + sidesHelper
              + source.substring(header.start(), begin)
              + "\nprecise vec2 _pzFogPixel=fcoord*screenInfo.xy;\n"
              + body
              + source.substring(end - 1));
    return noise(
        source.substring(0, begin)
            + "\nprecise vec2 _pzFogPixel=fcoord*screenInfo.xy;\n"
            + body
            + source.substring(end - 1));
  }

  private static int count(Pattern pattern, String source) {
    int count = 0;
    var matcher = pattern.matcher(source);
    while (matcher.find()) count++;
    return count;
  }

  private static String borders(String body) {
    if (count(RECTANGLE_COORD, body) != 1
        || count(RECTANGLE_FLIP, body) != 1
        || count(RECTANGLE_WRITE, body) != 2
        || count(DIMENSION, body) != 1
        || count(DIMENSION_WRITE, body) != 1
        || count(BORDER_Y, body) != 1
        || count(TOP_HEIGHT, body) != 1
        || count(BOTTOM_HEIGHT, body) != 1)
      throw new UnsupportedOperationException("Fog border arithmetic contract changed");
    // The native flip contracts reciprocal multiplication and subtraction. A separate
    // scalar keeps precise p.y from propagating into the unrelated recCoord.x division.
    body =
        RECTANGLE_FLIP
            .matcher(body)
            .replaceAll(
                "precise float _pzFogBorderReciprocalY=1.0/screenInfo.y; precise float"
                    + " _pzFogRecCoordY=fma(-rectangleInfo.y,_pzFogBorderReciprocalY,1.0);"
                    + " recCoord.y=_pzFogRecCoordY;");
    // Native probes: rounded (recCoord.y-coord.y)*(screenInfo.y/rectangleInfo.w),
    // rather than division by the already-rounded recDim.y. Keep p.x unchanged.
    // An approximate divide can place the scale one ULP below the native value.
    // Recover its rounded quotient from the fused residual before multiplying
    // the border delta; no pixel/parameter-specific bias or output clamp is used.
    body =
        BORDER_Y
            .matcher(body)
            .replaceAll(
                "precise float _pzFogBorderDelta=_pzFogRecCoordY-coord.y; precise float"
                    + " _pzFogBorderScale=screenInfo.y/rectangleInfo.w;"
                    + " _pzFogBorderScale=fma(fma(-_pzFogBorderScale,rectangleInfo.w,screenInfo.y),1.0/rectangleInfo.w,_pzFogBorderScale);"
                    + " precise float _pzFogBorderY=_pzFogBorderDelta*_pzFogBorderScale;"
                    + " p.y=_pzFogBorderY;");
    // Native bottom-height bits distinguish a rounded product then subtraction
    // from the fused subtract used by Vulkan before this scoped NoContraction.
    body =
        TOP_HEIGHT
            .matcher(body)
            .replaceAll(
                "precise float _pzFogTopProduct=(paramInfo.x*0.5)*n; precise float"
                    + " height=paramInfo.x-_pzFogTopProduct;");
    return BOTTOM_HEIGHT
        .matcher(body)
        .replaceAll(
            "precise float _pzFogBottomProduct=(paramInfo.y*0.5)*n2;"
                + " height=paramInfo.y-_pzFogBottomProduct;");
  }

  private static String noise(String source) {
    var header = Pattern.compile("\\bfloat\\s+fogNoise\\s*\\([^)]*\\)\\s*\\{").matcher(source);
    if (!header.find()) throw new UnsupportedOperationException("Fog noise signature changed");
    int begin = header.end(), end = begin, depth = 1;
    for (; end < source.length() && depth > 0; end++) {
      char c = source.charAt(end);
      if (c == '{') depth++;
      else if (c == '}') depth--;
    }
    if (depth != 0) throw new UnsupportedOperationException("Fog noise body changed");
    String body = source.substring(begin, end - 1);
    var coord = COORD.matcher(body);
    int count = 0;
    while (coord.find()) count++;
    var motion =
        Pattern.compile(
            "vec2\\s*\\(\\s*uv\\.x\\s*\\+\\s*\\(\\s*scalingInfo\\.x\\s*\\*\\s*scalingMod\\s*\\)\\s*,\\s*uv\\.y\\s*\\+\\s*\\(\\s*scalingInfo\\.y\\s*\\*\\s*scalingMod\\s*\\)\\s*\\)");
    var matches = motion.matcher(body);
    int moves = 0;
    while (matches.find()) moves++;
    if (count != 1 || moves != 3)
      throw new UnsupportedOperationException("Fog noise coordinate contract changed");
    body = COORD.matcher(body).replaceAll("fma(_pzFogNoisePixel,vec2(scaling),_pzFogNoiseWorld)");
    body = motion.matcher(body).replaceAll("fma(scalingInfo.xy,vec2(scalingMod),uv)");
    body =
        body.replaceFirst(
                "\\bvec2\\s+uv\\s*=",
                "precise vec2 _pzFogNoisePixel=fcoord*screenInfo.xy; precise vec2"
                    + " _pzFogNoiseWorld=worldOffset.xy*scaling; precise vec2 uv =")
            .replaceFirst("\\bvec2\\s+uv2\\s*=", "precise vec2 uv2 =");
    if (Boolean.getBoolean("pz.vulkan.exactFogNormalization")) {
      if (count(NORMALIZATION, body) != 1)
        throw new UnsupportedOperationException("Fog noise normalization contract changed");
      body =
          NORMALIZATION
              .matcher(body)
              .replaceAll(
                  "precise float _pzFogNoiseScale=0.5/ampTot;"
                      + " value=fma(value,_pzFogNoiseScale,0.5);");
    }
    return source.substring(0, begin) + body + source.substring(end - 1);
  }
}
