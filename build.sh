#!/bin/sh
set -eu
cd "$(dirname "$0")"
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
: "${sdk:?Set ANDROID_SDK_ROOT to the Android SDK}"
export ANDROID_SDK_ROOT="$sdk" ANDROID_HOME="$sdk"
if [ -n "${XREAL_JAVA_HOME:-}" ]; then export JAVA_HOME="$XREAL_JAVA_HOME"; fi
java=${JAVA_HOME:+$JAVA_HOME/bin/}
mkdir -p build dist
if [ ! -f build/debug.keystore ]; then
    "${java}keytool" -genkeypair -keystore build/debug.keystore -storepass android \
        -alias androiddebugkey -keypass android -dname 'CN=XREAL Stream Debug,O=Android,C=US' \
        -keyalg RSA -keysize 2048 -validity 10000
fi
./gradlew assembleDebug
cp build/outputs/apk/debug/xreal-stream-debug.apk dist/xreal-stream-debug.apk
