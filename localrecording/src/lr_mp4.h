// lr_mp4.h — 自包含 MP4 封装器（纯 C++，无 JNI 依赖）
//
// 设计目标：替换旧 com.tutk.liblocalrecorder.LocalRecorder（libLocalRecorder.so，
// 基于 mp4v2，存在 RELRO 段 16KB 对齐失败问题），16KB Page Size 兼容。
//
// 输入：
//   - 视频：H.264(Annex-B/AVCC) / H.265(Annex-B/HVCC) 编码帧
//   - 音频：AAC 裸帧（AudioSpecificConfig 由采样率/声道推导）
// 输出：合法 MP4（ftyp + mdat + moov，H.264 使用 avcC，H.265 使用 hvcC）。
#pragma once

#include <cstdint>
#include <cstdio>
#include <string>
#include <vector>

namespace jklr {

class Mp4Muxer;
// moov 生成实现（定义在 lr_boxes.cpp，作为友元访问 Mp4Muxer 私有成员）。
void WriteMoovImpl(Mp4Muxer& m);

// 视频封装类型（与 Java 层 LocalRecorder.VIDEO_TYPE_* 一致）
enum class VideoType : int {
    AVC = 1,
    HEVC = 2,
};

// 单个媒体样本的封装元数据（用于 Close 时生成 moov 的 sample table）
struct MediaSample {
    uint64_t offset = 0;   // 样本 payload 在文件中的绝对偏移
    uint32_t size = 0;     // 样本 payload 字节数（长度前缀后的 NAL 序列）
    uint32_t duration = 0; // 时长（timescale = 1000，即毫秒）
    bool sync = false;     // 是否为同步样本（关键帧）
};

class Mp4Muxer {
public:
    ~Mp4Muxer();

    // 打开并创建 MP4 文件（写 ftyp + 预留 mdat 头）。
    bool Open(const std::string& path, VideoType type);
    // 结束封装：回填 mdat 大小并写出 moov。
    void Close();

    // 设置视频轨参数（宽高，像素）。
    bool SetVideoTrack(int width, int height);
    // 设置音频轨参数（采样率、声道数）。
    bool SetAudioTrack(int sampleRate, int channels);
    // 设置 H.265 的 VPS/SPS/PPS（来自解码器，Annex-B 或长度前缀格式）。
    bool SetVideoParser(const uint8_t* data, size_t size);

    // 写入一帧视频（durationMs 为该帧时长，毫秒）。
    void WriteVideo(const uint8_t* data, size_t size, uint32_t durationMs);
    // 写入一帧音频（AAC 裸帧，durationMs 为该帧时长，毫秒）。
    void WriteAudio(const uint8_t* data, size_t size, uint32_t durationMs);

    int64_t VideoTimestampMs() const { return video_timestamp_ms_; }
    int64_t AudioTimestampMs() const { return audio_timestamp_ms_; }
    int32_t VideoDurationMs() const { return static_cast<int32_t>(video_timestamp_ms_); }

    friend void WriteMoovImpl(Mp4Muxer& m);

private:
    void ParseAvcFrame(const uint8_t* data, size_t size, uint32_t durationMs);
    void ParseHevcFrame(const uint8_t* data, size_t size, uint32_t durationMs);
    void WriteVideoSample(const std::vector<std::vector<uint8_t>>& nals,
                          uint32_t durationMs, bool sync);

    // 把 Annex-B / 长度前缀统一解析为 NAL 列表。
    static std::vector<std::vector<uint8_t>> ParseNalus(const uint8_t* data, size_t size);
    // 收集 codec 配置 NAL（SPS/PPS 或 VPS/SPS/PPS）。
    void CollectAvcConfig(const std::vector<uint8_t>& nal);
    void CollectHevcConfig(const std::vector<uint8_t>& nal);

    std::vector<uint8_t> BuildAvcC() const;
    std::vector<uint8_t> BuildHvcC() const;
    std::vector<uint8_t> BuildAudioSpecificConfig() const;
    std::vector<uint8_t> BuildEsds() const;

    FILE* fp_ = nullptr;
    VideoType type_ = VideoType::AVC;
    bool video_track_set_ = false;
    bool audio_track_set_ = false;

    int video_width_ = 0;
    int video_height_ = 0;
    int audio_sample_rate_ = 0;
    int audio_channels_ = 0;

    std::vector<MediaSample> video_samples_;
    std::vector<MediaSample> audio_samples_;

    int64_t video_timestamp_ms_ = 0;
    int64_t audio_timestamp_ms_ = 0;

    // codec 配置 NAL（不含起始码 / 长度前缀）
    std::vector<uint8_t> avc_sps_;
    std::vector<uint8_t> avc_pps_;
    std::vector<uint8_t> hevc_vps_;
    std::vector<uint8_t> hevc_sps_;
    std::vector<uint8_t> hevc_pps_;

    uint64_t mdat_size_pos_ = 0;       // mdat 64 位长度字段的文件偏移
    uint64_t mdat_payload_start_ = 0;  // 第一个样本 payload 的文件偏移
    uint64_t mdat_payload_size_ = 0;   // 所有样本 payload 总字节数

    bool closed_ = false;
};

} // namespace jklr
