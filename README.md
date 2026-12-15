# GazeCursor

In-app gaze cursor using CameraX + MediaPipe Face Landmarker (LIVE_STREAM, iris landmarks).

## Build
- GitHub Actions: push to `main`/`master` or run "Build Debug APK"; the APK is the `GazeCursor-debug-apk` artifact.
- Local: JDK 17 + Android SDK, then `./gradlew assembleDebug`. The official model is downloaded
  automatically into `app/src/main/assets/` (or run `scripts/download_model.sh`). See `docs/MODEL.md`.
- Unit tests (regression math): `./gradlew testDebugUnitTest`.

## Test on a phone
1. Install the APK, tap **Start Tracking**, grant camera permission.
2. Check the debug overlay: green eye contours, yellow iris rings, FPS, u/v/r/yaw/pitch values that change as you move your eyes.
3. Tap **Calibrate**, look at each of the 9 dots, keep your head still. Ring fills as steady samples are collected.
4. The cursor appears only after calibration. Recalibrate any time; calibration is saved on the device.
5. Cover the camera / leave the frame: cursor freezes and "Tracking lost" appears.

## How it works
Landmarks -> per-eye frame (corner axis) -> iris offsets u, v, lid ratio r (+ head yaw/pitch proxies)
-> ridge-regularised quadratic regression to screen coords -> sensitivity -> One-Euro smoothing -> clamp.

## Limits
Webcam gaze estimation is coarse (typically a few cm on screen) and sensitive to lighting, head motion and glasses.
The app reports calibration fit error; it makes no accuracy guarantee.
