// lr_mp4.cpp — 自包含 MP4 封装器核心（无第三方依赖）。
// 流式方案：Open 写 ftyp + 预留 mdat 头；Write* 直接追加 mdat 并记录样本；
// Close 回填 mdat 长度并写出 moov。
#include "lr_mp4.h"

#include <algorithm>
#include <cstring>

namespace jklr {
namespace {

// --------------------------------------------------------------- byte io ----
void W8(FILE* f, uint8_t v) { fwrite(&v, 1, 1, f); }
void W16(FILE* f, uint16_t v) { W8(f, v >> 8); W8(f, v & 0xFF); }
void W32(FILE* f, uint32_t v) {
    W8(f, v >> 24); W8(f, v >> 16); W8(f, v >> 8); W8(f, v & 0xFF);
}
void W64(FILE* f, uint64_t v) {
    W32(f, static_cast<uint32_t>(v >> 32));
    W32(f, static_cast<uint32_t>(v & 0xFFFFFFFFULL));
}

// ------------------------------------------------------------ NAL 解析 -----
size_t FindStartCode(const uint8_t* d, size_t n, size_t from) {
    for (size_t i = from; i + 3 <= n; ++i) {
        if (d[i] == 0 && d[i + 1] == 0) {
            if (d[i + 2] == 1) return i;
            if (i + 4 <= n && d[i + 2] == 0 && d[i + 3] == 1) return i;
        }
    }
    return n;
}

bool IsAnnexB(const uint8_t* d, size_t n) {
    if (n >= 4 && d[0] == 0 && d[1] == 0 && d[2] == 0 && d[3] == 1) return true;
    if (n >= 3 && d[0] == 0 && d[1] == 0 && d[2] == 1) return true;
    return false;
}

std::vector<std::vector<uint8_t>> ParseAnnexB(const uint8_t* d, size_t n) {
    std::vector<std::vector<uint8_t>> out;
    size_t pos = 0;
    while (pos < n) {
        size_t sc = FindStartCode(d, n, pos);
        if (sc >= n) break;
        size_t scLen = (sc + 4 <= n && d[sc + 2] == 0 && d[sc + 3] == 1) ? 4 : 3;
        size_t start = sc + scLen;
        size_t end = FindStartCode(d, n, start);
        while (end > start && d[end - 1] == 0) --end;
        if (end > start) out.emplace_back(d + start, d + end - start);
        pos = end;
    }
    return out;
}

std::vector<std::vector<uint8_t>> ParseLengthPrefixed(const uint8_t* d, size_t n) {
    std::vector<std::vector<uint8_t>> out;
    size_t i = 0;
    while (i + 4 <= n) {
        uint32_t len = (uint32_t(d[i]) << 24) | (uint32_t(d[i + 1]) << 16) |
                       (uint32_t(d[i + 2]) << 8) | uint32_t(d[i + 3]);
        i += 4;
        if (len == 0 || i + len > n) break;
        out.emplace_back(d + i, d + i + len);
        i += len;
    }
    return out;
}

uint8_t H264Type(const std::vector<uint8_t>& nal) { return nal.empty() ? 0 : (nal[0] & 0x1F); }
uint8_t H265Type(const std::vector<uint8_t>& nal) { return nal.empty() ? 0 : ((nal[0] >> 1) & 0x3F); }
bool H265Sync(uint8_t t) { return t >= 16 && t <= 21; }

} // namespace

// 声明在 lr_boxes.cpp 中实现（moov 生成，避免单文件过长）。
void WriteMoovImpl(Mp4Muxer& m);

// ================================================================= 生命周期 ===
Mp4Muxer::~Mp4Muxer() {
    if (fp_ && !closed_) Close();
}

bool Mp4Muxer::Open(const std::string& path, VideoType type) {
    if (fp_) return false;
    fp_ = fopen(path.c_str(), "wb");
    if (!fp_) return false;
    type_ = type;
    video_timestamp_ms_ = audio_timestamp_ms_ = 0;
    video_samples_.clear();
    audio_samples_.clear();
    avc_sps_.clear(); avc_pps_.clear();
    hevc_vps_.clear(); hevc_sps_.clear(); hevc_pps_.clear();
    mdat_payload_size_ = 0;

    // ftyp
    fwrite("\x00\x00\x00\x20"
           "ftyp"
           "isom"
           "\x00\x00\x02\x00"
           "isom"
           "iso2"
           "avc1"
           "mp41", 1, 32, fp_);

    // mdat 头：size(1) + 'mdat' + 64 位扩展长度（Close 回填）
    W32(fp_, 1);
    fwrite("mdat", 1, 4, fp_);
    mdat_size_pos_ = static_cast<uint64_t>(ftell(fp_));
    W64(fp_, 0);
    mdat_payload_start_ = static_cast<uint64_t>(ftell(fp_));
    return true;
}

void Mp4Muxer::Close() {
    if (!fp_ || closed_) return;
    if (mdat_size_pos_ != 0) {
        fseek(fp_, static_cast<long>(mdat_size_pos_), SEEK_SET);
        W64(fp_, 16 + mdat_payload_size_);
        fseek(fp_, 0, SEEK_END);
    }
    WriteMoovImpl(*this);
    fclose(fp_);
    fp_ = nullptr;
    closed_ = true;
}

// ============================================================ track 设置 ====
bool Mp4Muxer::SetVideoTrack(int width, int height) {
    if (width <= 0 || height <= 0) return false;
    video_width_ = width; video_height_ = height; video_track_set_ = true;
    return true;
}
bool Mp4Muxer::SetAudioTrack(int sampleRate, int channels) {
    if (sampleRate <= 0 || channels <= 0) return false;
    audio_sample_rate_ = sampleRate; audio_channels_ = channels; audio_track_set_ = true;
    return true;
}
bool Mp4Muxer::SetVideoParser(const uint8_t* data, size_t size) {
    if (!data || size == 0 || type_ != VideoType::HEVC) return false;
    for (auto& nal : ParseNalus(data, size)) CollectHevcConfig(nal);
    return true;
}

// ============================================================ 样本写入 ====
std::vector<std::vector<uint8_t>> Mp4Muxer::ParseNalus(const uint8_t* d, size_t n) {
    if (!d || n == 0) return {};
    return IsAnnexB(d, n) ? ParseAnnexB(d, n) : ParseLengthPrefixed(d, n);
}

void Mp4Muxer::CollectAvcConfig(const std::vector<uint8_t>& nal) {
    uint8_t t = H264Type(nal);
    if (t == 7 && avc_sps_.empty()) avc_sps_ = nal;
    else if (t == 8 && avc_pps_.empty()) avc_pps_ = nal;
}
void Mp4Muxer::CollectHevcConfig(const std::vector<uint8_t>& nal) {
    uint8_t t = H265Type(nal);
    if (t == 32 && hevc_vps_.empty()) hevc_vps_ = nal;
    else if (t == 33 && hevc_sps_.empty()) hevc_sps_ = nal;
    else if (t == 34 && hevc_pps_.empty()) hevc_pps_ = nal;
}

void Mp4Muxer::WriteVideoSample(const std::vector<std::vector<uint8_t>>& nals,
                                uint32_t durMs, bool sync) {
    if (nals.empty()) return;
    MediaSample s;
    s.offset = static_cast<uint64_t>(ftell(fp_));
    s.duration = std::max<uint32_t>(1, durMs);
    s.sync = sync;
    for (auto& nal : nals) {
        W32(fp_, static_cast<uint32_t>(nal.size()));
        fwrite(nal.data(), 1, nal.size(), fp_);
        s.size += 4 + static_cast<uint32_t>(nal.size());
    }
    mdat_payload_size_ += s.size;
    video_samples_.push_back(s);
    video_timestamp_ms_ += s.duration;
}

void Mp4Muxer::ParseAvcFrame(const uint8_t* d, size_t n, uint32_t durMs) {
    auto nals = ParseNalus(d, n);
    bool sync = false;
    for (auto& nal : nals) { CollectAvcConfig(nal); if (H264Type(nal) == 5) sync = true; }
    WriteVideoSample(nals, durMs, sync);
}
void Mp4Muxer::ParseHevcFrame(const uint8_t* d, size_t n, uint32_t durMs) {
    auto nals = ParseNalus(d, n);
    bool sync = false;
    for (auto& nal : nals) { CollectHevcConfig(nal); if (H265Sync(H265Type(nal))) sync = true; }
    WriteVideoSample(nals, durMs, sync);
}

void Mp4Muxer::WriteVideo(const uint8_t* d, size_t n, uint32_t durMs) {
    if (!fp_ || !d || n == 0) return;
    if (type_ == VideoType::HEVC) ParseHevcFrame(d, n, durMs);
    else ParseAvcFrame(d, n, durMs);
}
void Mp4Muxer::WriteAudio(const uint8_t* d, size_t n, uint32_t durMs) {
    if (!fp_ || !d || n == 0) return;
    MediaSample s;
    s.offset = static_cast<uint64_t>(ftell(fp_));
    s.size = static_cast<uint32_t>(n);
    s.duration = std::max<uint32_t>(1, durMs);
    s.sync = true;
    fwrite(d, 1, n, fp_);
    mdat_payload_size_ += s.size;
    audio_samples_.push_back(s);
    audio_timestamp_ms_ += s.duration;
}

} // namespace jklr
