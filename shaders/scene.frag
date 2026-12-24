// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(set=0,binding=0) uniform sampler2D image;
layout(set=1,binding=0,std140) uniform Material {
 mat4 mvp; mat4 model; mat4 bones[60]; vec4 tint; vec4 ambient;
 vec4 direction[5]; vec4 light[5]; vec4 control; vec4 uvKind; vec4 raster;
} m;
layout(location=0) in vec2 texCoord;
layout(location=1) in vec3 transformedNormal;
layout(location=0) out vec4 result;
vec3 hue(vec3 c,float shift){
 float hi=max(c.r,max(c.g,c.b)),lo=min(c.r,min(c.g,c.b)),d=hi-lo;
 float h=d<0.000001?0:(hi==c.r?(c.g-c.b)/d:hi==c.g?(c.b-c.r)/d+2:(c.r-c.g)/d+4)/6;
 vec3 rgb=clamp(abs(fract(vec3(h+shift)+vec3(0,2.0/3.0,1.0/3.0))*6-3)-1,0,1);
 return hi*mix(vec3(1),rgb,hi<0.000001?0:d/hi);
}
void main(){
 vec4 sampleColor=texture(image,texCoord);
 if(sampleColor.a<0.01)discard;
 if(m.uvKind.w!=0)sampleColor.rgb=hue(sampleColor.rgb,m.uvKind.w);
 vec3 illumination=vec3(1);
 if(m.uvKind.z<0.5){
  vec3 n=normalize(transformedNormal);
  illumination=m.ambient.rgb;
  for(int i=0;i<5;i++){
   float len=length(m.direction[i].xyz);
   if(len>0)illumination+=m.light[i].rgb*max(dot(n,m.direction[i].xyz/len),0);
  }
  illumination=min(illumination,vec3(1));
 }
 float a=sampleColor.a*m.tint.a;int test=int(m.raster.x);float ref=m.raster.y;
 if(test==512||(test==513&&!(a<ref))||(test==514&&a!=ref)||(test==515&&!(a<=ref))||(test==516&&!(a>ref))||(test==517&&a==ref)||(test==518&&!(a>=ref)))discard;
 result=vec4(sampleColor.rgb*m.tint.rgb*illumination*m.tint.a,sampleColor.a*m.tint.a);
}
