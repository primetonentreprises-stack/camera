// Final picture: each area is adjusted by its own surrounding brightness.
// Black stays black, dark subjects are lifted, bright areas are held back.
precision mediump float;
uniform FRAME_SAMPLER uFrame;
uniform sampler2D uSurroundings;
uniform highp vec2 uPixelDiagonal; // one diagonal video pixel, in frame coordinates
uniform float uStrength;  // 0 = camera's own picture, 1 = full look
uniform float uLift;      // more for backlit scenes
uniform float uHold;
uniform float uSoften;    // softens the hard outlines phone sharpening draws
varying highp vec2 vPicture;
varying highp vec2 vFrame;

const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
const float VIBRANCE = 0.14;

void main() {
  highp vec2 spread = uPixelDiagonal * uSoften;
  vec3 source = 0.5 * (texture2D(uFrame, vFrame + spread).rgb + texture2D(uFrame, vFrame - spread).rgb);
  float luma = dot(source, LUMA);

  vec2 weights = texture2D(uSurroundings, vPicture).rg;
  float base = clamp(weights.x * luma + weights.y, 0.0, 1.0);

  // Move the surroundings; fine detail rides along without being boosted.
  float dark = 1.0 - base;
  float shift = uLift * base * dark * dark * dark - uHold * smoothstep(0.65, 1.0, base);
  float newLuma = clamp(luma + shift, 0.0, 1.0);
  float ratio = min(newLuma / max(luma, 0.004), 1.8);
  vec3 color = source * ratio;
  newLuma = luma * ratio;

  // Lift muted colour, go easy on skin, and calm colour noise in deep shadow.
  float high = max(color.r, max(color.g, color.b));
  float low = min(color.r, min(color.g, color.b));
  float skin = clamp((color.r - color.g) * 12.0, 0.0, 1.0) * clamp((color.g - color.b) * 33.0, 0.0, 1.0);
  float vibrance = VIBRANCE * clamp(1.0 - (high - low) * 1.67, 0.0, 1.0) * (1.0 - 0.7 * skin);
  float chroma = 1.0 + mix(-0.25, vibrance, clamp((newLuma - 0.04) * 8.3, 0.0, 1.0));
  color = newLuma + (color - newLuma) * chroma;

  // Pull colours that no longer fit back toward grey instead of clipping them.
  high = newLuma + (high - newLuma) * chroma;
  if (high > 1.0) color = newLuma + (color - newLuma) * ((1.0 - newLuma) / max(high - newLuma, 0.001));

  // Very light dither prevents bands in skies.
  highp float noise = fract(52.9829189 * fract(dot(gl_FragCoord.xy, vec2(0.06711056, 0.00583715)))) - 0.5;
  vec3 result = mix(source, clamp(color, 0.0, 1.0), uStrength);
  gl_FragColor = vec4(result + noise * uStrength / 255.0, 1.0);
}
