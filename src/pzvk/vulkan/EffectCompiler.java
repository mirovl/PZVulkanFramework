// SPDX-License-Identifier: GPL-3.0-only
package pzvk.vulkan;

import static org.lwjgl.util.shaderc.Shaderc.*;

import java.nio.ByteBuffer;

/**
 * GLSL author function -> Vulkan compute pass. Used by one compiler worker, never Lua/render
 * threads.
 */
public final class EffectCompiler {
  private EffectCompiler() {}

  public static byte[] compile(String name, String source) {
    if (source.length() > 65536) throw new IllegalArgumentException("Shader source exceeds 64 KiB");
    if (source.matches("(?s).*#\\s*(include|version|extension).*"))
      throw new IllegalArgumentException(
          "Use an effect() function; includes/version/extensions are supplied by the framework");
    String wrapped = wrap(source);
    return SpirvCache.getOrCompile(
        name, shaderc_compute_shader, wrapped, () -> compileUncached(name, wrapped));
  }

  private static byte[] compileUncached(String name, String wrapped) {
    long compiler = shaderc_compiler_initialize(),
        options = shaderc_compile_options_initialize(),
        result = 0;
    try {
      if (compiler == 0 || options == 0)
        throw new IllegalStateException("Cannot initialize shader compiler");
      shaderc_compile_options_set_target_env(
          options, shaderc_target_env_vulkan, shaderc_env_version_vulkan_1_1);
      shaderc_compile_options_set_optimization_level(
          options, shaderc_optimization_level_performance);
      result =
          shaderc_compile_into_spv(
              compiler, wrapped, shaderc_compute_shader, name, "main", options);
      if (result == 0) throw new IllegalArgumentException("Shader compiler returned no result");
      if (shaderc_result_get_compilation_status(result) != shaderc_compilation_status_success)
        throw new IllegalArgumentException(shaderc_result_get_error_message(result));
      ByteBuffer b = shaderc_result_get_bytes(result);
      if (b == null || b.remaining() > 1024 * 1024)
        throw new IllegalArgumentException("Compiled shader exceeds 1 MiB");
      byte[] bytes = new byte[b.remaining()];
      b.get(bytes);
      return bytes;
    } finally {
      if (result != 0) shaderc_result_release(result);
      if (options != 0) shaderc_compile_options_release(options);
      if (compiler != 0) shaderc_compiler_release(compiler);
    }
  }

  static String wrap(String source) {
    return """
    #version 450
    layout(local_size_x=8,local_size_y=8) in;
    layout(set=0,binding=0,std430) readonly buffer PZInput { uint pixels[]; } _pzInput;
    layout(set=0,binding=1,std430) writeonly buffer PZOutput { uint pixels[]; } _pzOutput;
    layout(set=0,binding=2,std430) readonly buffer PZResources { uint words[]; } _pzResources;
    layout(set=0,binding=3,std430) readonly buffer PZWorldColor { uint pixels[]; } _pzWorldColor;
    layout(set=0,binding=4,std430) readonly buffer PZWorldDepth { float depth[]; } _pzWorldDepth;
    layout(set=0,binding=5,std430) readonly buffer PZHistory { uint pixels[]; } _pzHistory;
    layout(push_constant) uniform PZData { vec4 frame; vec4 values[4]; ivec4 resources; } pz;
    uvec4 _pzResource(int slot){if(slot<0||slot>3)return uvec4(0);uint h=uint(pz.resources[slot])*4u;return uvec4(_pzResources.words[h],_pzResources.words[h+1u],_pzResources.words[h+2u],_pzResources.words[h+3u]);}
    vec2 textureSize(int slot){uvec4 r=_pzResource(slot);return (r.w==1u||r.w==2u)?vec2(r.yz):vec2(0);}
    vec4 sampleTexture(int slot,vec2 uv){uvec4 r=_pzResource(slot);if((r.w!=1u&&r.w!=2u)||any(isnan(uv))||any(isinf(uv)))return vec4(0);uvec2 p=uvec2(clamp(uv*vec2(r.yz),vec2(0),vec2(r.yz)-1.0));return unpackUnorm4x8(_pzResources.words[r.x+p.y*r.y+p.x]);}
    // Depth of a managed render target only, never the native game's world depth.
    float sampleTargetDepth(int slot,vec2 uv){uvec4 r=_pzResource(slot);if(r.w!=2u||any(isnan(uv))||any(isinf(uv)))return 1.0;uvec2 p=uvec2(clamp(uv*vec2(r.yz),vec2(0),vec2(r.yz)-1.0));uint pixel=p.y*r.y+p.x;uint packed=_pzResources.words[r.x+r.y*r.z+pixel/2u];return float((packed>>((pixel%2u)*16u))&65535u)/65535.0;}
    int bufferLength(int slot){uvec4 r=_pzResource(slot);return r.w==3u?int(r.y):0;}
    float readBuffer(int slot,int index){uvec4 r=_pzResource(slot);return r.w==3u&&index>=0&&uint(index)<r.y?uintBitsToFloat(_pzResources.words[r.x+uint(index)]):0.0;}
    vec2 resolution(){return pz.frame.xy;}
    float timeSeconds(){return pz.frame.z;}
    float historyAvailable(){return pz.frame.w;}
    float parameter(int i){return pz.values[clamp(i,0,15)/4][clamp(i,0,15)%4];}
    vec4 _pzFetch(ivec2 p){
      p=clamp(p,ivec2(0),ivec2(resolution())-1);
      return unpackUnorm4x8(_pzInput.pixels[p.y*int(resolution().x)+p.x]);
    }
    vec4 sampleScene(vec2 uv){
      if(any(isnan(uv))||any(isinf(uv)))return vec4(0);
      vec2 p=clamp(uv*resolution()-0.5,vec2(0.0),resolution()-1.0);
      ivec2 a=ivec2(floor(p));vec2 f=fract(p);
      return mix(mix(_pzFetch(a),_pzFetch(a+ivec2(1,0)),f.x),mix(_pzFetch(a+ivec2(0,1)),_pzFetch(a+ivec2(1,1)),f.x),f.y);
    }
    // Original post-composition world color for this frame (stable across multi-pass packages).
    vec4 sampleWorldColor(vec2 uv){
      if(any(isnan(uv))||any(isinf(uv)))return vec4(0);
      ivec2 p=clamp(ivec2(uv*resolution()),ivec2(0),ivec2(resolution())-1);
      return unpackUnorm4x8(_pzWorldColor.pixels[p.y*int(resolution().x)+p.x]);
    }
    // Destination FBO depth at effect time (0..1). Returns 1 when depth capture is unavailable.
    float sampleWorldDepth(vec2 uv){
      if(any(isnan(uv))||any(isinf(uv)))return 1.0;
      ivec2 p=clamp(ivec2(uv*resolution()),ivec2(0),ivec2(resolution())-1);
      float z=_pzWorldDepth.depth[p.y*int(resolution().x)+p.x];
      return any(isnan(vec2(z)))||isinf(z)?1.0:clamp(z,0.0,1.0);
    }
    // Previous enabled-effect frame color; black until historyAvailable()>0.
    vec4 sampleHistory(vec2 uv){
      if(historyAvailable()<0.5||any(isnan(uv))||any(isinf(uv)))return vec4(0);
      ivec2 p=clamp(ivec2(uv*resolution()),ivec2(0),ivec2(resolution())-1);
      return unpackUnorm4x8(_pzHistory.pixels[p.y*int(resolution().x)+p.x]);
    }
    #line 1
    """
        + source
        + """

        #line 10001
        void main(){
          ivec2 pixel=ivec2(gl_GlobalInvocationID.xy);
          if(any(greaterThanEqual(pixel,ivec2(resolution()))))return;
          vec2 uv=(vec2(pixel)+0.5)/resolution();
          vec4 original=sampleScene(uv);
          vec4 color=effect(uv,original);
          if(any(isnan(color))||any(isinf(color)))color=original;
          _pzOutput.pixels[pixel.y*int(resolution().x)+pixel.x]=packUnorm4x8(vec4(clamp(color.rgb,0.0,1.0),original.a));
        }
        """;
  }
}
