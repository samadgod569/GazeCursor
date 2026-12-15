#!/usr/bin/env bash
set -euo pipefail
URL="https://storage.googleapis.com/mediapipe-models/face_landmarker/face_landmarker/float16/1/face_landmarker.task"
DEST="$(dirname "$0")/../app/src/main/assets/face_landmarker.task"
mkdir -p "$(dirname "$DEST")"
curl -fL --retry 3 -o "$DEST" "$URL"
SIZE=$(wc -c < "$DEST")
[ "$SIZE" -gt 1000000 ] || { echo "Download too small ($SIZE bytes)"; rm -f "$DEST"; exit 1; }
echo "OK: $DEST ($SIZE bytes)"
sha256sum "$DEST" 2>/dev/null || shasum -a 256 "$DEST"
