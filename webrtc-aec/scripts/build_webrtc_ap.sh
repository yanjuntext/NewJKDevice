#!/usr/bin/env bash
# 交叉编译 webrtc-audio-processing（静态库）供 libjk_aec.so 静态链入。
# 产物安装到 third_party/install-<ABI>/{include,lib}，随后喂给 CMake 的
# JK_AEC_WEBRTC_AP_INCLUDE_DIR / JK_AEC_WEBRTC_AP_LIBRARY_DIR。
set -euo pipefail

# ====== 可配置项 ======
NDK="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/27.2.12479018}"
ABI="${1:-arm64-v8a}"
AP_VERSION="${WEBRTC_AP_VERSION:-v1.3}"        # 建议 >= 1.1（含 AEC3）
AP_URL="https://gitlab.freedesktop.org/pulseaudio/webrtc-audio-processing.git"

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
AP_SRC="$ROOT/third_party/webrtc-audio-processing"
PREFIX="$ROOT/third_party/install-$ABI"

# ====== 环境检测 ======
HOST_TAG=""
case "$(uname -s)-$(uname -m)" in
  Linux-x86_64)  HOST_TAG="linux-x86_64" ;;
  Linux-aarch64) HOST_TAG="linux-aarch64" ;;
  Darwin-x86_64) HOST_TAG="darwin-x86_64" ;;
  Darwin-arm64)  HOST_TAG="darwin-x86_64" ;; # NDK darwin 统一 x86_64 包（Rosetta 兼容）
  *) echo "unsupported host: $(uname -s)-$(uname -m)"; exit 1 ;;
esac

NDK_BIN="$NDK/toolchains/llvm/prebuilt/$HOST_TAG/bin"
export PATH="$NDK_BIN:$PATH"

case "$ABI" in
  arm64-v8a)   CROSS="$ROOT/third_party/cross/android-arm64.ini" ;;
  armeabi-v7a) CROSS="$ROOT/third_party/cross/android-armv7.ini" ;;
  *) echo "unsupported ABI: $ABI (arm64-v8a|armeabi-v7a)"; exit 1 ;;
esac

for tool in meson ninja "$NDK_BIN/aarch64-linux-android24-clang"; do
  command -v "$tool" >/dev/null 2>&1 || { echo "missing: $tool"; exit 1; }
done

# ====== 拉取源码 ======
if [ ! -d "$AP_SRC/.git" ]; then
  echo "==== clone webrtc-audio-processing ($AP_VERSION) ===="
  git clone --depth 1 --branch "$AP_VERSION" "$AP_URL" "$AP_SRC"
else
  echo "==== reuse existing source at $AP_SRC ===="
fi

# ====== meson 配置 & 编译 ======
BUILD_DIR="$ROOT/third_party/build-ap-$ABI"
echo "==== meson setup ($ABI -> $BUILD_DIR) ===="
meson setup "$BUILD_DIR" "$AP_SRC" \
  --cross-file "$CROSS" \
  --buildtype release \
  --default-library static \
  --prefix "$PREFIX" \
  -Dbuild_tests=false \
  -Dcpp_std=c++17

echo "==== meson compile ===="
meson compile -C "$BUILD_DIR"

echo "==== meson install -> $PREFIX ===="
meson install -C "$BUILD_DIR"

echo "==== done ===="
echo "include: $PREFIX/include"
echo "lib:     $PREFIX/lib"
echo
echo "接着构建 libjk_aec.so："
echo "  cmake -B build-$ABI-webrtc \\"
echo "    -DCMAKE_TOOLCHAIN_FILE=\$NDK/build/cmake/android.toolchain.cmake \\"
echo "    -DANDROID_ABI=$ABI -DANDROID_PLATFORM=android-24 \\"
echo "    -DJK_AEC_BACKEND=webrtc \\"
echo "    -DJK_AEC_WEBRTC_AP_INCLUDE_DIR=$PREFIX/include \\"
echo "    -DJK_AEC_WEBRTC_AP_LIBRARY_DIR=$PREFIX/lib"
