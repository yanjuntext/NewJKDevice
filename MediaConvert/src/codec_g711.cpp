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
constexpr int BIAS = 0x84;

// A-law / u-law 分段端点表（Sun g711.c 参考实现）
const int16_t kSegEndALaw[8] = {0x1F, 0x3F, 0x7F, 0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF};
const int16_t kSegEndULaw[8] = {0x3F, 0x7F, 0xFF, 0x1FF, 0x3FF, 0x7FF, 0xFFF, 0x1FFF};

inline int16_t search(int val, const int16_t* table, int size) {
    for (int i = 0; i < size; ++i) {
        if (val <= table[i]) return static_cast<int16_t>(i);
    }
    return static_cast<int16_t>(size);
}

// ---- A-law ----
// 16bit signed PCM -> 8bit A-law（标准 ITU-T G.711 / Sun 参考实现）
inline int linear2alaw(int pcm_val) {
    const int mask = (pcm_val >= 0) ? 0xD5 : 0x55;
    pcm_val >>= 3;  // 16bit -> 13bit
    if (pcm_val < 0) pcm_val = -pcm_val - 1;

    const int seg = search(pcm_val, kSegEndALaw, 8);
    if (seg >= 8) return 0x7F ^ mask;  // 超范围，取最大值

    int aval = seg << SEG_SHIFT;
    if (seg < 2) {
        aval |= (pcm_val >> 1) & QUANT_MASK;
    } else {
        aval |= (pcm_val >> seg) & QUANT_MASK;
    }
    return (aval ^ mask) & 0xFF;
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
// 16bit signed PCM -> 8bit u-law（标准 ITU-T G.711 / Sun 参考实现，可与 ulaw2linear 正确互转）
inline int linear2ulaw(int pcm_val) {
    static constexpr int CLIP = 8159;
    pcm_val >>= 2;  // 16bit -> 14bit
    const int mask = (pcm_val < 0) ? 0x7F : 0xFF;
    if (pcm_val < 0) pcm_val = -pcm_val;
    if (pcm_val > CLIP) pcm_val = CLIP;
    pcm_val += (BIAS >> 2);  // +33

    const int seg = search(pcm_val, kSegEndULaw, 8);
    if (seg >= 8) return 0x7F ^ mask;  // 超范围，取最大值

    const int uval = (seg << SEG_SHIFT) | ((pcm_val >> (seg + 1)) & QUANT_MASK);
    return (uval ^ mask) & 0xFF;
}

inline int ulaw2linear(int u_val) {
    u_val = ~u_val;
    const int t = ((u_val & QUANT_MASK) << 3) + BIAS;
    const int seg = (u_val & SEG_MASK) >> SEG_SHIFT;
    const int value = t << seg;
    return (u_val & SIGN_BIT) ? (BIAS - value) : (value - BIAS);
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
        // 每采样输出 16bit（2 字节）或 8bit（1 字节），按采样格式校验缓冲
        const int outBytes = (cfg_.sampleFmt == SAMPLE_FMT_16) ? samples * 2 : samples;
        if (outBytes > outCap) return 0;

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
