// jk_aec_ap.h — webrtc-audio-processing v1.x 的 API 兼容层
//
// 目标版本：webrtc-audio-processing 1.3（已按源码头文件逐一核对）。
// 用 C++17 SFINAE 自动适配 1.x 里最易漂移的两处：
//   1) Initialize 的签名（ProcessingConfig vs 无参）；
//   2) ProcessStream/ProcessReverseStream 的 int16 指针式签名。
//
// 已核实的 v1.3 关键 API：
//   AudioProcessingBuilder().Create()              // 无参，返回 AudioProcessing*，组件默认全关
//   apm->ApplyConfig(config)                       // 必须调用，返回 void
//   apm->Initialize(const ProcessingConfig&)       // 或 Initialize()
//   apm->ProcessStream(const int16_t* const,       // 单指针（interleaved）
//                       const StreamConfig&, const StreamConfig&, int16_t* const)
//   apm->ProcessReverseStream(...)                 // 同上
//   apm->set_stream_delay_ms(int)
//   StreamConfig(int sample_rate_hz, size_t num_channels, bool has_keyboard=false)
//   ProcessingConfig 无 4 参构造：默认构造 + streams[]/input_stream() 等访问器赋值
#ifndef JK_AEC_AP_H
#define JK_AEC_AP_H

#include <memory>
#include <type_traits>
#include <utility>

#include "modules/audio_processing/include/audio_processing.h"

namespace jkaec {

namespace detail {

// ---- Initialize(const ProcessingConfig&) 是否存在 ----
template <typename T, typename = void>
struct has_init_processing_config : std::false_type {};
template <typename T>
struct has_init_processing_config<T, std::void_t<decltype(
    std::declval<T&>().Initialize(
        std::declval<const webrtc::ProcessingConfig&>()))>> : std::true_type {};

// ---- ProcessStream(int16*, ...) 指针式（1.2+/1.3） ----
template <typename T, typename = void>
struct has_process_stream_int16 : std::false_type {};
template <typename T>
struct has_process_stream_int16<T, std::void_t<decltype(
    std::declval<T&>().ProcessStream(
        std::declval<const int16_t* const>(),
        std::declval<const webrtc::StreamConfig&>(),
        std::declval<const webrtc::StreamConfig&>(),
        std::declval<int16_t* const>()))>> : std::true_type {};

template <typename T, typename = void>
struct has_process_reverse_int16 : std::false_type {};
template <typename T>
struct has_process_reverse_int16<T, std::void_t<decltype(
    std::declval<T&>().ProcessReverseStream(
        std::declval<const int16_t* const>(),
        std::declval<const webrtc::StreamConfig&>(),
        std::declval<const webrtc::StreamConfig&>(),
        std::declval<int16_t* const>()))>> : std::true_type {};

// 编译期契约：本兼容层只支持 v1.x 的 int16 指针式 ProcessStream。
static_assert(has_process_stream_int16<webrtc::AudioProcessing>::value,
              "unsupported AudioProcessing API: missing "
              "ProcessStream(const int16_t* const, const StreamConfig&, "
              "const StreamConfig&, int16_t* const)");

} // namespace detail

// 构造 StreamConfig（16bit 采样由 int16 重载隐式决定，v1.3 无 sample_format）
inline webrtc::StreamConfig make_stream(int sample_rate, size_t channels) {
    return webrtc::StreamConfig(sample_rate, channels);
}

// 创建并配置 APM：Create() + ApplyConfig()（各组件默认全关，必须显式打开）
inline std::unique_ptr<webrtc::AudioProcessing> create_apm() {
    std::unique_ptr<webrtc::AudioProcessing> apm(
        webrtc::AudioProcessingBuilder().Create());
    if (!apm) {
        return nullptr;
    }

    webrtc::AudioProcessing::Config cfg;
    cfg.high_pass_filter.enabled = true;
    cfg.echo_canceller.enabled = true;
    cfg.echo_canceller.mobile_mode = false; // false = AEC3，true = AECM
    cfg.noise_suppression.enabled = true;
    cfg.noise_suppression.level =
        webrtc::AudioProcessing::Config::NoiseSuppression::kModerate;

    apm->ApplyConfig(cfg);
    return apm;
}

// 初始化：优先 Initialize(ProcessingConfig)，否则 Initialize()
inline int init_apm(webrtc::AudioProcessing& apm, int sample_rate, size_t channels) {
    if constexpr (detail::has_init_processing_config<webrtc::AudioProcessing>::value) {
        webrtc::ProcessingConfig pc;
        pc.input_stream() = make_stream(sample_rate, channels);
        pc.output_stream() = make_stream(sample_rate, channels);
        pc.reverse_input_stream() = make_stream(sample_rate, channels);
        pc.reverse_output_stream() = make_stream(sample_rate, channels);
        return apm.Initialize(pc);
    } else {
        return apm.Initialize();
    }
}

// 统一封装：先喂远端参考，再消近端回声。返回 0 成功。
// samples 必须为 10ms 的整数倍（8kHz 下 80）。支持 out == near_end。
inline int process_frame(webrtc::AudioProcessing& apm,
                         const int16_t* far_end,
                         const int16_t* near_end,
                         int16_t* out,
                         int sample_rate,
                         size_t channels,
                         size_t samples,
                         int delay_ms) {
    webrtc::StreamConfig in = make_stream(sample_rate, channels);
    webrtc::StreamConfig out_cfg = make_stream(sample_rate, channels);
    webrtc::StreamConfig rev = make_stream(sample_rate, channels);

    // AEC3 延迟提示（并非硬对齐，但能显著加快首次收敛）
    apm.set_stream_delay_ms(delay_ms);

    if (far_end != nullptr) {
        // reverse 输出就地写回 far_end（far_end 由调用方保证可写）
        if (apm.ProcessReverseStream(far_end, rev, rev,
                                     const_cast<int16_t*>(far_end)) != 0) {
            return -1;
        }
    }
    if (apm.ProcessStream(near_end, in, out_cfg, out) != 0) {
        return -2;
    }
    return 0;
}

} // namespace jkaec

#endif // JK_AEC_AP_H
