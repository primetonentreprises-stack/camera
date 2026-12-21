#version 100
// Step 1: a small copy of the frame holding brightness and squared brightness,
// each packed into two 8-bit channels.
precision highp float;
uniform sampler2D uTexSampler;
uniform vec2 uCell; // size of one small-map pixel, in texture coordinates
varying vec2 vUv;

vec2 pack(float v) {
  float s = floor(clamp(v, 0.0, 1.0) * 65535.0 + 0.5);
  float hi = floor(s / 256.0);
  return vec2(hi, s - hi * 256.0) / 255.0;
}

void main() {
  float mean = 0.0;
  float square = 0.0;
  for (int y = 0; y < 4; y++) {
    for (int x = 0; x < 4; x++) {
      vec2 offset = (vec2(float(x), float(y)) + 0.5) / 4.0 - 0.5;
      float luma = dot(texture2D(uTexSampler, vUv + offset * uCell).rgb, vec3(0.2126, 0.7152, 0.0722));
      mean += luma;
      square += luma * luma;
    }
  }
  gl_FragColor = vec4(pack(mean / 16.0), pack(square / 16.0));
}
