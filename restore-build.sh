#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
GRADLE_REQUIRED="8.9"
BUILD_LOG="$ROOT/build-nexora.log"

fail(){ echo "[NEXORA][ERROR] $*" >&2; exit 1; }
log(){ echo "[NEXORA] $*"; }

command -v java >/dev/null 2>&1 || fail "Java tidak ditemukan. Install JDK 17."
command -v gradle >/dev/null 2>&1 || fail "Gradle tidak ditemukan di PATH. Diperlukan Gradle $GRADLE_REQUIRED."
command -v python3 >/dev/null 2>&1 || fail "Python 3 tidak ditemukan."
[[ -d "$SDK" ]] || fail "Android SDK tidak ditemukan: $SDK (set ANDROID_HOME jika lokasinya berbeda)."

export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
export PATH="$SDK/platform-tools:$SDK/cmdline-tools/latest/bin:$PATH"

JAVA_VERSION="$(java -version 2>&1 | awk -F '"' '/version/ {print $2; exit}')"
JAVA_MAJOR="${JAVA_VERSION%%.*}"
[[ "$JAVA_MAJOR" =~ ^[0-9]+$ ]] && (( JAVA_MAJOR >= 17 )) || fail "Gunakan JDK 17+. Terdeteksi: $JAVA_VERSION"

GRADLE_VERSION="$(gradle --version | awk '/^Gradle /{print $2; exit}')"
[[ "$GRADLE_VERSION" == "$GRADLE_REQUIRED" ]] || fail "Project menggunakan Gradle $GRADLE_REQUIRED, terdeteksi $GRADLE_VERSION."

SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
if [[ ! -d "$SDK/platforms/android-35" || ! -d "$SDK/build-tools/35.0.0" ]]; then
  [[ -x "$SDKMANAGER" ]] || fail "Android API 35 / Build Tools 35.0.0 belum terpasang dan sdkmanager tidak ditemukan."
  log "Memasang komponen Android SDK yang diperlukan..."
  yes | "$SDKMANAGER" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
  "$SDKMANAGER" --sdk_root="$SDK" "platforms;android-35" "build-tools;35.0.0"
fi

# Remove a Termux-host AAPT2 override: it is not executable from Ubuntu Proot.
if grep -q '^android\.aapt2FromMavenOverride=' "$ROOT/gradle.properties" 2>/dev/null; then
  sed -i '/^android\.aapt2FromMavenOverride=/d' "$ROOT/gradle.properties"
  log "AAPT2 override Termux dihapus."
fi
printf 'sdk.dir=%s\n' "$SDK" > "$ROOT/local.properties"

# Fail early on truncated/corrupt Kotlin sources rather than producing a misleading Gradle error.
python3 - "$ROOT/app/src/main/java" <<'PY'
import pathlib, sys
root = pathlib.Path(sys.argv[1])
bad = []
for p in root.rglob("*.kt"):
    raw = p.read_bytes()
    if bytes([0]) in raw:
        bad.append(f"{p}: NUL byte")
        continue
    try:
        raw.decode("utf-8")
    except UnicodeDecodeError as exc:
        bad.append(f"{p}: invalid UTF-8 ({exc})")
if bad:
    print("[NEXORA][ERROR] Source Kotlin tidak valid:")
    print("\\n".join(bad))
    raise SystemExit(2)
print("[NEXORA] Validasi source Kotlin: OK")
PY

cd "$ROOT"
log "Project : $ROOT"
log "SDK     : $SDK"
log "Java    : $JAVA_VERSION"
log "Gradle  : $GRADLE_VERSION"
log "Build debug dengan 8 workers..."

gradle --stop >/dev/null 2>&1 || true
set +e
gradle --no-daemon --max-workers=8 --parallel --build-cache --console=plain --stacktrace assembleDebug 2>&1 | tee "$BUILD_LOG"
BUILD_STATUS=${PIPESTATUS[0]}
set -e

# Recover from a stale/missing AAPT2 executable in Gradle's transform cache.
if (( BUILD_STATUS != 0 )) && grep -Eqi 'aapt2.*(error=2|No such file or directory)|Cannot run program.*aapt2' "$BUILD_LOG"; then
  log "Cache AAPT2/Gradle terdeteksi rusak. Membersihkan transform cache lalu mencoba sekali lagi..."
  rm -rf "$HOME/.gradle/caches/8.9/transforms"
  set +e
  gradle --no-daemon --max-workers=8 --parallel --build-cache --refresh-dependencies --console=plain --stacktrace assembleDebug 2>&1 | tee "$BUILD_LOG"
  BUILD_STATUS=${PIPESTATUS[0]}
  set -e
fi

(( BUILD_STATUS == 0 )) || fail "Build gagal (exit $BUILD_STATUS). Log lengkap: $BUILD_LOG"
APK="$ROOT/app/build/outputs/apk/debug/app-debug.apk"
[[ -s "$APK" ]] || fail "Gradle sukses tetapi APK tidak ditemukan: $APK"

log "BUILD SUCCESS"
ls -lh "$APK"
if [[ -d /sdcard/Download ]]; then
  cp -f "$APK" /sdcard/Download/Nexora-debug.apk
  log "APK disalin ke /sdcard/Download/Nexora-debug.apk"
else
  log "APK tersedia di: $APK"
fi
log "Log build: $BUILD_LOG"
