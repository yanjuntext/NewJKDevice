# 构建 libjk_aec.so（自包含 AEC 库）
add_library(jk_aec SHARED
    jk_aec_jni.cpp
    jk_aec_instance_jni.cpp
    ${JK_AEC_CORE_SRC}
)

target_include_directories(jk_aec PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})

target_compile_features(jk_aec PRIVATE cxx_std_17)

target_compile_options(jk_aec PRIVATE
    -O3
    -fvisibility=hidden
    -ffunction-sections
    -fdata-sections
)

if(JK_AEC_BACKEND STREQUAL "webrtc")
    target_compile_definitions(jk_aec PRIVATE JK_AEC_WEBRTC=1)
    target_include_directories(jk_aec PRIVATE
        ${WEBRTC_AP_INCLUDE_DIR}
        ${WEBRTC_AP_ABSL_INCLUDE_DIR})
    target_link_libraries(jk_aec PRIVATE
        -Wl,--start-group
        ${WEBRTC_AP_LIBRARY}
        ${WEBRTC_AP_AUDIO_CODING_LIBRARY}
        ${WEBRTC_AP_ABSL_LIBRARIES}
        -Wl,--end-group)
else()
    target_compile_definitions(jk_aec PRIVATE JK_AEC_STUB=1)
endif()

target_link_libraries(jk_aec PRIVATE android log)

set_target_properties(jk_aec PROPERTIES LIBRARY_OUTPUT_NAME jk_aec)
