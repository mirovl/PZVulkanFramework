// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(location=0) in vec2 uv;
layout(location=1) in vec4 color;
layout(location=0) out vec4 result;
layout(set=0,binding=0) uniform sampler2D colorCache;
layout(set=0,binding=1) uniform sampler2D depthCache;
layout(push_constant) uniform Params { mat4 projection; float chunkDepth; int alphaFunc; float alphaRef; } p;
bool alphaPass(float a){
    switch(p.alphaFunc){
        case 512:return false;
        case 513:return a<p.alphaRef;
        case 514:return a==p.alphaRef;
        case 515:return a<=p.alphaRef;
        case 516:return a>p.alphaRef;
        case 517:return a!=p.alphaRef;
        case 518:return a>=p.alphaRef;
        default:return true;
    }
}
void main(){
    result=texture(colorCache,uv)*color;
    if(!alphaPass(result.a))discard;
    // Match the separately admitted native D24 FLOAT/FTZ operational profile.
    // Resident source depth remains D16; no packed-code quantizer is introduced.
    float depth=clamp(p.chunkDepth+texture(depthCache,uv).r,0.0,1.0);
    if(depth<1.1754943508222875e-38)depth=0.0;
    gl_FragDepth=depth;
}
