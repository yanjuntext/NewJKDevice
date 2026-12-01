#!/usr/bin/env bash
# 交叉编译 FFmpeg（严格裁剪：仅 AAC 编解码 + MP3 解码，纯 C）
# 用法: bash build_ffmpeg.sh [arm64-v8a|armeabi-v7a]
set -euo pipefail

NDK="D:/Android_System/AndroidSDK/ndk/27.0.12077973"
TC="$NDK/toolchains/llvm/prebuilt/windows-x86_64"
GNU="$NDK/prebuilt/windows-x86_64/bin"
API=24

FFMPEG_DIR="$(cd "$(dirname "$0")/../third_party/FFmpeg-n6.1" && pwd)"
OUT="$(cd "$(dirname "$0")/../third_party" && pwd)/ffmpeg-build"

ABI="${1:-arm64-v8a}"

case "$ABI" in
  arm64-v8a)
    TARGET=aarch64-linux-android
    ARCH=aarch64
    CPU=armv8-a
    ;;
  armeabi-v7a)
    TARGET=armv7a-linux-androideabi
    ARCH=arm
    CPU=armv7-a
    ;;
  *)
    echo "unknown abi: $ABI" >&2
    exit 1
    ;;
esac

PREFIX="$OUT/$ABI"
mkdir -p "$PREFIX"

# PATH 需要 MSYS 格式（/d/...），Windows 格式 D:/... 在 bash 里不会被识别为可执行目录
GNU_PATH="$(cygpath "$GNU" 2>/dev/null || echo "$GNU")"
TCBIN_PATH="$(cygpath "$TC/bin" 2>/dev/null || echo "$TC/bin")"
export PATH="$GNU_PATH:$TCBIN_PATH:$PATH"

cd "$FFMPEG_DIR"
make distclean 2>/dev/null || true

./configure \
  --prefix="$PREFIX" \
  --target-os=android \
  --arch="$ARCH" \
  --cpu="$CPU" \
  --enable-cross-compile \
  --cc="$TC/bin/clang.exe" \
  --cxx="$TC/bin/clang++.exe" \
  --ld="$TC/bin/clang.exe" \
  --ar="$TC/bin/llvm-ar.exe" \
  --nm="$TC/bin/llvm-nm.exe" \
  --strip="$TC/bin/llvm-strip.exe" \
  --ranlib="$TC/bin/llvm-ranlib.exe" \
  --extra-cflags="--target=$TARGET$API --sysroot=$TC/sysroot -fPIC -O3" \
  --extra-ldflags="--target=$TARGET$API --sysroot=$TC/sysroot" \
  --disable-everything \
  --disable-programs \
  --disable-doc \
  --disable-avdevice \
  --disable-avformat \
  --disable-avfilter \
  --disable-swscale \
  --disable-swresample \
  --disable-postproc \
  --disable-network \
  --disable-autodetect \
  --disable-asm \
  --enable-small \
  --enable-avcodec \
  --enable-avutil \
  --enable-encoder=aac \
  --enable-decoder=aac \
  --enable-decoder=mp3 \
  --enable-decoder=mp3float

make -j4
make install
echo "===== FFmpeg built: $PREFIX ====="
