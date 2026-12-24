// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(location=0) in vec2 uv;
layout(location=1) in vec4 color;
layout(location=0) out vec4 result;
layout(set=0,binding=0) uniform sampler2D image;
layout(push_constant) uniform Params { vec2 extent; float alphaRef; int alphaFunc; } p;
void main(){
    result=texture(image,uv)*color;
    float a=result.a, b=p.alphaRef;
    bool pass=p.alphaFunc==519 || (p.alphaFunc==513 && a<b) || (p.alphaFunc==514 && a==b)
      || (p.alphaFunc==515 && a<=b) || (p.alphaFunc==516 && a>b)
      || (p.alphaFunc==517 && a!=b) || (p.alphaFunc==518 && a>=b);
    if(!pass) discard;
}
