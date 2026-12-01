// mc_codec.cpp — 编解码器工厂
#include "mc_codec.h"

namespace jkmc {

// 各 codec 的创建函数（定义在各自 .cpp）
std::unique_ptr<IAudioCodec> CreatePcmCodec();
std::unique_ptr<IAudioCodec> CreateG711Codec(bool aLaw, const AudioConfig& cfg);
std::unique_ptr<IAudioCodec> CreateAdpcmCodec(const AudioConfig& cfg);
std::unique_ptr<IAudioCodec> CreateG726Codec(const AudioConfig& cfg);
// 阶段 2：Speex / AAC / MP3
std::unique_ptr<IAudioCodec> CreateSpeexCodec(const AudioConfig& cfg);
std::unique_ptr<IAudioCodec> CreateAacCodec(int packing, const AudioConfig& cfg);
std::unique_ptr<IAudioCodec> CreateMp3Codec(const AudioConfig& cfg);

const char* AudioCodecName(AudioCodec codec) {
    switch (codec) {
        case AUDIO_CODEC_AAC_RAW:  return "AAC_RAW";
        case AUDIO_CODEC_AAC_ADTS: return "AAC_ADTS";
        case AUDIO_CODEC_AAC_LATM: return "AAC_LATM";
        case AUDIO_CODEC_G711U:    return "G711U";
        case AUDIO_CODEC_G711A:    return "G711A";
        case AUDIO_CODEC_ADPCM:    return "ADPCM";
        case AUDIO_CODEC_PCM:      return "PCM";
        case AUDIO_CODEC_SPEEX:    return "SPEEX";
        case AUDIO_CODEC_MP3:      return "MP3";
        case AUDIO_CODEC_G726:     return "G726";
        default:                   return "NONE";
    }
}

std::unique_ptr<IAudioCodec> CreateAudioCodec(AudioCodec codec, const AudioConfig& cfg) {
    switch (codec) {
        case AUDIO_CODEC_PCM:
            return CreatePcmCodec();
        case AUDIO_CODEC_G711A:
            return CreateG711Codec(true, cfg);
        case AUDIO_CODEC_G711U:
            return CreateG711Codec(false, cfg);
        case AUDIO_CODEC_ADPCM:
            return CreateAdpcmCodec(cfg);
        case AUDIO_CODEC_G726:
            return CreateG726Codec(cfg);
        case AUDIO_CODEC_SPEEX:
            return CreateSpeexCodec(cfg);
        case AUDIO_CODEC_AAC_RAW:
            return CreateAacCodec(0, cfg);
        case AUDIO_CODEC_AAC_ADTS:
            return CreateAacCodec(1, cfg);
        case AUDIO_CODEC_AAC_LATM:
            return CreateAacCodec(2, cfg);
        case AUDIO_CODEC_MP3:
            return CreateMp3Codec(cfg);
        default:
            return nullptr;
    }
}

} // namespace jkmc
