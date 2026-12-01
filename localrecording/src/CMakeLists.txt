# ====== libjk_local_recording.so（基于 mp4v2 + H.265 补丁，16KB 页对齐） ======
add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/../third_party/mp4v2
                 ${CMAKE_CURRENT_BINARY_DIR}/mp4v2)

add_library(jk_local_recording SHARED
    lr_jni.cpp
)

target_include_directories(jk_local_recording PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_features(jk_local_recording PRIVATE cxx_std_17)

target_compile_options(jk_local_recording PRIVATE
    -O2
    -g0
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
    -fexceptions
    -fno-rtti
    -Wno-write-strings
)

target_link_libraries(jk_local_recording PRIVATE
    mp4v2
    android
    log
)

set_target_properties(jk_local_recording PROPERTIES
    LIBRARY_OUTPUT_NAME jk_local_recording
    LIBRARY_OUTPUT_DIRECTORY ${CMAKE_BINARY_DIR})
