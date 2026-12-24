// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(location=0) in vec2 position;
layout(location=1) in vec2 uvIn;
layout(location=2) in vec4 colorIn;
layout(location=0) out vec2 uv;
layout(location=1) out vec4 color;
layout(push_constant) uniform Params { mat4 projection; float chunkDepth; } p;
void main(){
    vec4 clip=p.projection*vec4(position,0,1);
    clip.z=(clip.z+clip.w)*0.5;
    gl_Position=clip;
    uv=uvIn;color=colorIn;
}
