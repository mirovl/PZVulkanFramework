// SPDX-License-Identifier: GPL-3.0-only
#version 450
layout(set=0,binding=0) uniform sampler2D image;
layout(location=0) in vec2 texCoord;
layout(location=0) out vec4 result;
// An already rendered image must preserve all RGBA bytes, including alpha 0..2.
// No model lighting, alpha cutout, tint or second premultiplication here.
void main(){ result=texture(image,texCoord); }
