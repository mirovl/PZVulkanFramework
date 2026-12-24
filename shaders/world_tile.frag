// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(location=0) in vec2 uv;
layout(location=1) in vec4 color;
layout(location=0) out vec4 result;
layout(set=0,binding=0) uniform sampler2D colorCache;
layout(set=0,binding=1) uniform sampler2D depthCache;
layout(push_constant) uniform Params { vec2 extent; float chunkDepth; float padding; } p;
void main(){
    result=texture(colorCache,uv)*color;
    gl_FragDepth=clamp(p.chunkDepth+texture(depthCache,uv).r,0.0,1.0);
}
