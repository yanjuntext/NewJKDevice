// codec_g711.cpp — G.711 A-law / u-law 编解码（codeId 137/138）
//
// 算法来自 ITU-T G.711 标准（Sun 参考实现 g711.c）。
// encode: 16bit signed PCM -> 8bit G711；decode 反之。
// 8bit PCM 输入按 unsigned 8bit 换算成 16bit signed 后再编码。
#include "mc_codec.h"
#include <cstdint>
#include <memory>

namespace jkmc {

namespace {

constexpr int SIGN_BIT = 0x80;
constexpr int QUANT_MASK = 0x0f;
constexpr int SEG_SHIFT = 4;
constexpr int SEG_MASK = 0x70;

inline int16_t search(int val, const int16_t* table, int size) {
    for (int i = 0; i < size; ++i) {
        if (val <= table[i]) return static_cast<int16_t>(i);
    }
    return static_cast<int16_t>(size);
}

// ---- A-law ----
inline int linear2alaw(int pcm_val) {
    int mask = (pcm_val >> 8) & 0x80 ? 0x80 : 0x00;
    pcm_val = pcm_val >> 8;
    if (mask) pcm_val = -pcm_val;
    if (pcm_val > 0x7f) pcm_val = 0x7f;

    if (pcm_val >= 0) {
        static const int seg_end[8] = {0x1F, 0x3F, 0x7F, 0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF};
        static const int seg_aend[8] = {0x1F, 0x3F, 0x7F, 0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF};
        int seg = (pcm_val > 0) ? 1 : 0;
        for (; seg < 8 && pcm_val > seg_aend[seg]; ++seg) {}
        if (seg >= 8) return 0x7F ^ mask;
        int aval = seg << SEG_SHIFT;
        if (seg < 2) {
            aval |= (pcm_val >> 4) & QUANT_MASK;
        } else {
            aval |= (pcm_val >> (seg + 3)) & QUANT_MASK;
        }
        return (aval ^ mask) & 0xFF;
    }
    return 0;
}

inline int alaw2linear(int a_val) {
    a_val ^= 0x55;
    int t = (a_val & QUANT_MASK) << 4;
    const int seg = (a_val & SEG_MASK) >> SEG_SHIFT;
    switch (seg) {
        case 0: t += 8; break;
        case 1: t += 0x108; break;
        default: t += 0x108; t <<= (seg - 1); break;
    }
    return (a_val & SIGN_BIT) ? t : -t;
}

// ---- u-law ----
inline int linear2ulaw(int pcm_val) {
    static const int exp_lut[256] = {
        0,0,1,1,2,2,2,2,3,3,3,3,3,3,3,3,4,4,4,4,4,4,4,4,4,4,4,4,4,4,4,4,
        5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,5,
        6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,
        6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,6,
        7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,
        7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,
        7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,
        7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7,7};
    const int sign = (pcm_val >> 8) & 0x80;
    if (sign) pcm_val = -pcm_val;
    if (pcm_val > 0x7fff) pcm_val = 0x7fff;
    const int exponent = exp_lut[(pcm_val >> 7) & 0xFF];
    int mantissa = (pcm_val >> (exponent + 3)) & 0x0F;
    const int ulaw = ~(sign | (exponent << 4) | mantissa);
    return ulaw & 0xFF;
}

inline int ulaw2linear(int u_val) {
    static const int exp_lut[8] = {0, 132, 396, 924, 1980, 4092, 8316, 16764};
    u_val = ~u_val;
    const int t = ((u_val & QUANT_MASK) << 3) + 0x84;
    const int seg = (u_val & SEG_MASK) >> SEG_SHIFT;
    const int value = t << seg;
    return (u_val & SIGN_BIT) ? (0x84 - value) : (value - 0x84);
}

// 8bit unsigned PCM -> 16bit signed
inline int16_t u8_to_s16(uint8_t v) {
    return static_cast<int16_t>((static_cast<int>(v) - 128) << 8);
}

// 16bit signed PCM -> 8bit unsigned
inline uint8_t s16_to_u8(int16_t v) {
    return static_cast<uint8_t>((static_cast<int>(v) >> 8) + 128);
}

} // namespace

class G711Codec : public IAudioCodec {
public:
    explicit G711Codec(bool aLaw, const AudioConfig& cfg) : aLaw_(aLaw), cfg_(cfg) {}

    int encode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!in || !out || inSize <= 0) return 0;
        const int samples = (cfg_.sampleFmt == SAMPLE_FMT_16) ? inSize / 2 : inSize;
        if (samples > outCap) return 0;

        for (int i = 0; i < samples; ++i) {
            int16_t pcm;
            if (cfg_.sampleFmt == SAMPLE_FMT_16) {
                pcm = static_cast<int16_t>(in[2 * i] | (in[2 * i + 1] << 8));
            } else {
                pcm = u8_to_s16(in[i]);
            }
            out[i] = aLaw_ ? static_cast<uint8_t>(linear2alaw(pcm))
                           : static_cast<uint8_t>(linear2ulaw(pcm));
        }
        return samples;
    }

    int decode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!in || !out || inSize <= 0) return 0;
        const int samples = inSize;
        if (samples * 2 > outCap) return 0;

        for (int i = 0; i < samples; ++i) {
            const int pcm = aLaw_ ? alaw2linear(in[i]) : ulaw2linear(in[i]);
            int16_t s = static_cast<int16_t>(pcm);
            if (cfg_.sampleFmt == SAMPLE_FMT_16) {
                out[2 * i] = static_cast<uint8_t>(s & 0xFF);
                out[2 * i + 1] = static_cast<uint8_t>((s >> 8) & 0xFF);
            } else {
                out[i] = s16_to_u8(s);
            }
        }
        return samples * (cfg_.sampleFmt == SAMPLE_FMT_16 ? 2 : 1);
    }

private:
    bool aLaw_;
    AudioConfig cfg_;
};

std::unique_ptr<IAudioCodec> CreateG711Codec(bool aLaw, const AudioConfig& cfg) {
    return std::make_unique<G711Codec>(aLaw, cfg);
}

} // namespace jkmc
