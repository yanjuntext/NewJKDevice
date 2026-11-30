// jk_aec.cpp — WebRTC AEC3 后端实现（依赖 webrtc-audio-processing v1.x）
//
// 通过 jk_aec_ap.h 的兼容层访问 AudioProcessing，屏蔽 v1.x 版本差异。
// 采样格式固定 16bit 单声道，内部按 WebRTC 的 10ms 块处理。
#include "jk_aec.h"

#include <memory>
#include <vector>

#include "jk_aec_ap.h"

struct JkAec {
    std::unique_ptr<webrtc::AudioProcessing> apm;
    int sample_rate = 0;
    size_t channels = 1;
};

namespace {

bool BadSampleRate(int rate) {
    return rate != 8000 && rate != 16000 && rate != 48000;
}

} // namespace

JkAec *jk_aec_create(int sample_rate) {
    if (BadSampleRate(sample_rate)) {
        return nullptr;
    }

    auto h = std::make_unique<JkAec>();
    h->sample_rate = sample_rate;
    h->channels = 1;

    h->apm = jkaec::create_apm();
    if (!h->apm) {
        return nullptr;
    }
    if (jkaec::init_apm(*h->apm, sample_rate, h->channels) != 0) {
        return nullptr;
    }
    return h.release();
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
    if (!handle || !handle->apm || samples_per_channel <= 0) {
        return -1;
    }
    if (!far_end || !near_end || !out) {
        return -2;
    }

    // WebRTC 按 10ms 块处理，外部帧须为 10ms 整数倍
    const size_t block = static_cast<size_t>(handle->sample_rate) / 100;
    const size_t total = static_cast<size_t>(samples_per_channel);
    if (block == 0 || total % block != 0) {
        return -3;
    }

    // 复制到工作缓冲并做线性音量归一化，避免就地改动调用方 far/near
    std::vector<int16_t> far_buf(total);
    std::vector<int16_t> near_buf(total);
    for (size_t i = 0; i < total; ++i) {
        far_buf[i] = static_cast<int16_t>(far_end[i] * far_volume);
        near_buf[i] = static_cast<int16_t>(near_end[i] * near_volume);
    }

    const size_t n_blocks = total / block;
    for (size_t b = 0; b < n_blocks; ++b) {
        const int16_t *far_blk = far_buf.data() + b * block;
        const int16_t *near_blk = near_buf.data() + b * block;
        int16_t *out_blk = out + b * block;

        int rc = jkaec::process_frame(*handle->apm, far_blk, near_blk, out_blk,
                                      handle->sample_rate, handle->channels,
                                      block, delay_ms);
        if (rc != 0) {
            return rc;
        }
    }
    return 0;
}
