# Onyx Depth

Glasses-free 3D on your phone. The front camera tracks your eyes and the scene is redrawn from exactly where you are (off-axis projection), so the screen behaves like a window: near things slide past far things as you move your head.

- **3D Room**: a neon room behind the glass, with objects floating out in front of it.
- **Photo**: pick any photo; Depth Anything V2 (on-device, offline) measures depth and turns it into a 3D mesh.
  The subject's edges are then cut into their own layer and LaMa (on-device) paints in the background hidden
  behind them, so leaning shows real background instead of smears. Depth edges are snapped to the photo with a
  guided filter; depth is stored at 16-bit; surfaces are relit from the depth so shape reads as you move.
- **Tracking**: the camera position is fused with the gyroscope, so phone movement shows up instantly; 120 Hz.
- **Video**: pick a clip (up to 30 s). Depth is measured on keyframes in the background, smoothed over time
  (no flicker) and blended between keyframes every frame, so it plays fluidly in 3D. Converted clips are cached.
- **Motion loops**: tap Rec, move your head / pinch, tap again — the motion is fitted to a periodic
  (Fourier) curve, so it replays as a seamless loop with no cut. Presets: Orbit, Sway, Zoom in/out, Orbit + zoom.
- **Depth zoom**: pinch to move the whole scene toward or away from you behind the glass (double-tap resets).
- **Modes**: Face (front camera, MediaPipe), Tilt (gyro), or Touch (drag).

All AI runs in a background worker (the 3D view never freezes). Everything runs offline. Download: Releases → "Onyx Depth (latest)".
