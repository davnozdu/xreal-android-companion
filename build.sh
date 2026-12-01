#!/bin/sh
set -eu
cd "$(dirname "$0")"
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
: "${sdk:?Set ANDROID_SDK_ROOT to the Android SDK}"
export ANDROID_SDK_ROOT="$sdk" ANDROID_HOME="$sdk"
if [ -n "${XREAL_JAVA_HOME:-}" ]; then export JAVA_HOME="$XREAL_JAVA_HOME"; fi
java=${JAVA_HOME:+$JAVA_HOME/bin/}
mkdir -p build dist
# Постоянный ключ подписи: без него CI генерирует новый debug-ключ на каждый
# запуск, и APK не устанавливается поверх предыдущей сборки
# (INSTALL_FAILED_UPDATE_INCOMPATIBLE).
# CI: the key comes from the DEBUG_KEYSTORE_B64 secret; locally from the git-ignored
# ci/debug.keystore (kept out of the public repository).
if [ -n "${DEBUG_KEYSTORE_B64:-}" ]; then
    printf '%s' "$DEBUG_KEYSTORE_B64" | base64 -d > build/debug.keystore
elif [ -f ci/debug.keystore ]; then
    cp -f ci/debug.keystore build/debug.keystore
fi
if [ ! -f build/debug.keystore ]; then
    "${java}keytool" -genkeypair -keystore build/debug.keystore -storepass android \
        -alias androiddebugkey -keypass android -dname 'CN=XREAL Stream Debug,O=Android,C=US' \
        -keyalg RSA -keysize 2048 -validity 10000
fi
./gradlew assembleDebug
cp build/outputs/apk/debug/xreal-stream-debug.apk dist/xreal-stream-debug.apk
