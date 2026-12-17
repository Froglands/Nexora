#!/bin/bash

echo "===== CAMERA SERVICE ====="
dumpsys media.camera > /sdcard/camera-info.txt 2>/dev/null || true

echo "===== CAMERA IDS ====="
grep -iE "Camera ID|facing|physical|focal|lens|cameraId" \
/sdcard/camera-info.txt | head -150

echo
echo "===== ANDROID CAMERA PROPERTIES ====="
getprop | grep -i camera | head -80

echo
echo "Hasil lengkap: /sdcard/camera-info.txt"
