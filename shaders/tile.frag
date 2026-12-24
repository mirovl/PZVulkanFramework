// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(set=0,binding=0) uniform sampler2D diffuseImage;
layout(set=1,binding=0) uniform sampler2D depthImage;
layout(set=2,binding=0) uniform sampler2D maskImage;
layout(location=0) in vec2 texCoord;
layout(location=1) in vec4 tint;
layout(location=2) in vec2 depthCoord;
layout(location=3) in vec2 maskCoord;
layout(location=0) out vec4 result;
layout(push_constant) uniform Params { mat4 projection; float z; float low; float high; int kind; } p;
bool alphaPass(float value) {
 if((p.kind&256)==0) return true;
 int code=(p.kind>>12)&15;
 float reference=code==0?0.0:code==1?0.02:code==2?0.1:code==3?0.5:1.0;
 int comparison=(p.kind>>9)&7;
 if(comparison==0) return value>reference;
 if(comparison==1) return value<reference;
 if(comparison==2) return value==reference;
 if(comparison==3) return value<=reference;
 if(comparison==4) return value!=reference;
 if(comparison==5) return value>=reference;
 return comparison==6;
}
void main() {
 vec4 texel=texture(diffuseImage,texCoord);
 int kind=p.kind&255;
 if(kind==6) {
   vec4 cutaway=texture(maskImage,maskCoord);
   if(cutaway.g+cutaway.b>0.0) discard;
   result=texel*cutaway.rrra;
   result*=tint;
   result.rgb*=tint.a;
   float value=texture(depthImage,depthCoord).r;
   if(result.a*value*cutaway.a>0.0) {
     if(!alphaPass(result.a)) discard;
     gl_FragDepth=((p.high-p.low)*value)+p.low;
     return;
   }
   discard;
 }
 if(kind==4 || kind==5) {
   // Native CircleStencil binds cutaway at unit1/UV2, depth at unit2/UV3.
   vec4 cutaway=texture(depthImage,depthCoord);
   if((cutaway.r>0.0)!=(kind==5)) discard;
   result=texel;
   result.rgb*=tint.rgb;
   result*=cutaway.rrra;
   result.rgb+=0.75*cutaway.b;
   result.a=max(result.a,cutaway.b*cutaway.a);
   result.a=max(result.a,cutaway.g*cutaway.a);
   result.rgb-=cutaway.g;
   result.a*=tint.a;
   float value=texture(maskImage,maskCoord).r;
   if(result.a==0.0 || value==0.0) discard;
   if(!alphaPass(result.a)) discard;
   gl_FragDepth=((p.high-p.low)*value)+p.low;
   return;
 }
 result=texel*tint;
 if(!alphaPass(result.a)) discard;
 if(kind==0) {
   if(result.a==0) discard;
   gl_FragDepth=gl_FragCoord.z;
 } else {
   float value=texture(depthImage,depthCoord).r;
   if(value<=0 || (kind==2 && texel.a<=0.8) || (kind==3 && texture(maskImage,maskCoord).a<=0)) discard;
   result.rgb*=tint.a;
   gl_FragDepth=mix(p.low,p.high,value);
 }
}
