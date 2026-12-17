#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Android/Sdk}"
export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
export PATH="$SDK/platform-tools:$SDK/cmdline-tools/latest/bin:$PATH"

fail(){ echo "[NEXORA][ERROR] $*" >&2; exit 1; }
log(){ echo "[NEXORA] $*"; }

command -v java >/dev/null 2>&1 || fail "Java tidak ditemukan (butuh JDK 17+)."
command -v gradle >/dev/null 2>&1 || fail "Gradle tidak ditemukan (butuh Gradle 8.9)."
[[ -d "$SDK" ]] || fail "Android SDK tidak ditemukan: $SDK"

JAVA_MAJOR="$(java -version 2>&1 | awk -F '"' '/version/ {print $2; exit}' | cut -d. -f1)"
[[ "${JAVA_MAJOR:-0}" =~ ^[0-9]+$ ]] && (( JAVA_MAJOR >= 17 )) || fail "Gunakan JDK 17 atau lebih baru."

GRADLE_VER="$(gradle --version | awk '/^Gradle /{print $2; exit}')"
[[ "$GRADLE_VER" == "8.9" ]] || fail "Project ini disiapkan untuk Gradle 8.9; terdeteksi $GRADLE_VER."

SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
if [[ ! -d "$SDK/platforms/android-35" || ! -d "$SDK/build-tools/35.0.0" ]]; then
  [[ -x "$SDKMANAGER" ]] || fail "API 35/Build Tools 35 belum ada dan sdkmanager tidak ditemukan."
  yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
  "$SDKMANAGER" --sdk_root="$SDK" "platforms;android-35" "build-tools;35.0.0"
fi

# Hapus override AAPT2 yang menunjuk ke path Termux host dan tidak valid di Ubuntu Proot.
sed -i '/^android\.aapt2FromMavenOverride=/d' "$ROOT/gradle.properties"
printf 'sdk.dir=%s\n' "$SDK" > "$ROOT/local.properties"

# Pastikan semua source Kotlin valid UTF-8 dan bebas byte NUL.
python3 - "$ROOT/app/src/main/java" <<'PY'
import pathlib, sys
root = pathlib.Path(sys.argv[1])
bad = []
for p in root.rglob("*.kt"):
    b = p.read_bytes()
    if b"\0" in b:
        bad.append(str(p))
        continue
    b.decode("utf-8")
if bad:
    raise SystemExit("Source Kotlin rusak/NUL: " + ", ".join(bad))
print("[NEXORA] Validasi source Kotlin: OK")
PY

log "Build debug dengan 8 workers..."
cd "$ROOT"
gradle --no-daemon --max-workers=8 --parallel --build-cache --console=plain --stacktrace assembleDebug

APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
[[ -s "$APK" ]] || fail "Build selesai tetapi APK tidak ditemukan."
ls -lh "$APK"
if [[ -d /sdcard/Download ]]; then
  cp -f "$APK" /sdcard/Download/Nexora-v0.6.0-debug.apk
  log "APK: /sdcard/Download/Nexora-v0.6.0-debug.apk"
else
  log "APK: $APK"
fi
