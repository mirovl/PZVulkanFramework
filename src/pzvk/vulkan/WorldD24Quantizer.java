// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import java.util.Objects;
import java.util.regex.Pattern;

/**
 * Explicit D24 code quantization carried by an order-preserving private D32 proxy. This is neither
 * a native D24 format nor an admission/activation decision. A native GL probe must establish the
 * selected rounding profile before use.
 */
final class WorldD24Quantizer {
  static final int MAX_CODE = 0xffffff;

  enum Profile {
    NEAREST_EVEN,
    NEAREST_AWAY
  }

  private static final String PREFIX = "_pzD24";
  private static final String TRANSLATED_TAIL =
      "\\nvoid main\\(\\)\\{_pzOriginalMain\\(\\);float a=([A-Za-z_][A-Za-z0-9_]*)\\.a;"
          + "int f=int\\(_pzAlpha\\.x\\);float r=_pzAlpha\\.y;"
          + "bool pass=f==519\\|\\|\\(f==513&&a<r\\)\\|\\|\\(f==514&&a==r\\)"
          + "\\|\\|\\(f==515&&a<=r\\)\\|\\|\\(f==516&&a>r\\)"
          + "\\|\\|\\(f==517&&a!=r\\)\\|\\|\\(f==518&&a>=r\\);if\\(!pass\\)discard;\\}\\n\\z";
  private static final Pattern TAIL = Pattern.compile(TRANSLATED_TAIL);
  private static final Pattern MAIN = Pattern.compile("\\bvoid\\s+main\\s*\\(\\s*(?:void)?\\s*\\)");
  private static final Pattern ORIGINAL =
      Pattern.compile("\\bvoid\\s+_pzOriginalMain\\s*\\(\\s*\\)\\s*\\{");
  private static final Pattern EXPLICIT_DEPTH = Pattern.compile("\\bgl_FragDepth\\s*=(?!=)");
  private static final Pattern DEPTH_TOKEN = Pattern.compile("\\bgl_FragDepth\\b");
  private static final Pattern DIRECTIVE = Pattern.compile("(?m)^\\s*#");
  private static final Pattern UNSAFE =
      Pattern.compile(
          "(?m)^\\s*#\\s*(?:extension|pragma)\\b"
              + "|\\bearly_fragment_tests\\b|\\bdepth_(?:any|greater|less|unchanged)\\b"
              + "|\\b(?:buffer|shared|coherent|volatile|restrict)\\b"
              + "|\\b(?:[iu]?image[A-Za-z0-9_]*|atomic[A-Za-z0-9_]*|subpass[A-Za-z0-9_]*|"
              + "interlock[A-Za-z0-9_]*|beginInvocationInterlock[A-Za-z0-9_]*|endInvocationInterlock[A-Za-z0-9_]*)\\b"
              + "|\\bgl_(?:FragStencilRef[A-Za-z0-9_]*|SampleMask[A-Za-z0-9_]*|SampleID|SamplePosition|HelperInvocation)\\b");

  private WorldD24Quantizer() {}

  static int codeNearestEven(float depth) {
    return code(depth, false);
  }

  static int codeNearestAway(float depth) {
    return code(depth, true);
  }

  private static int code(float depth, boolean away) {
    if (!Float.isFinite(depth)) throw new IllegalArgumentException("Non-finite D24 depth");
    if (depth <= 0) return 0;
    if (depth >= 1) return MAX_CODE;
    int bits = Float.floatToRawIntBits(depth), exponent = bits >>> 23;
    // These values are strictly below half of the smallest D24 step.
    if (exponent < 102) return 0;
    int significand = (bits & 0x7fffff) | 0x800000;
    int shift = 150 - exponent; // 24..48 for finite 0 < depth < 1.
    long product = (long) significand * MAX_CODE;
    int floor = (int) (product >>> shift);
    long remainder = product & ((1L << shift) - 1);
    long half = 1L << (shift - 1);
    return floor + (remainder > half || remainder == half && (away || (floor & 1) != 0) ? 1 : 0);
  }

  /** P(q)=q*2^-24, exactly representable; MAX_CODE maps to nextDown(1). */
  static int proxyBits(int code) {
    if (code < 0 || code > MAX_CODE) throw new IllegalArgumentException("D24 code range");
    return Float.floatToRawIntBits(Math.scalb((float) code, -24));
  }

  /** Accept canonical proxy values only, not an arbitrary D32 depth sample. */
  static int proxyCode(float proxy) {
    if (!Float.isFinite(proxy) || proxy < 0 || proxy >= 1)
      throw new IllegalArgumentException("D24 proxy range");
    int code = (int) Math.scalb(proxy, 24);
    if (proxyBits(code) != Float.floatToRawIntBits(proxy))
      throw new IllegalArgumentException("Noncanonical D24 proxy");
    return code;
  }

  /**
   * GLSL 450, Shader capability only: 32-bit floats/integers and umulExtended. Finite inputs are an
   * admission precondition. This helper has no post-draw native fallback, resource access, device
   * feature request or runtime profile selection.
   */
  static String helperSource() {
    return """
    uint _pzD24Round(float depth, bool away) {
        uint bits=floatBitsToUint(depth);
        if((bits&0x80000000u)!=0u)return 0u;
        if(bits>=0x3f800000u)return 0xffffffu;
        uint exponent=bits>>23u;
        if(exponent<102u)return 0u;
        uint significand=(bits&0x7fffffu)|0x800000u;
        uint hi,lo;
        umulExtended(significand,0xffffffu,hi,lo);
        uint shift=150u-exponent;
        uint floorCode,tail,half;
        bool greater,equal;
        if(shift>32u) {
            uint upperShift=shift-32u;
            floorCode=hi>>upperShift;
            tail=hi&((1u<<upperShift)-1u);
            half=1u<<(upperShift-1u);
            greater=tail>half||(tail==half&&lo!=0u);
            equal=tail==half&&lo==0u;
        } else if(shift==32u) {
            floorCode=hi;
            greater=lo>0x80000000u;
            equal=lo==0x80000000u;
        } else {
            floorCode=(lo>>shift)|(hi<<(32u-shift));
            tail=lo&((1u<<shift)-1u);
            half=1u<<(shift-1u);
            greater=tail>half;
            equal=tail==half;
        }
        return floorCode+uint(greater||(equal&&(away||(floorCode&1u)!=0u)));
    }
    uint _pzD24CodeNearestEven(float depth){return _pzD24Round(depth,false);}
    uint _pzD24CodeNearestAway(float depth){return _pzD24Round(depth,true);}
    float _pzD24Proxy(uint code){return float(code)*0.000000059604644775390625;}
    uint _pzD24ProxyCode(float proxy){return uint(proxy*16777216.0);}
    """;
  }

  /**
   * A candidate transform for the probe. Calling it does not establish that native GL implements
   * this profile and must not activate a runtime path.
   */
  static String wrapFragment(String source) {
    return wrapFragment(source, Profile.NEAREST_EVEN);
  }

  static String wrapFragment(String source, Profile profile) {
    Objects.requireNonNull(profile, "D24 rounding profile");
    if (source == null || source.length() > 0x100000 || !source.startsWith("#version 450\n"))
      throw new UnsupportedOperationException("D24 requires bounded translated GLSL 450");
    String clean = source.replaceAll("(?s)/\\*.*?\\*/|(?m)//[^\\r\\n]*", "");
    if (source.contains(PREFIX)
        || UNSAFE.matcher(clean).find()
        || DIRECTIVE.matcher(clean.substring(clean.indexOf('\n') + 1)).find())
      throw new UnsupportedOperationException(
          "D24 fragment has unsupported execution or side effects");
    var tail = TAIL.matcher(source);
    if (!tail.find()
        || MAIN.matcher(clean).results().count() != 1
        || ORIGINAL.matcher(clean).results().count() != 1)
      throw new UnsupportedOperationException("D24 translated fragment wrapper changed");
    auditDepth(clean);
    String rewritten = source.replaceAll("\\bgl_FragDepth\\b", "_pzD24Depth");
    var rewrittenTail = TAIL.matcher(rewritten);
    if (!rewrittenTail.find())
      throw new UnsupportedOperationException("D24 wrapper rewrite mismatch");
    int main = rewrittenTail.start() + 1;
    rewritten =
        rewritten.substring(0, main)
            + rewritten
                .substring(main)
                .replaceFirst("void main\\(\\)", "void _pzD24TranslatedMain()");
    int versionEnd = rewritten.indexOf('\n') + 1;
    rewritten =
        rewritten.substring(0, versionEnd)
            + "float _pzD24Depth;\n"
            + helperSource()
            + rewritten.substring(versionEnd);
    String quantizer =
        profile == Profile.NEAREST_EVEN ? "_pzD24CodeNearestEven" : "_pzD24CodeNearestAway";
    return rewritten
        + "\nvoid main(){_pzD24Depth=gl_FragCoord.z;_pzD24TranslatedMain();"
        + "gl_FragDepth=_pzD24Proxy("
        + quantizer
        + "(_pzD24Depth));}\n";
  }

  /**
   * Reuse only the source contract. No integer quantizer is emitted or executed. The separately
   * observed native profile clamps depth and flushes subnormals.
   */
  static String wrapFloatFragment(String source) {
    String candidate = wrapFragment(source);
    String old = "gl_FragDepth=_pzD24Proxy(_pzD24CodeNearestEven(_pzD24Depth));";
    if (candidate.indexOf(old) < 0
        || candidate.indexOf(old) != candidate.lastIndexOf(old)
        || candidate.indexOf(helperSource()) < 0)
      throw new UnsupportedOperationException("Float depth wrapper contract changed");
    return candidate
        .replace(helperSource(), "")
        .replace(
            old,
            "_pzD24Depth=clamp(_pzD24Depth,0.0,1.0);"
                + "if(_pzD24Depth<1.1754943508222875e-38)_pzD24Depth=0.0;gl_FragDepth=_pzD24Depth;");
  }

  /** A narrow syntactic producer contract, not a general GLSL control-flow proof. */
  private static void auditDepth(String source) {
    var original = ORIGINAL.matcher(source);
    if (!original.find()) throw new UnsupportedOperationException("D24 original main absent");
    int open = original.end() - 1, close = -1, braces = 1;
    for (int at = open + 1; at < source.length(); at++) {
      char value = source.charAt(at);
      if (value == '{') braces++;
      else if (value == '}' && --braces == 0) {
        close = at;
        break;
      }
    }
    if (close < 0
        || Pattern.compile("\\breturn\\b").matcher(source.substring(open + 1, close)).find())
      throw new UnsupportedOperationException(
          "D24 original main has unsupported return/control flow");
    var depth = DEPTH_TOKEN.matcher(source);
    if (depth.results().count() != 1
        || !depth.reset().find()
        || depth.start() <= open
        || depth.end() >= close
        || !EXPLICIT_DEPTH.matcher(source.substring(depth.start())).lookingAt())
      throw new UnsupportedOperationException(
          "D24 requires one direct FragDepth output assignment");
    int statement = depth.start() - 1;
    while (statement > open && Character.isWhitespace(source.charAt(statement))) statement--;
    char previous = source.charAt(statement);
    if (previous != ';' && previous != '{' && previous != '}')
      throw new UnsupportedOperationException(
          "D24 depth assignment is not an unconditional statement");
    int parentheses = 0, brackets = 0;
    braces = 1;
    for (int at = open + 1; at < depth.start(); at++) {
      switch (source.charAt(at)) {
        case '{' -> braces++;
        case '}' -> braces--;
        case '(' -> parentheses++;
        case ')' -> parentheses--;
        case '[' -> brackets++;
        case ']' -> brackets--;
        default -> {}
      }
    }
    if (braces != 1 || parentheses != 0 || brackets != 0)
      throw new UnsupportedOperationException(
          "D24 depth assignment is not at original main statement level");
  }
}
