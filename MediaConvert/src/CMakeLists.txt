# ====== libspeex（静态库，源码直编，绕过 autotools） ======
set(SPEEX_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../third_party/speex-Speex-1.2.1")

file(GLOB SPEEX_SOURCES "${SPEEX_DIR}/libspeex/*.c")
list(FILTER SPEEX_SOURCES EXCLUDE REGEX "testenc")

add_library(speex STATIC ${SPEEX_SOURCES})
target_include_directories(speex PUBLIC
    "${SPEEX_DIR}/include"
    "${SPEEX_DIR}/libspeex"
    "${CMAKE_CURRENT_SOURCE_DIR}/speex_config"
)
target_compile_definitions(speex PRIVATE HAVE_CONFIG_H)
target_compile_options(speex PRIVATE -O3 -fvisibility=hidden -ffunction-sections -fdata-sections -w)

# ====== FFmpeg（裁剪静态库：avcodec + avutil） ======
set(FFMPEG_DIR "${CMAKE_CURRENT_SOURCE_DIR}/../third_party/ffmpeg-build/${ANDROID_ABI}")

# ====== libjk_media_convert.so ======
add_library(jk_media_convert SHARED
    mc_codec.cpp
    mc_jni.cpp
    codec_pcm.cpp
    codec_g711.cpp
    codec_g726.cpp
    codec_adpcm.cpp
    codec_speex.cpp
    codec_mp3.cpp
    codec_aac.cpp
)

target_include_directories(jk_media_convert PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    "${SPEEX_DIR}/include"
    "${FFMPEG_DIR}/include"
)

target_compile_features(jk_media_convert PRIVATE cxx_std_17)

target_compile_options(jk_media_convert PRIVATE
    -O3
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
)

target_link_libraries(jk_media_convert PRIVATE
    speex
    "${FFMPEG_DIR}/lib/libavcodec.a"
    "${FFMPEG_DIR}/lib/libavutil.a"
    m
    android
    log
)

set_target_properties(jk_media_convert PROPERTIES
    LIBRARY_OUTPUT_NAME jk_media_convert
    LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR})
