// Final picture: each area is adjusted by its own surrounding brightness.
// Black stays black, dark subjects are lifted, bright areas are held back.
precision mediump float;
uniform FRAME_SAMPLER uFrame;
uniform sampler2D uSurroundings;
uniform highp vec2 uPixelDiagonal; // one diagonal video pixel, in frame coordinates
uniform float uStrength;  // 0 = camera's own picture, 1 = full look
uniform float uEven;      // cancels sudden exposure swings; 1 = none
uniform float uBacklit;   // 1 when dark subjects stand against a bright sky
uniform float uGain;      // overall brightening for dim scenes; 1 = none
uniform float uDim;       // 0 in daylight, 1 in a dim room
uniform float uLift;      // more for backlit scenes
uniform float uHold;
uniform float uSoften;    // above 0 softens hard outlines, below 0 restores detail
varying highp vec2 vPicture;
varying highp vec2 vFrame;

const vec3 LUMA = vec3(0.2126, 0.7152, 0.0722);
const float VIBRANCE = 0.14;

void main() {
  vec3 source = texture2D(uFrame, vFrame).rgb;
  highp vec2 spread = uPixelDiagonal * 0.7;
  vec3 around = 0.5 * (texture2D(uFrame, vFrame + spread).rgb + texture2D(uFrame, vFrame - spread).rgb);
  vec3 change = (around - source) * uSoften;
  // Restoring detail is capped, so it cannot draw outlines of its own.
  source = clamp(source + (uSoften < 0.0 ? clamp(change, -0.05, 0.05) : change), 0.0, 1.0);

  vec2 weights = texture2D(uSurroundings, vPicture).rg;
  float base = clamp(weights.x * dot(source, LUMA) + weights.y, 0.0, 1.0);

  source = source * uEven / (1.0 + (uEven - 1.0) * source);
  base = base * uEven / (1.0 + (uEven - 1.0) * base);

  // Dim scenes: midtones rise most, the darkest areas little, so night still has
  // depth. Each colour follows the curve by itself, which brings objects under
  // coloured lamps back toward their real colour.
  float gain = 1.0 + (uGain - 1.0) * smoothstep(0.0, 0.34, base);
  source = source * gain / (1.0 + (gain - 1.0) * source);
  base = base * gain / (1.0 + (gain - 1.0) * base);
  float luma = dot(source, LUMA);

  // Move the surroundings; fine detail rides along without being boosted.
  float dark = 1.0 - base;
  float dark3 = dark * dark * dark;
  float shift = uLift * base * dark3 - uHold * smoothstep(0.65, 1.0, base);
  // With the sun behind the scene, open up deep shade as well.
  shift += 1.5 * uBacklit * base * dark3 * dark3 * dark;
  float newLuma = clamp(luma + shift, 0.0, 1.0);
  float ratio = min(newLuma / max(luma, 0.004), 1.8 + 1.2 * uBacklit);
  vec3 color = source * ratio;
  newLuma = luma * ratio;

  // Blue lamps overload one colour and smother detail. Indoors, share some of that
  // light with the other colours, as the eye does. Daylight skies are left alone.
  float neon = uDim * smoothstep(0.08, 0.45, color.b - max(color.r, color.g));
  vec3 calm = color + vec3(0.32, 0.46, -0.10) * (color.b - max(color.r, color.g));
  color = mix(color, calm, neon);
  newLuma = dot(color, LUMA);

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
  if (uStrength < 0.5) gl_FragColor = vec4(texture2D(uFrame, vFrame).rgb, 1.0);
  else gl_FragColor = vec4(clamp(color, 0.0, 1.0) + noise / 255.0, 1.0);
}
