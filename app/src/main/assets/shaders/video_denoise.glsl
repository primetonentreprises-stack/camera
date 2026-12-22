// Averages this frame with the ones before it, lined up by the measured camera
// movement. History is only trusted where it fits what is there now, so moving
// people and cars do not leave trails.
precision mediump float;
uniform FRAME_SAMPLER uFrame;
uniform sampler2D uHistory;
uniform highp vec2 uPixelX; // one video pixel, in frame coordinates
uniform highp vec2 uPixelY;
uniform float uKeep;        // share of history to keep; 0 for the first frame
varying highp vec2 vFrame;
varying highp vec2 vHistory;

void main() {
  vec3 now = texture2D(uFrame, vFrame).rgb;
  vec3 a = texture2D(uFrame, vFrame + uPixelX).rgb;
  vec3 b = texture2D(uFrame, vFrame - uPixelX).rgb;
  vec3 c = texture2D(uFrame, vFrame + uPixelY).rgb;
  vec3 d = texture2D(uFrame, vFrame - uPixelY).rgb;
  vec3 low = min(now, min(min(a, b), min(c, d))) - 0.008;
  vec3 high = max(now, max(max(a, b), max(c, d))) + 0.008;

  vec3 before = texture2D(uHistory, vHistory).rgb;
  vec3 fitted = clamp(before, low, high);
  vec3 off = abs(before - fitted);
  float trust = 1.0 - clamp(max(off.r, max(off.g, off.b)) * 12.0, 0.0, 1.0);
  // Beyond what noise can explain, the difference is real detail that moved.
  vec3 change = abs(before - now);
  trust *= 1.0 - smoothstep(0.03, 0.10, max(change.r, max(change.g, change.b)));
  highp vec2 edge = abs(vHistory - 0.5);
  float inside = step(max(edge.x, edge.y), 0.5);
  gl_FragColor = vec4(mix(now, fitted, uKeep * trust * inside), 1.0);
}
