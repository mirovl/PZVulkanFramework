// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(location=0) in vec2 position;
layout(location=1) in vec2 uv;
layout(location=2) in vec4 color;
layout(location=3) in vec2 depthUv;
layout(location=4) in vec2 maskUv;
layout(location=0) out vec2 texCoord;
layout(location=1) out vec4 tint;
layout(location=2) out vec2 depthCoord;
layout(location=3) out vec2 maskCoord;
layout(push_constant) uniform Params { mat4 projection; float z; float low; float high; int kind; } p;
void main() {
 int kind=p.kind&255;
 vec4 clip=p.projection*vec4(position,(kind==0 || kind==4 || kind==5)?0:p.z,1);
 if((p.kind&255)==0) clip.z=p.z;
 // Vulkan depth range is 0..1. Keep Y for direct upload back into the GL cache.
 clip.z=(clip.z+clip.w)*0.5;
 gl_Position=clip;texCoord=uv;tint=color;depthCoord=depthUv;maskCoord=maskUv;
}
