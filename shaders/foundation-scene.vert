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
// Native static and skinned transforms share this forward FMA order.
// CPU probe over actual static visor vertices confirms exact clip coordinates.
// Native skinning rounds each weighted matrix product before addition, but uses
// a forward fused chain for matrix/vector multiplication. Preserve both orders:
// magnified silhouettes and overlapping D16 faces are sensitive to one ULP.
vec4 actorVector(mat4 matrix,vec4 value){
 precise vec4 result=matrix[0]*value.x;
 result=fma(matrix[1],vec4(value.y),result);
 result=fma(matrix[2],vec4(value.z),result);
 return fma(matrix[3],vec4(value.w),result);
}
void main(){
 precise mat4 transform=m.model;
 if(m.control.w>0.5){
  transform=mat4(0);
  for(int i=0;i<4;i++)if(weights[i]>0)transform+=m.bones[int(joints[i])]*weights[i];
 }
 vec4 world=actorVector(transform,vec4(position,1));
 world.xyz*=m.control.x;
 precise vec4 clip=actorVector(m.mvp,world);
 float origin=(m.mvp*vec4(0,0,0,1)).z;
 clip.z+=(origin-clip.z)*m.control.z;
 // Preserve the game's rounding order, including this apparently redundant round trip.
 // Algebraic simplification changes which nearly coplanar face wins strict D16 depth.
 precise float depth=(clip.z+1.0)/2.0;
 depth+=m.control.y-0.5;
 clip.z=depth*2.0-1.0;
#ifndef DEPTH_CLIP_CONTROL
 clip.z=(clip.z+clip.w)*0.5;
#endif
 gl_Position=clip;
 transformedNormal=actorVector(transform,vec4(normal,0)).xyz;
 texCoord=uv*m.uvKind.xy+m.raster.zw;
}
