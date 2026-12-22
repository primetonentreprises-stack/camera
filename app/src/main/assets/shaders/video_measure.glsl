// Small brightness map: average, and average of the square, each packed in two channels.
// Used for tone, and read back by the processor to track movement.
precision highp float;
uniform FRAME_SAMPLER uFrame;
uniform vec2 uCellX; // one map cell sideways, in frame coordinates
uniform vec2 uCellY;
varying highp vec2 vFrame;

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
      vec2 at = vFrame + uCellX * ((float(x) + 0.5) / 4.0 - 0.5) + uCellY * ((float(y) + 0.5) / 4.0 - 0.5);
      float luma = dot(texture2D(uFrame, at).rgb, vec3(0.2126, 0.7152, 0.0722));
      mean += luma;
      square += luma * luma;
    }
  }
  gl_FragColor = vec4(pack(mean / 16.0), pack(square / 16.0));
}
