// codec_mp3.cpp — MP3 解码（codeId 142），基于 FFmpeg mp3float
//
// 上层仅解码 MP3（AudioProcess 无 MP3 编码分支），因此这里只实现 decode。
// mp3float 输出 FLTP（float planar），需手动转为 16bit/8bit interleaved。
#include "mc_codec.h"

#include <cstdint>
#include <cstring>
#include <memory>
#include <vector>

extern "C" {
#include <libavcodec/avcodec.h>
#include <libavutil/frame.h>
#include <libavutil/mem.h>
}

namespace jkmc {

namespace {

inline int16_t flt_to_s16(float v) {
    float x = v * 32767.0f;
    if (x > 32767.0f) x = 32767.0f;
    if (x < -32768.0f) x = -32768.0f;
    return static_cast<int16_t>(x);
}

} // namespace

class Mp3Codec : public IAudioCodec {
public:
    explicit Mp3Codec(const AudioConfig& cfg) : cfg_(cfg) {
        const AVCodec* codec = avcodec_find_decoder(AV_CODEC_ID_MP3);
        if (!codec) return;
        ctx_ = avcodec_alloc_context3(codec);
        if (!ctx_) return;
        ctx_->request_sample_fmt = AV_SAMPLE_FMT_FLTP;
        if (cfg.sampleRate > 0) ctx_->sample_rate = cfg.sampleRate;
        av_channel_layout_default(&ctx_->ch_layout, cfg.channelFmt == CHANNEL_FMT_STEREO ? 2 : 1);
        if (avcodec_open2(ctx_, codec, nullptr) < 0) return;
        pkt_ = av_packet_alloc();
        frame_ = av_frame_alloc();
        ready_ = true;
    }

    ~Mp3Codec() override {
        if (frame_) av_frame_free(&frame_);
        if (pkt_) av_packet_free(&pkt_);
        if (ctx_) avcodec_free_context(&ctx_);
    }

    int encode(const uint8_t*, int, uint8_t*, int) override { return 0; } // 不支持编码

    int decode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!ready_ || !in || !out || inSize <= 0) return 0;

        // 分配带 padding 的 buffer，避免 bitstream reader 越界读
        if (av_new_packet(pkt_, inSize) < 0) return 0;
        memcpy(pkt_->data, in, inSize);
        if (avcodec_send_packet(ctx_, pkt_) < 0) {
            av_packet_unref(pkt_);
            return 0;
        }
        av_packet_unref(pkt_);

        int written = 0;
        // receive 前先 unref，防止上一轮返回错误时 frame 残留 buf -> av_assert0(!buf[0]) abort
        av_frame_unref(frame_);
        while (avcodec_receive_frame(ctx_, frame_) == 0) {
            const int ns = frame_->nb_samples;
            const int ch = frame_->ch_layout.nb_channels;
            if (ns <= 0) {
                av_frame_unref(frame_);
                continue;
            }

            if (cfg_.sampleFmt == SAMPLE_FMT_16) {
                if (written + ns * ch * 2 > outCap) {
                    av_frame_unref(frame_);
                    break;
                }
                for (int i = 0; i < ns; ++i) {
                    for (int c = 0; c < ch && c < 2; ++c) {
                        const auto* plane = reinterpret_cast<float*>(frame_->data[c]);
                        const int16_t s = flt_to_s16(plane[i]);
                        const int idx = (i * ch + c) * 2;
                        out[written + idx] = static_cast<uint8_t>(s & 0xFF);
                        out[written + idx + 1] = static_cast<uint8_t>((s >> 8) & 0xFF);
                    }
                }
                written += ns * ch * 2;
            } else {
                if (written + ns * ch > outCap) {
                    av_frame_unref(frame_);
                    break;
                }
                for (int i = 0; i < ns; ++i) {
                    for (int c = 0; c < ch && c < 2; ++c) {
                        const auto* plane = reinterpret_cast<float*>(frame_->data[c]);
                        const int16_t s = flt_to_s16(plane[i]);
                        out[written + i * ch + c] = static_cast<uint8_t>((s >> 8) + 128);
                    }
                }
                written += ns * ch;
            }
            av_frame_unref(frame_);
        }
        return written;
    }

private:
    AudioConfig cfg_;
    AVCodecContext* ctx_ = nullptr;
    AVPacket* pkt_ = nullptr;
    AVFrame* frame_ = nullptr;
    bool ready_ = false;
};

std::unique_ptr<IAudioCodec> CreateMp3Codec(const AudioConfig& cfg) {
    return std::make_unique<Mp3Codec>(cfg);
}

} // namespace jkmc
