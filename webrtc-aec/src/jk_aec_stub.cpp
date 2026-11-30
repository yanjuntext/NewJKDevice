// jk_aec_stub.cpp — 无 WebRTC 依赖的透传桩实现（用于在没有 webrtc-audio-processing
// 源码时验证工程结构、JNI 契约与 16KB 对齐，AEC 仅做直通 + 音量）。
//
// 由 CMake 选项 JK_AEC_BACKEND=stub 启用，不参与正式发布。
#include "jk_aec.h"

#include <cstring>

struct JkAec {
    int sample_rate;
};

JkAec *jk_aec_create(int sample_rate) {
    if (sample_rate != 8000 && sample_rate != 16000 && sample_rate != 48000) {
        return nullptr;
    }
    JkAec *h = new JkAec();
    h->sample_rate = sample_rate;
    return h;
}

void jk_aec_destroy(JkAec *handle) {
    delete handle;
}

int jk_aec_process(JkAec *handle,
                   const int16_t *far_end,
                   const int16_t *near_end,
                   int16_t *out,
                   int samples_per_channel,
                   int delay_ms,
                   float far_volume,
                   float near_volume) {
    (void)handle;
    (void)far_end;
    (void)delay_ms;

    if (!near_end || !out || samples_per_channel <= 0) {
        return -1;
    }
    const size_t samples = static_cast<size_t>(samples_per_channel);
    for (size_t i = 0; i < samples; ++i) {
        float v = static_cast<float>(near_end[i]) * near_volume;
        out[i] = static_cast<int16_t>(v);
    }
    return 0;
}
