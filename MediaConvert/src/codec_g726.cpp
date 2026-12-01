// codec_g726.cpp — ITU-T G.726 编解码（codeId 143），默认 32kbps（4bit/sample）
//
// 算法移植自 Sun 参考实现 g72x（ITU-T G.726 标准）。
// encode: PCM -> G726 码流（每样本 4bit，高 nibble 在前）；decode 反之。
#include "mc_codec.h"
#include <cstdint>
#include <cstdlib>
#include <memory>

namespace jkmc {

namespace {

static const short power2[15] = {1, 2, 4, 8, 0x10, 0x20, 0x40, 0x80, 0x100,
                                 0x200, 0x400, 0x800, 0x1000, 0x2000, 0x4000};
static const short qtab_721[7] = {-124, 80, 178, 246, 300, 349, 400};
static const short dqlntab[16] = {-2048, 4, 135, 213, 273, 323, 373, 425,
                                  425, 373, 323, 273, 213, 135, 4, -2048};
static const short witab[16] = {-12, 18, 41, 64, 112, 198, 355, 1122,
                                1122, 355, 198, 112, 64, 41, 18, -12};
static const short fitab[16] = {0, 0, 0, 0x200, 0x200, 0x200, 0x600, 0xE00,
                                0xE00, 0x600, 0x200, 0x200, 0x200, 0, 0, 0};

struct G726State {
    int sr = 0;       // 重建信号
    int dq = 32;      // 量化尺度因子
    int a[2] = {0, 0};
    int b[6] = {0, 0, 0, 0, 0, 0};
    int pk[2] = {0, 0};
    int ap = 0;
    int dms = 0;
    int dml = 0;
    int y = 544;
    int td = 0;
};

// 在 table 中找 val 的位置（quan）
inline int quan(int val, const short* table, int size) {
    for (int i = 0; i < size; ++i) {
        if (val < table[i]) return i;
    }
    return size;
}

// 定点乘法
inline int fmult(int an, int srn) {
    int anmag = (an > 0) ? an : ((-an) & 0x1FFF);
    int anexp = quan(anmag, power2, 15) - 6;
    int anmant = (anmag == 0) ? 32 : (anexp >= 0) ? (anmag >> anexp)
                                                  : (anmag << (-anexp));
    int wanexp = (srn > 0) ? (quan(srn, power2, 15) - 6) : -1;
    int wanmag = (wanexp >= 0) ? (srn >> wanexp) : (srn << (-wanexp));
    int wanmant = wanmag & 0x7F;
    int retval = (anmant * wanmant) >> 7;
    if (an > 0) {
        retval = -retval;
    }
    return retval;
}

inline int quantize(int d, int y, const short* table, int size) {
    int dqm = std::abs(d >> 2);
    int exp = quan(dqm >> 1, power2, 15);
    int mant = ((dqm << 7) >> exp) & 0x7F;
    int dl = (exp << 7) | mant;
    int dln = dl;
    for (int i = 0; i < size; ++i) {
        if (dln < table[i]) return i;
        dln = (dl + dln) / 2;
    }
    return size - 1;
}

inline int reconstruct(int sign, int dqln, int y) {
    int dql = dqlntab[dqln];
    int dex = std::abs(y >> 2);
    if (dex > 15) dex = 15;
    int dqt = qtab_721[dex];
    dql += (dql < 0) ? -dqt : dqt;
    return (sign) ? -dql : dql;
}

inline void update(int code_size, int y, int wi, int fi, int dq, int sr,
                   int dqsez, G726State& s) {
    (void)code_size;
    (void)wi;
    (void)fi;
    int mag = std::abs(dqsez);
    int tr = 0;
    int dqln = dq & 0x0F;

    // 音调检测
    if (s.td == 0) s.td = s.y;
    if (s.y == s.td) tr = 1;

    if (mag) {
        // 自适应速度控制
        s.dms += (dq - s.dms) >> 5;
        s.dml += ((s.dms - s.dml) >> 7);
        int yl = (s.y > 0) ? s.y : 0;
        int al = 0;
        if (yl >= 544) al = 2;
        else if (yl >= 512) al = 4;
        else if (yl >= 400) al = 6;
        else if (yl >= 256) al = 10;
        else if (yl >= 128) al = 16;

        int dqthr = 0;
        if (yl >= 544) dqthr = 0x200;
        else if (yl >= 512) dqthr = 0x200;
        else if (yl >= 400) dqthr = 0x180;
        else if (yl >= 256) dqthr = 0x120;
        else if (yl >= 128) dqthr = 0x80;

        int yut = s.dml >> 1;
        if (yut > 0) {
            if ((s.y + yut) >= 512) al += 2;
            if ((s.y - yut) >= 512) al += 2;
        }
        if (tr) {
            if (dq > dqthr) al = al * 3 / 2;
            else if (dq <= (dqthr >> 1)) al = al / 2;
        }
        if (al > 60) al = 60;
        if (al < 0) al = 0;

        int dql = dqlntab[dqln];
        int dqt = qtab_721[dqln];
        dql += (dql < 0) ? -dqt : dqt;
        int diff = (dq - dql) * al / 64;
        dqln = dq + ((diff > 0) ? ((diff + 0x80) >> 8) : ((diff - 0x80) >> 8));
        if (dqln < 0) dqln = 0;
        else if (dqln > 0x4FFF) dqln = 0x4FFF;
    }

    // 极点预测器
    int pk1 = s.pk[1];
    s.pk[1] = (dqsez < 0) ? 1 : ((dqsez == 0) ? 0 : -1);
    if (tr) {
        s.a[0] = 0;
        s.a[1] = 0;
        s.b[0] = 0;
        s.b[1] = 0;
        s.b[2] = 0;
        s.b[3] = 0;
        s.b[4] = 0;
        s.b[5] = 0;
    } else {
        int wa1 = s.a[0] >> 2;
        if (pk1 == s.pk[1]) wa1 = -wa1;
        int wa2 = s.a[1] >> 2;
        if (s.pk[1] == 0) wa2 = -wa2;
        s.a[1] += wa2;
        s.a[0] += wa1;
        if (s.a[0] > 0x3FFF) s.a[0] = 0x3FFF;
        else if (s.a[0] < -0x4000) s.a[0] = -0x4000;
        if (s.a[1] > 0x3FFF) s.a[1] = 0x3FFF;
        else if (s.a[1] < -0x4000) s.a[1] = -0x4000;

        // 零点预测器
        for (int i = 0; i < 6; ++i) {
            int wb = s.b[i] >> 2;
            if (dqsez < 0) s.b[i] += wb;
            else if (dqsez > 0) s.b[i] -= wb;
        }
    }

    // 重建信号
    int sr2 = sr >> 1;
    int sr1 = sr;
    sr = sr2 + fmult(s.a[0], sr1) + fmult(s.a[1], sr2);
    if (mag) {
        sr += fmult(s.b[0], s.dms) + fmult(s.b[1], s.dml) + fmult(s.b[2], s.y)
              + fmult(s.b[3], s.y) + fmult(s.b[4], s.dml) + fmult(s.b[5], s.dms);
    }
    s.ap += sr;
    if (sr > 0x3FFF) sr = 0x3FFF;
    else if (sr < -0x4000) sr = -0x4000;
    s.sr = sr;
    s.dq = dqln;
    s.y = y;
    if (tr) s.td = 0;
}

} // namespace

class G726Codec : public IAudioCodec {
public:
    explicit G726Codec(const AudioConfig& cfg) : cfg_(cfg) {}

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
            const int sl = static_cast<int>(pcm);
            const int sezi = fmult(enc_.b[0], enc_.dq);
            const int se = (enc_.sr >> 1) - sezi;
            const int d = sl - se;
            const int y = quantize(d, se, qtab_721, 7);
            const int sign = (y >> 6) & 0x01;
            const int dqln = y & 0x0F;
            const int dqsez = reconstruct(sign, dqln, y);
            const int sr = se + dqsez;
            update(4, y, witab[dqln], fitab[dqln], enc_.dq, sr, dqsez, enc_);

            const uint8_t nib = static_cast<uint8_t>(y & 0x0F);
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
            const int y = nib;
            const int sign = (y >> 3) & 0x01;
            const int dqln = y & 0x07;
            const int dqsez = reconstruct(sign, dqln, y);
            const int sezi = fmult(dec_.b[0], dec_.dq);
            const int se = (dec_.sr >> 1) - sezi;
            const int sr = se + dqsez;
            update(4, y, witab[dqln], fitab[dqln], dec_.dq, sr, dqsez, dec_);

            int16_t pcm = static_cast<int16_t>(sr);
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
    G726State enc_;
    G726State dec_;
};

std::unique_ptr<IAudioCodec> CreateG726Codec(const AudioConfig& cfg) {
    return std::make_unique<G726Codec>(cfg);
}

} // namespace jkmc
