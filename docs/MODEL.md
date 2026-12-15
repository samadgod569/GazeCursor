# Face Landmarker model: provenance and license

- **File:** `app/src/main/assets/face_landmarker.task` (float16, version 1, ~3.7 MB)
- **Source (official Google MediaPipe bucket):**
  https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task
- **Documentation / model cards:** https://ai.google.dev/edge/mediapipe/solutions/vision/face_landmarker
- **Outputs used:** 478 face landmarks (468 mesh + 10 iris landmarks).
- **License:** MediaPipe (code) is Apache-2.0. The model bundle is published by Google; its terms are
  stated on the model card linked above. Review them before redistributing the APK.

The file is fetched automatically by the Gradle task `downloadFaceLandmarkerModel` (runs before every build
if the file is missing) or manually with `scripts/download_model.sh`. It is not modified in any way.
Run `sha256sum` on the downloaded file and record it here if you need to pin the exact artifact.
