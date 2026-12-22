// uWarp says which part of the picture each screen point shows (stabilisation);
// uHistoryWarp where that point was one frame ago; uFrameMatrix is the camera's own rotation.
attribute vec2 aPosition;
uniform mat3 uWarp;
uniform mat3 uHistoryWarp;
uniform mat4 uFrameMatrix;
varying highp vec2 vPicture;
varying highp vec2 vFrame;
varying highp vec2 vHistory;
void main() {
  gl_Position = vec4(aPosition, 0.0, 1.0);
  vec2 screen = aPosition * 0.5 + 0.5;
  vPicture = (uWarp * vec3(screen, 1.0)).xy;
  vHistory = (uHistoryWarp * vec3(vPicture, 1.0)).xy;
  vFrame = (uFrameMatrix * vec4(vPicture, 0.0, 1.0)).xy;
}
