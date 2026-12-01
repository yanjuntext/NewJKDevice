// codec_aac.cpp — AAC 编解码（134 RAW / 135 ADTS / 136 LATM，暂按 RAW）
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

constexpr int kFrame = 1024;

int norm_rate(int sr) {
    switch (sr) { case 11000: return 11025; case 22000: return 22050; case 44000: return 44100; default: return sr; }
}
int sri_of(int sr) {
    switch (sr) { case 96000: return 0; case 88200: return 1; case 64000: return 2; case 48000: return 3;
    case 44100: return 4; case 32000: return 5; case 24000: return 6; case 22050: return 7; case 16000: return 8;
    case 12000: return 9; case 11025: return 10; case 8000: return 11; case 7350: return 12; default: return 4; }
}
int rate_of(int i) { static const int t[13]={96000,88200,64000,48000,44100,32000,24000,22050,16000,12000,11025,8000,7350}; return (i<0||i>12)?0:t[i]; }
void asc(int sr, int ch, uint8_t o[2]) {
    int i = sri_of(norm_rate(sr)), c = ch <= 1 ? 1 : 2;
    o[0] = (uint8_t)((2 << 3) | (i >> 1));
    o[1] = (uint8_t)(((i & 1) << 7) | (c << 3));
}
inline int16_t f2s(float v) { float x = v * 32767.0f; if (x > 32767.0f) x = 32767.0f; if (x < -32768.0f) x = -32768.0f; return (int16_t)x; }
bool is_adts(const uint8_t* d, int n) { return n >= 2 && d[0] == 0xFF && (d[1] & 0xF0) == 0xF0; }

} // namespace

class AacCodec : public IAudioCodec {
public:
    AacCodec(int packing, const AudioConfig& cfg) : p_(packing), cfg_(cfg) {
        const int sr = norm_rate(cfg.sampleRate);
        const int ch = cfg.channelFmt == CHANNEL_FMT_STEREO ? 2 : 1;

        const AVCodec* enc = avcodec_find_encoder(AV_CODEC_ID_AAC);
        if (enc) {
            enc_ctx_ = avcodec_alloc_context3(enc);
            // AAC 编码器只支持 FLTP（planar float），用 S16 会导致 open2 失败
            enc_ctx_->sample_fmt = AV_SAMPLE_FMT_FLTP;
            enc_ctx_->sample_rate = sr;
            av_channel_layout_default(&enc_ctx_->ch_layout, ch);
            enc_ctx_->bit_rate = 64000;
            if (avcodec_open2(enc_ctx_, enc, nullptr) >= 0) {
                enc_pkt_ = av_packet_alloc();
                enc_frame_ = av_frame_alloc();
                if (enc_frame_) {
                    enc_frame_->nb_samples = kFrame;
                    enc_frame_->format = AV_SAMPLE_FMT_FLTP;
                    av_channel_layout_copy(&enc_frame_->ch_layout, &enc_ctx_->ch_layout);
                    if (av_frame_get_buffer(enc_frame_, 0) < 0)
                        av_frame_free(&enc_frame_);
                }
            }
        }
        const AVCodec* dec = avcodec_find_decoder(AV_CODEC_ID_AAC);
        if (dec) {
            dec_ctx_ = avcodec_alloc_context3(dec);
            dec_ctx_->sample_rate = sr;
            av_channel_layout_default(&dec_ctx_->ch_layout, ch);
            dec_pkt_ = av_packet_alloc();
            dec_frame_ = av_frame_alloc();
        }
    }
    ~AacCodec() override {
        if (enc_frame_) av_frame_free(&enc_frame_);
        if (enc_pkt_) av_packet_free(&enc_pkt_);
        if (enc_ctx_) avcodec_free_context(&enc_ctx_);
        if (dec_frame_) av_frame_free(&dec_frame_);
        if (dec_pkt_) av_packet_free(&dec_pkt_);
        if (dec_ctx_) avcodec_free_context(&dec_ctx_);
    }

    int encode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!enc_ctx_ || !enc_frame_ || !enc_pkt_ || !in || !out || inSize <= 0) return 0;
        const int in_ch = (cfg_.channelFmt == CHANNEL_FMT_STEREO) ? 2 : 1;

        // 输入 PCM（8/16bit、mono/stereo 交错）→ float 交错累积
        if (cfg_.sampleFmt == SAMPLE_FMT_16) {
            const int n = inSize / 2;
            for (int i = 0; i < n; ++i) {
                int16_t s = (int16_t)(in[2*i] | (in[2*i+1] << 8));
                pcm_.push_back(s * (1.0f / 32768.0f));
            }
        } else {
            for (int i = 0; i < inSize; ++i)
                pcm_.push_back(((int)in[i] - 128) * (1.0f / 128.0f));
        }

        const int enc_ch = enc_frame_->ch_layout.nb_channels;
        const int frame_in = kFrame * in_ch;
        int w = 0;
        while ((int)pcm_.size() >= frame_in) {
            // 交错 float → planar float（mono 输入复制到所有编码声道）
            for (int i = 0; i < kFrame; ++i)
                for (int c = 0; c < enc_ch; ++c) {
                    const int src_c = (in_ch == 1) ? 0 : c;
                    reinterpret_cast<float*>(enc_frame_->data[c])[i] = pcm_[i * in_ch + src_c];
                }
            pcm_.erase(pcm_.begin(), pcm_.begin() + frame_in);

            if (avcodec_send_frame(enc_ctx_, enc_frame_) < 0) break;
            while (avcodec_receive_packet(enc_ctx_, enc_pkt_) == 0) {
                const int sz = enc_pkt_->size;
                if (p_ == 1) {
                    if (w + sz + 7 > outCap) { av_packet_unref(enc_pkt_); return w; }
                    adts_hdr(out + w, sz + 7);
                    memcpy(out + w + 7, enc_pkt_->data, sz);
                    w += sz + 7;
                } else {
                    if (w + sz > outCap) { av_packet_unref(enc_pkt_); return w; }
                    memcpy(out + w, enc_pkt_->data, sz);
                    w += sz;
                }
                av_packet_unref(enc_pkt_);
            }
        }
        return w;
    }

    int decode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!dec_ctx_ || !in || !out || inSize <= 0) return 0;
        if (!dec_open_) {
            uint8_t a[2];
            if (is_adts(in, inSize)) {
                int sri = (in[2] >> 2) & 0xF, chc = ((in[2] & 1) << 2) | ((in[3] >> 6) & 3);
                int r = rate_of(sri), c = chc == 0 ? 2 : chc;
                asc(r, c, a);
                dec_ctx_->sample_rate = r;
                av_channel_layout_default(&dec_ctx_->ch_layout, c);
            } else {
                asc(cfg_.sampleRate, cfg_.channelFmt == CHANNEL_FMT_STEREO ? 2 : 1, a);
            }
            dec_ctx_->extradata = (uint8_t*)av_mallocz(2 + AV_INPUT_BUFFER_PADDING_SIZE);
            if (!dec_ctx_->extradata) return 0;
            dec_ctx_->extradata_size = 2;
            memcpy(dec_ctx_->extradata, a, 2);
            const AVCodec* dec2 = avcodec_find_decoder(AV_CODEC_ID_AAC);
            if (!dec2 || avcodec_open2(dec_ctx_, dec2, nullptr) < 0) {
                av_freep(&dec_ctx_->extradata);
                dec_ctx_->extradata_size = 0;
                return 0;
            }
            dec_open_ = true;
        }

        int w = 0;
        int off = 0;
        while (off < inSize) {
            const uint8_t* p = in + off;
            int len = inSize - off;
            if (is_adts(p, len)) {
                if (len < 7) break;
                int fl = ((p[3] & 3) << 11) | (p[4] << 3) | ((p[5] >> 5) & 7);
                if (fl < 7 || off + fl > inSize) break;
                p += 7; len = fl - 7;
            }
            off += (p - (in + off)) + len;
            if (len <= 0) continue;

            // 分配带 AV_INPUT_BUFFER_PADDING_SIZE padding 的 buffer，避免 bitstream reader 越界读
            if (av_new_packet(dec_pkt_, len) < 0) break;
            memcpy(dec_pkt_->data, p, len);
            if (avcodec_send_packet(dec_ctx_, dec_pkt_) < 0) { av_packet_unref(dec_pkt_); break; }
            av_packet_unref(dec_pkt_);

            // receive 前先 unref，保证 frame->buf[0] 为 null。若上一轮 receive_frame 返回
            // AVERROR_INVALIDDATA 时 frame 可能已被部分填充且未清空，下一轮会触发
            // decode.c 的 av_assert0(!frame->buf[0]) -> abort（SIGABRT）。
            av_frame_unref(dec_frame_);
            while (avcodec_receive_frame(dec_ctx_, dec_frame_) == 0) {
                w += dump_frame(out + w, outCap - w);
                av_frame_unref(dec_frame_);
                if (w >= outCap) return w;
            }
        }
        return w;
    }

private:
    void adts_hdr(uint8_t* h, int fl) {
        int i = sri_of(norm_rate(cfg_.sampleRate));
        int c = cfg_.channelFmt == CHANNEL_FMT_STEREO ? 2 : 1;
        h[0] = 0xFF; h[1] = 0xF1;
        h[2] = (uint8_t)(((1) << 6) | (i << 2) | ((c >> 2) & 1));
        h[3] = (uint8_t)(((c & 3) << 6) | ((fl >> 11) & 3));
        h[4] = (uint8_t)((fl >> 3) & 0xFF);
        h[5] = (uint8_t)(((fl & 7) << 5) | 0x1F);
        h[6] = 0xFC;
    }
    int dump_frame(uint8_t* out, int cap) {
        const int ns = dec_frame_->nb_samples, ch = dec_frame_->ch_layout.nb_channels;
        if (cfg_.sampleFmt == SAMPLE_FMT_16) {
            if (cap < ns * ch * 2) return 0;
            for (int i = 0; i < ns; ++i)
                for (int c = 0; c < ch && c < 2; ++c) {
                    int16_t s = f2s(reinterpret_cast<float*>(dec_frame_->data[c])[i]);
                    int k = (i * ch + c) * 2;
                    out[k] = (uint8_t)(s & 0xFF); out[k+1] = (uint8_t)((s >> 8) & 0xFF);
                }
            return ns * ch * 2;
        }
        if (cap < ns * ch) return 0;
        for (int i = 0; i < ns; ++i)
            for (int c = 0; c < ch && c < 2; ++c) {
                int16_t s = f2s(reinterpret_cast<float*>(dec_frame_->data[c])[i]);
                out[i * ch + c] = (uint8_t)((s >> 8) + 128);
            }
        return ns * ch;
    }

    int p_;
    AudioConfig cfg_;
    AVCodecContext* enc_ctx_ = nullptr;
    AVPacket* enc_pkt_ = nullptr;
    AVFrame* enc_frame_ = nullptr;
    std::vector<float> pcm_;
    AVCodecContext* dec_ctx_ = nullptr;
    AVPacket* dec_pkt_ = nullptr;
    AVFrame* dec_frame_ = nullptr;
    bool dec_open_ = false;
};

std::unique_ptr<IAudioCodec> CreateAacCodec(int packing, const AudioConfig& cfg) {
    return std::make_unique<AacCodec>(packing, cfg);
}

} // namespace jkmc
