// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(set=0,binding=0) uniform sampler2D colors;
layout(set=1,binding=0) uniform sampler2D depths;
layout(push_constant) uniform Region { ivec2 origin; } area;
layout(location=0) out vec4 result;
void main(){ivec2 p=ivec2(gl_FragCoord.xy)-area.origin;vec4 color=texelFetch(colors,p,0);if(color.a==0)discard;result=color;gl_FragDepth=texelFetch(depths,p,0).r;}
