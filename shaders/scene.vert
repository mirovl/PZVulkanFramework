// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(location=0) in vec3 position;
layout(location=1) in vec3 normal;
layout(location=2) in vec2 uv;
layout(location=3) in vec4 weights;
layout(location=4) in vec4 joints;
layout(set=1,binding=0,std140) uniform Material {
 mat4 mvp; mat4 model; mat4 bones[60]; vec4 tint; vec4 ambient;
 vec4 direction[5]; vec4 light[5]; vec4 control; vec4 uvKind; vec4 raster;
} m;
layout(location=0) out vec2 texCoord;
layout(location=1) out vec3 transformedNormal;
void main(){
 mat4 transform=m.model;
 if(m.control.w>0.5){
  transform=mat4(0);
  for(int i=0;i<4;i++)if(weights[i]>0)transform+=m.bones[int(joints[i])]*weights[i];
 }
 vec4 world=transform*vec4(position,1);
 world.xyz*=m.control.x;
 vec4 clip=m.mvp*world;
 float origin=(m.mvp*vec4(0,0,0,1)).z;
 clip.z=mix(clip.z,origin,m.control.z)+2*(m.control.y-0.5);
 clip.z=(clip.z+clip.w)*0.5;
 gl_Position=clip;
 transformedNormal=(transform*vec4(normal,0)).xyz;
 texCoord=uv*m.uvKind.xy+m.raster.zw;
}
