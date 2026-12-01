# localrecording 顶层构建脚本
# 产物：libjk_local_recording.so（16KB 页对齐，替代旧 libLocalRecorder.so）
# 包名：com.jkapp.localrecording
cmake_minimum_required(VERSION 3.22)
project(jk_local_recording C CXX)

# 16KB 页对齐（NDK r26+ 支持，显式兜底保证 Google Play 16KB 兼容）
add_link_options(
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
    -Wl,--build-id=sha1
    -Wl,--exclude-libs,ALL
    -Wl,-s
)

add_subdirectory(src)
