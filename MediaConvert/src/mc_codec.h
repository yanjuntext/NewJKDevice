// mc_codec.h — 音视频编解码核心接口（纯 C++，无 JNI 依赖，便于单元测试）
//
// 设计目标：替换旧 com.tutk.libmediaconvert.*（libMediaConvert.so），
// 16KB Page Size 兼容，全部音频 codec 软实现。
#pragma once

#include <cstdint>
#include <memory>

namespace jkmc {

// 与 Java 层 AudioCodec 枚举值保持一致（沿用 TUTK 的 codeId，保证与设备端互通）
enum AudioCodec : int {
    AUDIO_CODEC_NONE      = 0,
    AUDIO_CODEC_AAC_RAW   = 134,
    AUDIO_CODEC_AAC_ADTS  = 135,
    AUDIO_CODEC_AAC_LATM  = 136,
    AUDIO_CODEC_G711U     = 137,
    AUDIO_CODEC_G711A     = 138,
    AUDIO_CODEC_ADPCM     = 139,
    AUDIO_CODEC_PCM       = 140,
    AUDIO_CODEC_SPEEX     = 141,
    AUDIO_CODEC_MP3       = 142,
    AUDIO_CODEC_G726      = 143,
};

// 采样位深
enum SampleFmt : int {
    SAMPLE_FMT_8  = 0,
    SAMPLE_FMT_16 = 1,
};

// 声道
enum ChannelFmt : int {
    CHANNEL_FMT_MONO  = 0,
    CHANNEL_FMT_STEREO = 1,
};

struct AudioConfig {
    int sampleRate;   // 8000 / 16000
    int sampleFmt;    // SAMPLE_FMT_8 / SAMPLE_FMT_16
    int channelFmt;   // CHANNEL_FMT_MONO / CHANNEL_FMT_STEREO

    AudioConfig() : sampleRate(8000), sampleFmt(SAMPLE_FMT_16), channelFmt(CHANNEL_FMT_MONO) {}
    AudioConfig(int sr, int sf, int cf) : sampleRate(sr), sampleFmt(sf), channelFmt(cf) {}
};

// 音频编解码器接口。
// encode: PCM -> 压缩音频；decode: 压缩音频 -> PCM。
// 返回值 = 写入 out 的字节数；<= 0 表示失败或无可处理数据。
class IAudioCodec {
public:
    virtual ~IAudioCodec() = default;
    virtual int encode(const uint8_t* in, int inSize, uint8_t* out, int outCap) = 0;
    virtual int decode(const uint8_t* in, int inSize, uint8_t* out, int outCap) = 0;
};

// 工厂：根据 codec + 参数创建编解码器（失败返回 nullptr）。
std::unique_ptr<IAudioCodec> CreateAudioCodec(AudioCodec codec, const AudioConfig& cfg);

// 是否是需要帧对齐/有状态处理的 codec（用于日志与边界判断）
const char* AudioCodecName(AudioCodec codec);

} // namespace jkmc
