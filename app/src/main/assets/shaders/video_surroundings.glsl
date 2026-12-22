// Edge-aware smoothing (a guided filter) of the small map, in two passes.
// uSolve = 1 turns averages into weights, still packed.
// uSolve = 0 smooths those weights and writes them plain, for filtered lookup.
precision highp float;
uniform sampler2D uMap;
uniform vec2 uStep;
uniform vec2 uHalfTexel;
uniform float uSolve;
varying highp vec2 vPicture;

const float EDGE = 0.01; // smaller keeps more edges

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
  for (int y = -3; y <= 3; y++) {
    for (int x = -3; x <= 3; x++) {
      vec4 t = texture2D(uMap, clamp(vPicture + vec2(float(x), float(y)) * uStep, uHalfTexel, 1.0 - uHalfTexel));
      sum += vec2(unpack(t.rg), unpack(t.ba));
    }
  }
  sum /= 49.0;
  float variance = max(sum.y - sum.x * sum.x, 0.0);
  float a = variance / (variance + EDGE);
  gl_FragColor = mix(vec4(sum, 0.0, 1.0), vec4(pack(a), pack(sum.x * (1.0 - a))), uSolve);
}
