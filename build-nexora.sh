#!/usr/bin/env bash
set -Eeuo pipefail

# Nexora Camera automatic debug builder for Ubuntu Proot in Termux.
# Usage: ./build-nexora.sh [project-directory]

PROJECT_DIR="${1:-$PWD}"
SDK_DIR="${ANDROID_HOME:-/root/Android/Sdk}"
GRADLE_EXPECTED="8.9"
NDK_VERSION="27.2.12479018"

fail() { printf '\n[ERROR] %s\n' "$*" >&2; exit 1; }
log()  { printf '\n[NEXORA] %s\n' "$*"; }

[[ -f "$PROJECT_DIR/settings.gradle.kts" && -f "$PROJECT_DIR/app/build.gradle.kts" ]] \
  || fail "Bukan root project Nexora. Masuk ke folder Nexora lalu jalankan ./build-nexora.sh"

PROJECT_DIR="$(cd "$PROJECT_DIR" && pwd)"
export ANDROID_HOME="$SDK_DIR"
export ANDROID_SDK_ROOT="$SDK_DIR"
export ANDROID_NDK_HOME="$SDK_DIR/ndk/$NDK_VERSION"
export PATH="$SDK_DIR/platform-tools:$SDK_DIR/cmdline-tools/latest/bin:$PATH"

command -v java >/dev/null 2>&1 || fail "Java tidak ditemukan. Install: apt install openjdk-17-jdk"
command -v gradle >/dev/null 2>&1 || fail "Gradle tidak ditemukan di PATH."
[[ -d "$SDK_DIR" ]] || fail "Android SDK tidak ditemukan: $SDK_DIR"

JAVA_VERSION="$(java -version 2>&1 | awk -F '"' '/version/ {print $2; exit}')"
JAVA_MAJOR="${JAVA_VERSION%%.*}"
[[ "$JAVA_MAJOR" =~ ^[0-9]+$ ]] || fail "Gagal membaca versi Java: $JAVA_VERSION"
(( JAVA_MAJOR >= 17 )) || fail "Diperlukan Java 17 atau lebih baru. Terdeteksi: $JAVA_VERSION"

GRADLE_VERSION="$(gradle --version | awk '/^Gradle / {print $2; exit}')"
[[ "$GRADLE_VERSION" == "$GRADLE_EXPECTED" ]] \
  || fail "Diharapkan Gradle $GRADLE_EXPECTED, terdeteksi $GRADLE_VERSION. Script dihentikan agar environment tidak berubah."

SDKMANAGER="$SDK_DIR/cmdline-tools/latest/bin/sdkmanager"
if [[ ! -d "$SDK_DIR/platforms/android-35" ]]; then
  [[ -x "$SDKMANAGER" ]] || fail "Android API 35 belum terpasang dan sdkmanager tidak ditemukan."
  log "Android API 35 belum ada. Memasang platform;android-35..."
  yes | "$SDKMANAGER" --sdk_root="$SDK_DIR" --licenses >/dev/null 2>&1 || true
  "$SDKMANAGER" --sdk_root="$SDK_DIR" "platforms;android-35"
fi

if [[ ! -d "$SDK_DIR/build-tools/35.0.0" ]]; then
  [[ -x "$SDKMANAGER" ]] || fail "Build Tools 35.0.0 belum ada dan sdkmanager tidak ditemukan."
  log "Memasang Build Tools 35.0.0..."
  "$SDKMANAGER" --sdk_root="$SDK_DIR" "build-tools;35.0.0"
fi

# AGP 8.7.3 + Gradle 8.9: use API 35 for this starter.
sed -i 's/compileSdk = 36/compileSdk = 35/' "$PROJECT_DIR/app/build.gradle.kts"
sed -i 's/targetSdk = 36/targetSdk = 35/' "$PROJECT_DIR/app/build.gradle.kts"
printf 'sdk.dir=%s\n' "$SDK_DIR" > "$PROJECT_DIR/local.properties"

log "Environment:"
printf '  Project : %s\n  SDK     : %s\n  NDK     : %s\n  Java    : %s\n  Gradle  : %s\n' \
  "$PROJECT_DIR" "$ANDROID_HOME" "$ANDROID_NDK_HOME" "$JAVA_VERSION" "$GRADLE_VERSION"

log "Building debug APK..."
cd "$PROJECT_DIR"
gradle --no-daemon --max-workers=8 --stacktrace assembleDebug

APK="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"
[[ -s "$APK" ]] || fail "Build selesai tetapi APK tidak ditemukan: $APK"

log "BUILD SUCCESS"
ls -lh "$APK"

if [[ -d /sdcard/Download ]]; then
  cp -f "$APK" /sdcard/Download/Nexora-debug.apk
  log "APK disalin ke /sdcard/Download/Nexora-debug.apk"
else
  log "Shared storage belum tersedia. APK ada di: $APK"
  log "Di Termux host, jalankan termux-setup-storage jika perlu akses /sdcard."
fi
