#!/usr/bin/env bash
set -Eeuo pipefail

PROJECT_DIR="$(cd "$(dirname "$0")" && pwd)"
SDK="/root/Android/Sdk"
NDK="$SDK/ndk/27.2.12479018"
LOG_DIR="$PROJECT_DIR/build-logs"
mkdir -p "$LOG_DIR"

LOG_FILE="$LOG_DIR/build-$(date +%Y%m%d-%H%M%S).log"

export ANDROID_HOME="$SDK"
export ANDROID_SDK_ROOT="$SDK"
export ANDROID_NDK_HOME="$NDK"
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-17-openjdk-arm64}"
export PATH="$JAVA_HOME/bin:$SDK/platform-tools:$SDK/cmdline-tools/latest/bin:$PATH"

echo "======================================"
echo "        NEXORA CAMERA BUILDER"
echo "======================================"
echo "CPU Workers : 8"
echo "Gradle      : $(/opt/gradle/gradle-8.9/bin/gradle --version | grep '^Gradle ' | head -1)"
echo "Java        : $(java -version 2>&1 | head -1)"
echo "SDK         : $SDK"
echo "NDK         : $NDK"
echo "======================================"

cd "$PROJECT_DIR"

# Configure Gradle parallel workers.
cat > gradle.properties <<'PROPS'
org.gradle.jvmargs=-Xmx3g -Dfile.encoding=UTF-8
org.gradle.parallel=true
org.gradle.workers.max=8
org.gradle.caching=true
org.gradle.daemon=false
android.useAndroidX=true
kotlin.code.style=official
android.nonTransitiveRClass=true
android.aapt2FromMavenOverride=/data/data/com.termux/files/usr/bin/aapt2
PROPS

# Set SDK path.
echo "sdk.dir=$SDK" > local.properties

echo
echo "[1/3] Checking Android SDK..."

if [ ! -d "$SDK/platforms/android-35" ]; then
    echo "Android API 35 missing. Installing..."
    yes | sdkmanager --licenses >/dev/null 2>&1 || true
    sdkmanager "platforms;android-35"
fi

if [ ! -d "$SDK/build-tools/35.0.0" ]; then
    sdkmanager "build-tools;35.0.0"
fi

echo
echo "[2/3] Starting Gradle build..."

set +e
gradle \
    --no-daemon \
    --parallel \
    --max-workers=8 \
    --stacktrace \
    assembleDebug 2>&1 | tee "$LOG_FILE"

BUILD_STATUS=${PIPESTATUS[0]}
set -e

echo
echo "======================================"

if [ "$BUILD_STATUS" -eq 0 ]; then
    APK="$PROJECT_DIR/app/build/outputs/apk/debug/app-debug.apk"

    if [ -f "$APK" ]; then
        echo "BUILD SUCCESS!"
        ls -lh "$APK"

        if [ -d /sdcard/Download ]; then
            cp "$APK" /sdcard/Download/Nexora-debug.apk
            echo "APK copied to Download."
        fi
    else
        echo "Build reported success but APK not found."
        exit 1
    fi
else
    echo "BUILD FAILED!"
    echo "Check error log:"
    echo "$LOG_FILE"
    echo
    echo "Last 80 lines:"
    tail -n 80 "$LOG_FILE"
    exit "$BUILD_STATUS"
fi

echo "======================================"
