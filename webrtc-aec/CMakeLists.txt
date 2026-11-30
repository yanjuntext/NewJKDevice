# webrtc-aec 顶层构建脚本
# 产物：libjk_aec.so（16KB 页对齐，JNI 符号兼容 com.android.aec.util.WebRtcUtil）
cmake_minimum_required(VERSION 3.22)
project(webrtc_aec CXX)

# ---------------------------------------------------------------------------
# AEC 后端选择
#   stub   : 透传桩，无需任何外部依赖，用于验证工程/16KB 对齐/JNI 契约
#   webrtc : 真正的 AEC3，需要 webrtc-audio-processing
# ---------------------------------------------------------------------------
set(JK_AEC_BACKEND "stub" CACHE STRING "AEC backend: stub or webrtc")
set_property(CACHE JK_AEC_BACKEND PROPERTY STRINGS stub webrtc)

# 16KB 页对齐（NDK r27+ 默认已对齐，这里显式兜底，保证 Google Play 16KB 兼容）
add_link_options(
    -Wl,--gc-sections
    -Wl,-z,max-page-size=16384
    -Wl,-z,common-page-size=16384
    -Wl,--build-id=sha1
)

# ---------------------------------------------------------------------------
# webrtc 后端依赖解析
# ---------------------------------------------------------------------------
if(JK_AEC_BACKEND STREQUAL "webrtc")
    set(JK_AEC_CORE_SRC jk_aec.cpp)

    # Android toolchain 默认只在 sysroot 内 find，这里放行主机上的安装目录
    set(CMAKE_FIND_ROOT_PATH_MODE_INCLUDE BOTH)
    set(CMAKE_FIND_ROOT_PATH_MODE_LIBRARY BOTH)

    # 头文件根目录：含 api/ modules/ rtc_base/（即 webrtc-audio-processing-1/）
    find_path(WEBRTC_AP_INCLUDE_DIR
        NAMES modules/audio_processing/include/audio_processing.h
        PATH_SUFFIXES webrtc-audio-processing-1
        HINTS ${JK_AEC_WEBRTC_AP_INCLUDE_DIR})
    # abseil 头文件根目录：含 absl/（absl/ 与 webrtc-audio-processing-1/ 并列）
    find_path(WEBRTC_AP_ABSL_INCLUDE_DIR
        NAMES absl/types/optional.h
        HINTS ${JK_AEC_WEBRTC_AP_ABSL_INCLUDE_DIR}
              ${JK_AEC_WEBRTC_AP_INCLUDE_DIR})
    # 主库
    find_library(WEBRTC_AP_LIBRARY
        NAMES webrtc-audio-processing-1 webrtc-audio-processing
        HINTS ${JK_AEC_WEBRTC_AP_LIBRARY_DIR})
    # audio_coding 库（audio_processing 依赖）
    find_library(WEBRTC_AP_AUDIO_CODING_LIBRARY
        NAMES webrtc-audio-coding-1 webrtc-audio-coding
        HINTS ${JK_AEC_WEBRTC_AP_LIBRARY_DIR})
    # abseil 静态库（AEC3 依赖，用 --start-group 解决循环依赖）
    file(GLOB WEBRTC_AP_ABSL_LIBRARIES
        "${JK_AEC_WEBRTC_AP_LIBRARY_DIR}/libabsl_*.a")

    if(NOT WEBRTC_AP_INCLUDE_DIR OR NOT WEBRTC_AP_LIBRARY)
        message(FATAL_ERROR
            "JK_AEC_BACKEND=webrtc 需要 webrtc-audio-processing：\n"
            "  请设置 JK_AEC_WEBRTC_AP_INCLUDE_DIR / JK_AEC_WEBRTC_AP_LIBRARY_DIR。\n"
            "  参考 README.md 中的构建说明。")
    endif()
else()
    set(JK_AEC_CORE_SRC jk_aec_stub.cpp)
endif()

add_subdirectory(src)
