#version 100
// Step 4: adjust each area by its own surrounding brightness.
// Black stays black, dark subjects are lifted, bright areas are held back.
precision highp float;
uniform sampler2D uTexSampler;
uniform sampler2D uMapSampler;
uniform vec2 uMapSize;
uniform float uStrength; // 0 = camera's own picture, 1 = full look
varying vec2 vUv;

const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
const float SHADOW_LIFT = 0.45;
const float HIGHLIGHT_HOLD = 0.035;
const float LOCAL_CONTRAST = 0.25;
const float VIBRANCE = 0.14;

float unpack(vec2 v) {
  vec2 b = floor(v * 255.0 + 0.5);
  return (b.x * 256.0 + b.y) / 65535.0;
}

vec2 mapAt(vec2 cell) {
  vec4 t = texture2D(uMapSampler, (clamp(cell, vec2(0.0), uMapSize - 1.0) + 0.5) / uMapSize);
  return vec2(unpack(t.rg), unpack(t.ba));
}

void main() {
  vec3 source = texture2D(uTexSampler, vUv).rgb;
  float luma = dot(source, LUMA);

  // Packed values cannot use hardware filtering, so blend four cells by hand.
  vec2 p = vUv * uMapSize - 0.5;
  vec2 cell = floor(p);
  vec2 f = p - cell;
  vec2 weights = mix(
      mix(mapAt(cell), mapAt(cell + vec2(1.0, 0.0)), f.x),
      mix(mapAt(cell + vec2(0.0, 1.0)), mapAt(cell + vec2(1.0, 1.0)), f.x), f.y);
  float base = clamp(weights.x * luma + weights.y, 0.0, 1.0);
  float detail = luma - base;

  float dark = 1.0 - base;
  float toned = base + SHADOW_LIFT * base * dark * dark * dark
      - HIGHLIGHT_HOLD * smoothstep(0.65, 1.0, base);
  // Fine contrast is left alone in deep shadow, where it is mostly noise.
  float gain = 1.0 + LOCAL_CONTRAST * smoothstep(0.06, 0.22, base) * exp(-40.0 * detail * detail);
  float target = clamp(toned + detail * gain, 0.0, 1.0);

  vec3 color = source * min(target / max(luma, 0.004), 1.7);
  float newLuma = dot(color, LUMA);

  // Lift muted colour, go easy on skin, and calm colour noise in deep shadow.
  float high = max(color.r, max(color.g, color.b));
  float low = min(color.r, min(color.g, color.b));
  float skin = smoothstep(0.0, 0.08, color.r - color.g) * smoothstep(0.0, 0.03, color.g - color.b);
  float vibrance = VIBRANCE * (1.0 - clamp((high - low) / 0.6, 0.0, 1.0)) * (1.0 - 0.7 * skin);
  float chroma = 1.0 + mix(-0.25, vibrance, smoothstep(0.04, 0.16, newLuma));
  color = newLuma + (color - newLuma) * chroma;

  // Pull colours that no longer fit back toward grey instead of clipping them.
  high = max(color.r, max(color.g, color.b));
  if (high > 1.0) color = newLuma + (color - newLuma) * ((1.0 - newLuma) / max(high - newLuma, 0.0001));

  // Very light dither prevents bands in skies.
  float noise = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) - 0.5;
  vec3 result = mix(source, clamp(color, 0.0, 1.0), uStrength);
  gl_FragColor = vec4(result + noise * uStrength / 255.0, 1.0);
}
