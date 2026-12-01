// codec_speex.cpp — Speex 窄带编解码（codeId 141），基于 libspeex
//
// TUTK 使用 8kHz 窄带、20ms 帧（160 样本），quality=8（约 15kbps，输出约 38 字节/帧）。
#include "mc_codec.h"
#include <speex/speex.h>
#include <speex/speex_bits.h>

#include <cstdint>
#include <memory>
#include <vector>

namespace jkmc {

namespace {

constexpr int kFrameSamples = 160; // 20ms @ 8kHz

inline int16_t u8_to_s16(uint8_t v) {
    return static_cast<int16_t>((static_cast<int>(v) - 128) << 8);
}
inline uint8_t s16_to_u8(int16_t v) {
    return static_cast<uint8_t>((static_cast<int>(v) >> 8) + 128);
}

} // namespace

class SpeexCodec : public IAudioCodec {
public:
    explicit SpeexCodec(const AudioConfig& cfg) : cfg_(cfg) {
        enc_ = speex_encoder_init(&speex_nb_mode);
        dec_ = speex_decoder_init(&speex_nb_mode);
        if (enc_) {
            int quality = 8;
            speex_encoder_ctl(enc_, SPEEX_SET_QUALITY, &quality);
            int fs = cfg.sampleRate;
            speex_encoder_ctl(enc_, SPEEX_SET_SAMPLING_RATE, &fs);
        }
        if (dec_) {
            int fs = cfg.sampleRate;
            speex_decoder_ctl(dec_, SPEEX_SET_SAMPLING_RATE, &fs);
        }
        speex_bits_init(&enc_bits_);
        speex_bits_init(&dec_bits_);
    }

    ~SpeexCodec() override {
        if (enc_) speex_encoder_destroy(enc_);
        if (dec_) speex_decoder_destroy(dec_);
        speex_bits_destroy(&enc_bits_);
        speex_bits_destroy(&dec_bits_);
    }

    int encode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!in || !out || inSize <= 0 || !enc_) return 0;
        const int samplesPerByte = (cfg_.sampleFmt == SAMPLE_FMT_16) ? 2 : 1;
        const int totalSamples = inSize / samplesPerByte;
        int written = 0;
        int off = 0;

        for (int f = 0; off + kFrameSamples <= totalSamples; ++f) {
            // 组装一帧 16bit 样本
            for (int i = 0; i < kFrameSamples; ++i) {
                if (cfg_.sampleFmt == SAMPLE_FMT_16) {
                    frame_[i] = static_cast<spx_int16_t>(in[2 * (off + i)] | (in[2 * (off + i) + 1] << 8));
                } else {
                    frame_[i] = u8_to_s16(in[off + i]);
                }
            }
            speex_bits_reset(&enc_bits_);
            if (speex_encode_int(enc_, frame_.data(), &enc_bits_) < 0) break;

            const int nbytes = speex_bits_write(&enc_bits_, reinterpret_cast<char*>(out + written),
                                                outCap - written);
            if (nbytes <= 0) break;
            written += nbytes;
            off += kFrameSamples;
        }
        return written;
    }

    int decode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!in || !out || inSize <= 0 || !dec_) return 0;
        speex_bits_read_from(&dec_bits_, reinterpret_cast<char*>(const_cast<uint8_t*>(in)), inSize);

        const int need = (cfg_.sampleFmt == SAMPLE_FMT_16) ? kFrameSamples * 2 : kFrameSamples;
        if (need > outCap) return 0;

        const int n = speex_decode_int(dec_, &dec_bits_, frame_.data());
        if (n <= 0) return 0;

        if (cfg_.sampleFmt == SAMPLE_FMT_16) {
            for (int i = 0; i < n; ++i) {
                const int16_t v = static_cast<int16_t>(frame_[i]);
                out[2 * i] = static_cast<uint8_t>(v & 0xFF);
                out[2 * i + 1] = static_cast<uint8_t>((v >> 8) & 0xFF);
            }
            return n * 2;
        }
        for (int i = 0; i < n; ++i) {
            out[i] = s16_to_u8(static_cast<int16_t>(frame_[i]));
        }
        return n;
    }

private:
    AudioConfig cfg_;
    void* enc_ = nullptr;
    void* dec_ = nullptr;
    SpeexBits enc_bits_{};
    SpeexBits dec_bits_{};
    std::vector<spx_int16_t> frame_ = std::vector<spx_int16_t>(kFrameSamples);
};

std::unique_ptr<IAudioCodec> CreateSpeexCodec(const AudioConfig& cfg) {
    return std::make_unique<SpeexCodec>(cfg);
}

} // namespace jkmc
