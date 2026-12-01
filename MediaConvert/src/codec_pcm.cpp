// codec_pcm.cpp — PCM 透传（codeId 140）
#include "mc_codec.h"
#include <cstring>
#include <algorithm>

namespace jkmc {

class PcmCodec : public IAudioCodec {
public:
    int encode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!in || !out || inSize <= 0) return 0;
        const int n = std::min(inSize, outCap);
        std::memcpy(out, in, (size_t)n);
        return n;
    }

    int decode(const uint8_t* in, int inSize, uint8_t* out, int outCap) override {
        if (!in || !out || inSize <= 0) return 0;
        const int n = std::min(inSize, outCap);
        std::memcpy(out, in, (size_t)n);
        return n;
    }
};

std::unique_ptr<IAudioCodec> CreatePcmCodec() {
    return std::make_unique<PcmCodec>();
}

} // namespace jkmc
