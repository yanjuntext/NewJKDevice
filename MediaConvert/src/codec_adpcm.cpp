// codec_adpcm.cpp — IMA ADPCM 编解码（codeId 139）
//
// 标准 IMA/DVI ADPCM（每样本 4bit，无 block header，高 nibble 在前）。
// encode: PCM -> ADPCM（4:1）；decode 反之。
#include "mc_codec.h"
#include <cstdint>
#include <memory>

namespace jkmc {

namespace {

static const int indexTable[16] = {-1, -1, -1, -1, 2, 4, 6, 8,
                                   -1, -1, -1, -1, 2, 4, 6, 8};
static const int stepTable[89] = {
    7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37,
    41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143, 157, 173,
    190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
    724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066,
    2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484,
    7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818,
    18500, 20350, 22385, 24623, 27086, 29794, 32767};

struct AdpcmState {
    int predictor = 0;
    int index = 0;
};

inline int16_t clamp16(int v) {
    if (v > 32767) return 32767;
    if (v < -32768) return -32768;
    return static_cast<int16_t>(v);
}

inline uint8_t adpcm_encode_sample(AdpcmState& s, int16_t sample) {
    int diff = static_cast<int>(sample) - s.predictor;
    uint8_t nibble = (diff < 0) ? 8 : 0;
    if (diff < 0) diff = -diff;

    int step = stepTable[s.index];
    int delta = step >> 3;

    if (diff >= step) { nibble |= 4; diff -= step; delta += step; }
    step >>= 1;
    if (diff >= step) { nibble |= 2; diff -= step; delta += step; }
    step >>= 1;
    if (diff >= step) { nibble |= 1; delta += step; }

    if (nibble & 8) s.predictor -= delta;
    else s.predictor += delta;
    s.predictor = clamp16(s.predictor);

    s.index += indexTable[nibble & 7];
    if (s.index < 0) s.index = 0;
    else if (s.index > 88) s.index = 88;

    return nibble & 0x0F;
}

inline int16_t adpcm_decode_sample(AdpcmState& s, uint8_t nibble) {
    int step = stepTable[s.index];
    int delta = step >> 3;
    if (nibble & 4) delta += step;
    if (nibble & 2) delta += (step >> 1);
    if (nibble & 1) delta += (step >> 2);

    if (nibble & 8) s.predictor -= delta;
    else s.predictor += delta;
    s.predictor = clamp16(s.predictor);

    s.index += indexTable[nibble & 7];
    if (s.index < 0) s.index = 0;
    else if (s.index > 88) s.index = 88;

    return static_cast<int16_t>(s.predictor);
}

} // namespace

class AdpcmCodec : public IAudioCodec {
public:
    explicit AdpcmCodec(const AudioConfig& cfg) : cfg_(cfg) {}

    int encode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!in || !out || inSize <= 0) return 0;
        const int samples = (cfg_.sampleFmt == SAMPLE_FMT_16) ? inSize / 2 : inSize;
        const int outBytes = (samples + 1) / 2;
        if (outBytes > outCap) return 0;

        for (int i = 0; i < samples; ++i) {
            int16_t pcm;
            if (cfg_.sampleFmt == SAMPLE_FMT_16) {
                pcm = static_cast<int16_t>(in[2 * i] | (in[2 * i + 1] << 8));
            } else {
                pcm = static_cast<int16_t>((static_cast<int>(in[i]) - 128) << 8);
            }
            const uint8_t nib = adpcm_encode_sample(enc_, pcm);
            if (i & 1) out[i >> 1] |= nib;
            else out[i >> 1] = static_cast<uint8_t>(nib << 4);
        }
        return outBytes;
    }

    int decode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!in || !out || inSize <= 0) return 0;
        const int samples = inSize * 2;
        const int outBytes = samples * (cfg_.sampleFmt == SAMPLE_FMT_16 ? 2 : 1);
        if (outBytes > outCap) return 0;

        for (int i = 0; i < samples; ++i) {
            const uint8_t nib = (i & 1) ? (in[i >> 1] & 0x0F) : (in[i >> 1] >> 4);
            const int16_t pcm = adpcm_decode_sample(dec_, nib);
            if (cfg_.sampleFmt == SAMPLE_FMT_16) {
                out[2 * i] = static_cast<uint8_t>(pcm & 0xFF);
                out[2 * i + 1] = static_cast<uint8_t>((pcm >> 8) & 0xFF);
            } else {
                out[i] = static_cast<uint8_t>((pcm >> 8) + 128);
            }
        }
        return outBytes;
    }

private:
    AudioConfig cfg_;
    AdpcmState enc_;
    AdpcmState dec_;
};

std::unique_ptr<IAudioCodec> CreateAdpcmCodec(const AudioConfig& cfg) {
    return std::make_unique<AdpcmCodec>(cfg);
}

} // namespace jkmc
