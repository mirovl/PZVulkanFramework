// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(set=0,binding=0) uniform sampler2D sourceImage;
layout(set=2,binding=0) uniform sampler2D maskImage;
layout(set=1,binding=0,std140) uniform Material {
 mat4 mvp; mat4 model; mat4 bones[60]; vec4 tint; vec4 ambient;
 vec4 direction[5]; vec4 light[5]; vec4 control; vec4 uvKind; vec4 raster;
} m;
layout(location=0) in vec2 texCoord;
layout(location=1) in vec3 unusedNormal;
layout(location=0) out vec4 color;
// Hue conversion follows the native material's HSV convention (period one).
vec3 hueShift(vec3 c,float shift){
 vec4 K=vec4(0,-1.0/3.0,2.0/3.0,-1);
 vec4 a=mix(vec4(c.bg,K.wz),vec4(c.gb,K.xy),step(c.b,c.g));
 vec4 b=mix(vec4(a.xyw,c.r),vec4(c.r,a.yzx),step(a.x,c.r));
 float delta=b.x-min(b.w,b.y);
 vec3 hsv=vec3(abs(b.z+(b.w-b.y)/(6.0*delta+1e-10)),delta/(b.x+1e-10),b.x);
 hsv.x+=shift;while(hsv.x>1)hsv.x-=2;while(hsv.x< -1)hsv.x+=2;
 vec3 p=abs(fract(hsv.xxx+vec3(1,2.0/3.0,1.0/3.0))*6-3);
 return hsv.z*mix(vec3(1),clamp(p-1,0,1),hsv.y);
}
float paddedMask(vec2 uv,float radius){
 float alpha=texture(maskImage,uv).a;
 if(alpha>=.99||radius<=.00001)return alpha;
 for(int y=-1;y<=1;y++)for(int x=-1;x<=1;x++)if(x!=0||y!=0)alpha=max(alpha,texture(maskImage,clamp(uv+vec2(x,y)*radius,0,1)).a);
 return alpha;
}
void main(){
 vec4 source=texture(sourceImage,texCoord);int mode=int(m.raster.y);
 if(mode==2||mode==5||mode==11){
  float mask=texture(maskImage,texCoord).a;
  float shapedMask=1-pow(1-mask,3);
  float coverage=(1-pow(1-source.a,3))*shapedMask;
  if(mode!=2)coverage=clamp(coverage+shapedMask*clamp(m.uvKind.z-1,0,.6),0,1);
  float strength=clamp(m.uvKind.z,0,1);
  float alpha=strength>0?clamp(coverage-(1-strength),0,1)/strength:0;
  vec3 rgb=source.rgb;if(mode!=5)rgb.r=mode==2?.5:m.ambient.w;
  color=vec4(rgb*alpha,alpha);
 }else{
  if(mode>=6&&mode<=8)source.a*=paddedMask(texCoord,m.ambient.x);
  if(mode==9||mode==10){
   float mask=mode==9?texture(maskImage,texCoord).a:paddedMask(texCoord,m.ambient.x);
   float coverage=clamp((mask-m.ambient.y)/(m.ambient.z-m.ambient.y),0,1);
   source.a*=mode==9?1-coverage:coverage;
  }
  if(mode==3||mode==4||mode==8)source.rgb*=m.tint.rgb;
  if(mode==4||mode==7)source.rgb=hueShift(source.rgb,m.uvKind.w);
  color=source;
 }
}
