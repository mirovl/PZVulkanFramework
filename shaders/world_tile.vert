// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(location=0) in vec2 position;
layout(location=1) in vec2 uvIn;
layout(location=2) in vec4 colorIn;
layout(location=0) out vec2 uv;
layout(location=1) out vec4 color;
layout(push_constant) uniform Params { vec2 extent; float chunkDepth; float padding; } p;
void main(){
    gl_Position=vec4(position/p.extent*2.0-1.0,0.0,1.0);
    uv=uvIn;
    color=colorIn;
}
