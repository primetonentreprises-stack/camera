#version 100
// Steps 2 and 3: edge-aware smoothing (a guided filter) of the small map.
// uSolve = 1 turns averages into filter weights; uSolve = 0 smooths the weights.
precision highp float;
uniform sampler2D uTexSampler;
uniform vec2 uTexel;
uniform float uSolve;
varying vec2 vUv;

const float EDGE = 0.01; // smaller keeps more edges, larger evens out more texture

float unpack(vec2 v) {
  vec2 b = floor(v * 255.0 + 0.5);
  return (b.x * 256.0 + b.y) / 65535.0;
}

vec2 pack(float v) {
  float s = floor(clamp(v, 0.0, 1.0) * 65535.0 + 0.5);
  float hi = floor(s / 256.0);
  return vec2(hi, s - hi * 256.0) / 255.0;
}

void main() {
  vec2 sum = vec2(0.0);
  for (int y = -4; y <= 4; y++) {
    for (int x = -4; x <= 4; x++) {
      vec2 at = clamp(vUv + vec2(float(x), float(y)) * uTexel, uTexel * 0.5, 1.0 - uTexel * 0.5);
      vec4 t = texture2D(uTexSampler, at);
      sum += vec2(unpack(t.rg), unpack(t.ba));
    }
  }
  sum /= 81.0;
  float variance = max(sum.y - sum.x * sum.x, 0.0);
  float a = variance / (variance + EDGE);
  vec2 solved = vec2(a, sum.x * (1.0 - a));
  vec2 result = mix(sum, solved, uSolve);
  gl_FragColor = vec4(pack(result.x), pack(result.y));
}
