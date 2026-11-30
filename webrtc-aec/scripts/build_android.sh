#!/usr/bin/env bash
set -euo pipefail

# ====== 可配置项 ======
NDK="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/27.2.12479018}"
ABI="${1:-arm64-v8a}"
BACKEND="${2:-stub}"
ANDROID_PLATFORM="android-24"

BUILD_DIR="build-${ABI}-${BACKEND}"

echo "==== configure [ABI=$ABI BACKEND=$BACKEND] ===="
cmake -B "$BUILD_DIR" \
  -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI="$ABI" \
  -DANDROID_PLATFORM="$ANDROID_PLATFORM" \
  -DANDROID_NDK="$NDK" \
  -DCMAKE_BUILD_TYPE=Release \
  -DJK_AEC_BACKEND="$BACKEND" \
  -G Ninja

echo "==== build ===="
cmake --build "$BUILD_DIR" --target jk_aec -j

echo "==== 16KB alignment check ===="
READELF="$(find "$NDK/toolchains/llvm/prebuilt" -name llvm-readelf | head -n 1)"
if [ -n "$READELF" ]; then
  "$READELF" -l "$BUILD_DIR/libjk_aec.so" | grep -E 'LOAD'
else
  echo "[warn] llvm-readelf not found, skip check"
fi

echo "==== done: $BUILD_DIR/libjk_aec.so ===="
