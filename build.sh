#!/bin/sh
set -eu
cd "$(dirname "$0")"
sdk=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-}}
: "${sdk:?Set ANDROID_SDK_ROOT to the Android SDK}"
tools=${XREAL_ANDROID_BUILD_TOOLS:-$sdk/build-tools/35.0.0}
jar=$sdk/platforms/android-35/android.jar
java=${XREAL_JAVA_HOME:+$XREAL_JAVA_HOME/bin/}
mkdir -p build/classes build/dex dist
find src -name '*.java' | sort > build/sources.txt
"${java}javac" --release 8 -Xlint:all,-deprecation -cp "$jar" -d build/classes @build/sources.txt
find build/classes -name '*.class' | sort > build/classes.txt
"${java}java" -cp "$tools/lib/d8.jar" com.android.tools.r8.D8 --lib "$jar" --min-api 26 --output build/dex @build/classes.txt
"$tools/aapt2" compile --dir res -o build/resources.zip
"$tools/aapt2" link --manifest AndroidManifest.xml -I "$jar" -o build/unsigned.apk build/resources.zip
(cd build/dex && zip -q -j ../unsigned.apk classes.dex)
"$tools/zipalign" -f 4 build/unsigned.apk build/aligned.apk
if [ ! -f build/debug.keystore ]; then
    "${java}keytool" -genkeypair -keystore build/debug.keystore -storepass android \
        -alias androiddebugkey -keypass android -dname 'CN=XREAL Stream Debug,O=Android,C=US' \
        -keyalg RSA -keysize 2048 -validity 10000
fi
"${java}java" -jar "$tools/lib/apksigner.jar" sign --ks build/debug.keystore --ks-pass pass:android \
    --out dist/xreal-stream-debug.apk build/aligned.apk
"${java}java" -jar "$tools/lib/apksigner.jar" verify dist/xreal-stream-debug.apk
