#!/usr/bin/env bash
set -euo pipefail

# Run from the Nexora project root inside Ubuntu proot.
: "${ANDROID_HOME:=$HOME/Android/Sdk}"
export ANDROID_HOME
export ANDROID_SDK_ROOT="$ANDROID_HOME"
export PATH="$ANDROID_HOME/platform-tools:$ANDROID_HOME/cmdline-tools/latest/bin:$PATH"

if ! command -v java >/dev/null 2>&1; then
  echo "Java not found. Install JDK 17 first: sudo apt install openjdk-17-jdk"
  exit 1
fi

JAVA_MAJOR="$(java -version 2>&1 | awk -F '"' '/version/ {print $2}' | cut -d. -f1)"
if [[ "${JAVA_MAJOR:-0}" -lt 17 ]]; then
  echo "JDK 17+ required; detected Java major: ${JAVA_MAJOR:-unknown}"
  exit 1
fi

if [[ ! -d "$ANDROID_HOME/platforms/android-35" ]]; then
  echo "Android SDK platform 35 missing."
  echo "Install it with: sdkmanager 'platforms;android-35' 'build-tools;35.0.0'"
  exit 1
fi

if ! command -v gradle >/dev/null 2>&1; then
  echo "Gradle command not found. Install Gradle 8.9 or use the commands in README."
  exit 1
fi

gradle --version
gradle --no-daemon --stacktrace assembleDebug

APK="app/build/outputs/apk/debug/app-debug.apk"
if [[ -f "$APK" ]]; then
  echo
  echo "BUILD SUCCESS: $APK"
  ls -lh "$APK"
else
  echo "Build command finished but APK was not found."
  exit 1
fi
