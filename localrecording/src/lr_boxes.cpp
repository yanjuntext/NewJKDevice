// lr_boxes.cpp — moov 生成（stbl / trak / sample entry / avcC / hvcC / esds）。
#include "lr_mp4.h"

#include <algorithm>
#include <cstring>

namespace jklr {
namespace {

constexpr uint32_t kTimescale = 1000;

// ------------------------------------------------------------ BoxWriter -----
class BoxWriter {
public:
    std::vector<uint8_t> b;
    void U8(uint8_t v) { b.push_back(v); }
    void U16(uint16_t v) { U8(v >> 8); U8(v & 0xFF); }
    void U32(uint32_t v) { U8(v >> 24); U8(v >> 16); U8(v >> 8); U8(v & 0xFF); }
    void U64(uint64_t v) { U32(uint32_t(v >> 32)); U32(uint32_t(v & 0xFFFFFFFFULL)); }
    void CC(const char* s) { U8(s[0]); U8(s[1]); U8(s[2]); U8(s[3]); }
    void Bytes(const uint8_t* p, size_t n) { b.insert(b.end(), p, p + n); }
    void Zeros(size_t n) { b.insert(b.end(), n, 0); }

    size_t Begin(const char* t) { size_t p = b.size(); U32(0); CC(t); return p; }
    void End(size_t p) {
        uint32_t sz = uint32_t(b.size() - p);
        b[p] = sz >> 24; b[p + 1] = sz >> 16; b[p + 2] = sz >> 8; b[p + 3] = sz;
    }
    size_t BeginFull(const char* t, uint32_t flags = 0) {
        size_t p = Begin(t); U32(flags); return p;
    }
};

// ----------------------------------------------------- H.265 SPS 解析 -------
struct BitReader {
    const uint8_t* p; size_t bit = 0;
    uint32_t Read(int n) {
        uint32_t v = 0;
        for (int i = 0; i < n; ++i) {
            v = (v << 1) | ((p[bit >> 3] >> (7 - (bit & 7))) & 1u);
            ++bit;
        }
        return v;
    }
};

// 解析 SPS profile_tier_level -> 12 字节。
void HevcProfile(const std::vector<uint8_t>& sps, uint8_t out[12]) {
    std::memset(out, 0, 12);
    if (sps.size() < 2) { out[0] = 0x01; out[1] = 0x60; out[11] = 0x1E; return; }
    BitReader r{sps.data() + 2, 0};
    r.Read(4); r.Read(3); r.Read(1); // vps_id / max_sub_layers / nesting
    uint32_t sp = r.Read(2), tier = r.Read(1), idc = r.Read(5);
    out[0] = uint8_t((sp << 6) | (tier << 5) | idc);
    uint32_t compat = r.Read(32);
    out[1] = compat >> 24; out[2] = compat >> 16; out[3] = compat >> 8; out[4] = compat;
    for (int i = 0; i < 6; ++i) out[5 + i] = uint8_t(r.Read(8));
    out[11] = uint8_t(r.Read(8));
}

// ---------------------------------------------------------- 样本表 ----------
void AppendStbl(BoxWriter& w, const std::vector<MediaSample>& s, bool syncTable) {
    size_t p;
    p = w.BeginFull("stts");
    w.U32(uint32_t(s.size()));
    for (auto& x : s) { w.U32(1); w.U32(x.duration); }
    w.End(p);

    if (syncTable) {
        uint32_t cnt = 0;
        for (auto& x : s) if (x.sync) ++cnt;
        p = w.BeginFull("stss");
        w.U32(cnt);
        for (size_t i = 0; i < s.size(); ++i) if (s[i].sync) w.U32(uint32_t(i + 1));
        w.End(p);
    }

    p = w.BeginFull("stsc");
    w.U32(1); w.U32(1); w.U32(1); w.U32(1);
    w.End(p);

    p = w.BeginFull("stsz");
    w.U32(0);
    w.U32(uint32_t(s.size()));
    for (auto& x : s) w.U32(x.size);
    w.End(p);

    bool need64 = false;
    for (auto& x : s) if (x.offset > 0xFFFFFFFFULL) need64 = true;
    p = w.BeginFull(need64 ? "co64" : "stco");
    w.U32(uint32_t(s.size()));
    for (auto& x : s) {
        if (need64) w.U64(x.offset);
        else w.U32(uint32_t(x.offset));
    }
    w.End(p);
}

void AppendMatrix(BoxWriter& w) {
    w.U32(0x00010000); w.U32(0); w.U32(0);
    w.U32(0); w.U32(0x00010000); w.U32(0);
    w.U32(0); w.U32(0); w.U32(0x40000000);
}

void AppendHdlr(BoxWriter& w, const char* type, const char* name) {
    size_t p = w.BeginFull("hdlr");
    w.U32(0);           // pre_defined
    w.CC(type);         // handler_type
    w.Zeros(12);        // reserved
    size_t len = std::strlen(name) + 1;
    w.Bytes(reinterpret_cast<const uint8_t*>(name), len);
    if (len & 1) w.U8(0); // 偶数对齐
    w.End(p);
}

void AppendDref(BoxWriter& w) {
    size_t p = w.BeginFull("dref");
    w.U32(1);
    size_t u = w.BeginFull("url", 1); // self-contained
    w.End(u);
    w.End(p);
}

} // namespace

// ============================================================ codec 配置 =====

std::vector<uint8_t> Mp4Muxer::BuildAudioSpecificConfig() const {
    int idx = 3;
    switch (audio_sample_rate_) {
        case 96000: idx = 0; break; case 88200: idx = 1; break; case 64000: idx = 2; break;
        case 48000: idx = 3; break; case 44100: idx = 4; break; case 32000: idx = 5; break;
        case 24000: idx = 6; break; case 22050: idx = 7; break; case 16000: idx = 8; break;
        case 12000: idx = 9; break; case 11025: idx = 10; break; case 8000: idx = 11; break;
        case 7350: idx = 12; break;
    }
    uint16_t v = uint16_t((2u << 11) | (uint32_t(idx) << 7) | (uint32_t(audio_channels_) << 3));
    std::vector<uint8_t> asc(2);
    asc[0] = v >> 8; asc[1] = v & 0xFF;
    return asc;
}

std::vector<uint8_t> Mp4Muxer::BuildEsds() const {
    std::vector<uint8_t> asc = BuildAudioSpecificConfig();

    // DecoderConfigDescriptor 内容
    std::vector<uint8_t> dcdBody;
    dcdBody.push_back(0x40); // MPEG-4 Audio
    dcdBody.push_back(0x15); // streamType Audio
    dcdBody.push_back(0x00); dcdBody.push_back(0x00); dcdBody.push_back(0x00); // bufferSizeDB
    dcdBody.push_back(0x00); dcdBody.push_back(0x00); dcdBody.push_back(0x00); dcdBody.push_back(0x00); // maxBitrate
    dcdBody.push_back(0x00); dcdBody.push_back(0x00); dcdBody.push_back(0x00); dcdBody.push_back(0x00); // avgBitrate
    dcdBody.push_back(0x05); dcdBody.push_back(uint8_t(asc.size())); // DecoderSpecificInfo
    dcdBody.insert(dcdBody.end(), asc.begin(), asc.end());

    // 完整 DecoderConfigDescriptor（tag 0x04 + length + body）
    std::vector<uint8_t> dcd;
    dcd.push_back(0x04);
    dcd.push_back(uint8_t(dcdBody.size()));
    dcd.insert(dcd.end(), dcdBody.begin(), dcdBody.end());

    // ES_Descriptor
    std::vector<uint8_t> es;
    es.push_back(0x03);
    es.push_back(uint8_t(2 + 1 + dcd.size() + 3)); // ES_ID(2) + flags(1) + dcd + SLConfig(3)
    es.push_back(0x00); es.push_back(0x02); es.push_back(0x00); // ES_ID=2(音轨), flags
    es.insert(es.end(), dcd.begin(), dcd.end());
    es.push_back(0x06); es.push_back(0x01); es.push_back(0x02); // SLConfig

    BoxWriter w;
    size_t p = w.BeginFull("esds");
    w.Bytes(es.data(), es.size());
    w.End(p);
    return w.b;
}

std::vector<uint8_t> Mp4Muxer::BuildAvcC() const {
    BoxWriter w;
    w.U8(1);
    if (!avc_sps_.empty()) { w.U8(avc_sps_[1]); w.U8(avc_sps_[2]); w.U8(avc_sps_[3]); }
    else { w.U8(0x42); w.U8(0x00); w.U8(0x1F); }
    w.U8(0xFF); // 4 字节长度前缀
    w.U8(0xE0 | 1);
    w.U16(uint16_t(avc_sps_.size())); w.Bytes(avc_sps_.data(), avc_sps_.size());
    w.U8(1);
    w.U16(uint16_t(avc_pps_.size())); w.Bytes(avc_pps_.data(), avc_pps_.size());
    return w.b;
}

std::vector<uint8_t> Mp4Muxer::BuildHvcC() const {
    uint8_t prof[12];
    HevcProfile(hevc_sps_, prof);

    BoxWriter w;
    w.U8(1);
    w.Bytes(prof, 12);
    w.U16(0xF000); // min_spatial_segmentation_idc=0
    w.U8(0xFC);    // parallelismType=0
    w.U8(0xFD);    // chromaFormat=1 (4:2:0)
    w.U8(0xF8);    // bitDepthLumaMinus8=0
    w.U8(0xF8);    // bitDepthChromaMinus8=0
    w.U16(0);      // avgFrameRate
    w.U8(0x0F);    // lengthSizeMinusOne=3

    int n = 0;
    if (!hevc_vps_.empty()) ++n;
    if (!hevc_sps_.empty()) ++n;
    if (!hevc_pps_.empty()) ++n;
    w.U8(uint8_t(n));

    auto arr = [&](uint8_t t, const std::vector<uint8_t>& nal) {
        if (nal.empty()) return;
        w.U8(0x80 | t);
        w.U16(1);
        w.U16(uint16_t(nal.size()));
        w.Bytes(nal.data(), nal.size());
    };
    arr(32, hevc_vps_); arr(33, hevc_sps_); arr(34, hevc_pps_);
    return w.b;
}

// ============================================================ moov 生成 ======

void WriteMoovImpl(Mp4Muxer& m) {
    BoxWriter moov;
    size_t moovPos = moov.Begin("moov");

    uint32_t vdur = 0, adur = 0;
    for (auto& s : m.video_samples_) vdur += s.duration;
    for (auto& s : m.audio_samples_) adur += s.duration;
    uint32_t total = std::max(vdur, adur);

    // ---- mvhd ----
    {
        size_t p = moov.BeginFull("mvhd");
        moov.U32(0); moov.U32(0);
        moov.U32(kTimescale);
        moov.U32(total);
        moov.U32(0x00010000);      // rate
        moov.U16(0x0100); moov.U16(0); // volume
        moov.U32(0); moov.U32(0);
        AppendMatrix(moov);
        moov.Zeros(24);            // pre_defined
        moov.U32(3);               // next_track_ID
        moov.End(p);
    }

    // ---- video trak ----
    if (m.video_track_set_) {
        size_t tp = moov.Begin("trak");

        size_t p = moov.BeginFull("tkhd", 0x000003);
        moov.U32(0); moov.U32(0);
        moov.U32(1);               // track_ID
        moov.U32(0);
        moov.U32(vdur);
        moov.U32(0); moov.U32(0);
        moov.U16(0); moov.U16(0);  // layer / alt group
        moov.U16(0); moov.U16(0);  // volume=0(视频) / reserved
        AppendMatrix(moov);
        moov.U32(uint32_t(m.video_width_) << 16);
        moov.U32(uint32_t(m.video_height_) << 16);
        moov.End(p);

        size_t mp = moov.Begin("mdia");

        p = moov.BeginFull("mdhd");
        moov.U32(0); moov.U32(0);
        moov.U32(kTimescale);
        moov.U32(vdur);
        moov.U16(0x55C4); moov.U16(0); // language 'und'
        moov.End(p);

        AppendHdlr(moov, "vide", "VideoHandler");

        size_t minf = moov.Begin("minf");

        p = moov.BeginFull("vmhd", 1);
        moov.U16(0); moov.U16(0); moov.U16(0); moov.U16(0); // graphicsmode + opcolor
        moov.End(p);

        size_t dinf = moov.Begin("dinf");
        AppendDref(moov);
        moov.End(dinf);

        size_t stbl = moov.Begin("stbl");

        p = moov.BeginFull("stsd");
        moov.U32(1); // entry_count
        {
            size_t se = moov.Begin(m.type_ == VideoType::HEVC ? "hvc1" : "avc1");
            moov.Zeros(6);
            moov.U16(1);           // data_reference_index
            moov.U16(0); moov.U16(0);
            moov.Zeros(12);        // pre_defined[3]
            moov.U16(uint16_t(m.video_width_));
            moov.U16(uint16_t(m.video_height_));
            moov.U32(0x00480000);  // horizresolution
            moov.U32(0x00480000);  // vertresolution
            moov.U32(0);
            moov.U16(1);           // frame_count
            moov.Zeros(32);        // compressorname
            moov.U16(0x0018);      // depth
            moov.U16(0xFFFF);
            std::vector<uint8_t> cfg = (m.type_ == VideoType::HEVC) ? m.BuildHvcC() : m.BuildAvcC();
            size_t cc = moov.Begin(m.type_ == VideoType::HEVC ? "hvcC" : "avcC");
            moov.Bytes(cfg.data(), cfg.size());
            moov.End(cc);
            moov.End(se);
        }
        moov.End(p);

        AppendStbl(moov, m.video_samples_, true);
        moov.End(stbl);
        moov.End(minf);
        moov.End(mp);
        moov.End(tp);
    }

    // ---- audio trak ----
    if (m.audio_track_set_) {
        size_t tp = moov.Begin("trak");

        size_t p = moov.BeginFull("tkhd", 0x000003);
        moov.U32(0); moov.U32(0);
        moov.U32(2);               // track_ID
        moov.U32(0);
        moov.U32(adur);
        moov.U32(0); moov.U32(0);
        moov.U16(0); moov.U16(0);
        moov.U16(0x0100); moov.U16(0); // volume=1(音频)
        AppendMatrix(moov);
        moov.U32(0); moov.U32(0);  // 尺寸占位
        moov.End(p);

        size_t mp = moov.Begin("mdia");

        p = moov.BeginFull("mdhd");
        moov.U32(0); moov.U32(0);
        moov.U32(kTimescale);
        moov.U32(adur);
        moov.U16(0x55C4); moov.U16(0);
        moov.End(p);

        AppendHdlr(moov, "soun", "SoundHandler");

        size_t minf = moov.Begin("minf");

        p = moov.BeginFull("smhd");
        moov.U16(0); moov.U16(0);
        moov.End(p);

        size_t dinf = moov.Begin("dinf");
        AppendDref(moov);
        moov.End(dinf);

        size_t stbl = moov.Begin("stbl");

        p = moov.BeginFull("stsd");
        moov.U32(1);
        {
            size_t se = moov.Begin("mp4a");
            moov.Zeros(6);
            moov.U16(1);           // data_reference_index
            moov.U32(0); moov.U32(0);
            moov.U16(uint16_t(m.audio_channels_));
            moov.U16(16);          // samplesize
            moov.U16(0); moov.U16(0);
            moov.U32(uint32_t(m.audio_sample_rate_) << 16);
            std::vector<uint8_t> esds = m.BuildEsds();
            moov.Bytes(esds.data(), esds.size());
            moov.End(se);
        }
        moov.End(p);

        AppendStbl(moov, m.audio_samples_, false);
        moov.End(stbl);
        moov.End(minf);
        moov.End(mp);
        moov.End(tp);
    }

    moov.End(moovPos);
    fwrite(moov.b.data(), 1, moov.b.size(), m.fp_);
}

} // namespace jklr
