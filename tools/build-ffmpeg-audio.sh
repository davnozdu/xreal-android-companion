#!/usr/bin/env bash
# Build the AndroidX Media3 audio extension against an LGPL-only FFmpeg.
set -euo pipefail
cd "$(dirname "$0")/.."
: "${ANDROID_SDK_ROOT:?Set ANDROID_SDK_ROOT}"
toolchain="$ANDROID_SDK_ROOT/ndk/27.2.12479018/toolchains/llvm/prebuilt/linux-x86_64/bin"
test -x "$toolchain/aarch64-linux-android26-clang"
output="$PWD/build/ffmpeg-audio"
mkdir -p "$output"/{source,jni,licenses}
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT

git clone --quiet --depth 1 --branch 1.8.0 https://github.com/androidx/media.git "$scratch/media"
test "$(git -C "$scratch/media" rev-parse HEAD)" = b7bbc6e2bc3e45ff3ed99884c114c50f03bba5c9
git clone --quiet --depth 1 --branch n6.1.6 https://github.com/FFmpeg/FFmpeg.git "$scratch/ffmpeg"
test "$(git -C "$scratch/ffmpeg" rev-parse HEAD)" = f1e3a2bf7a2f2cde936d1ed97f09a26853d20125
module="$scratch/media/libraries/decoder_ffmpeg/src/main"
cp -R "$module/java/." "$output/source/"
cp "$scratch/media/LICENSE" "$output/licenses/Media3-Apache-2.0.txt"
cp "$scratch/ffmpeg/COPYING.LGPLv2.1" "$output/licenses/FFmpeg-LGPL-2.1.txt"
cp "$scratch/ffmpeg/LICENSE.md" "$output/licenses/FFmpeg-LICENSE.md"
printf '%s\n' 'FFmpeg n6.1.6 sources: https://github.com/FFmpeg/FFmpeg/tree/f1e3a2bf7a2f2cde936d1ed97f09a26853d20125' > "$output/licenses/FFmpeg-SOURCE.txt"

build_abi() (
    abi=$1 arch=$2 cpu=$3 target=$4
    mkdir -p "$scratch/$abi" "$output/jni/$abi"
    cd "$scratch/$abi"
    install="$PWD/install"
    cc="$toolchain/${target}26-clang"
    cxx="$toolchain/${target}26-clang++"
    "$scratch/ffmpeg/configure" \
        --prefix="$install" --target-os=android --arch="$arch" --cpu="$cpu" \
        --enable-cross-compile --cc="$cc" --cxx="$cxx" --ar="$toolchain/llvm-ar" \
        --nm="$toolchain/llvm-nm" --ranlib="$toolchain/llvm-ranlib" --strip="$toolchain/llvm-strip" \
        --enable-pic --enable-shared --disable-static --disable-asm --disable-autodetect \
        --disable-gpl --disable-nonfree --disable-version3 --disable-everything \
        --disable-programs --disable-doc --disable-avdevice --disable-avformat --disable-avfilter \
        --disable-swscale --disable-postproc --enable-swresample \
        --enable-decoder=ac3,eac3,dca,mlp,truehd \
        --extra-ldflags=-Wl,-z,max-page-size=16384
    make -s -j"$(nproc)"
    make -s install-libs install-headers
    for library in avcodec avutil swresample; do
        cp -L "$install/lib/lib$library.so" "$output/jni/$abi/"
    done
    "$cxx" -shared -fPIC -std=c++11 -static-libstdc++ -I"$install/include" -L"$install/lib" \
        -Wl,--no-undefined,-z,max-page-size=16384 -o "$output/jni/$abi/libffmpegJNI.so" \
        "$module/jni/ffmpeg_jni.cc" -lavcodec -lswresample -lavutil -llog
)

build_abi arm64-v8a aarch64 armv8-a aarch64-linux-android
build_abi armeabi-v7a arm armv7-a armv7a-linux-androideabi
build_abi x86_64 x86_64 x86-64 x86_64-linux-android
build_abi x86 x86 i686 i686-linux-android
