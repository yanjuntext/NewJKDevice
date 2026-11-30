// jk_aec.h — WebRTC AEC 处理库的 C ABI（与 JNI 解耦，便于单测与替换）
//
// 说明：
//  - 本头文件不依赖任何 WebRTC 头文件，可作为稳定的对外接口。
//  - 采样格式固定为 16bit 有符号、单声道。
//  - 内部按 WebRTC 的 10ms 块处理，调用方按 10ms 整数倍喂入即可。
#ifndef JK_AEC_H
#define JK_AEC_H

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

/** 不透明句柄 */
typedef struct JkAec JkAec;

/**
 * 创建 AEC 实例。
 * @param sample_rate 采样率，支持 8000 / 16000 / 48000（推荐 8000）。
 * @return 成功返回非空句柄，失败返回 NULL。
 */
JkAec *jk_aec_create(int sample_rate);

/** 销毁实例，传入 NULL 安全。 */
void jk_aec_destroy(JkAec *handle);

/**
 * 处理一帧近端（麦克风）音频，消除远端（播放）回声。
 *
 * @param handle                由 jk_aec_create 返回的句柄。
 * @param far_end               远端参考 PCM（即将/正在播放的信号），int16 单声道，
 *                              必须与 near_end 长度一致且时间对齐。
 * @param near_end              近端麦克风原始 PCM，int16 单声道。
 * @param out                   输出：消回声后的 PCM，int16 单声道，可与 near_end 别名。
 * @param samples_per_channel   每帧每声道采样数（10ms 的整数倍，如 8kHz 下为 80）。
 * @param delay_ms              回声尾长/时延补偿（保留参数，AEC3 内部自动估计延迟，
 *                              当前实现忽略该值，仅为与旧接口对齐）。
 * @param far_volume            远端线性增益（1.0 为不变）。
 * @param near_volume           近端线性增益（1.0 为不变）。
 * @return 0 成功；负值为错误码。
 */
int jk_aec_process(JkAec *handle,
                   const int16_t *far_end,
                   const int16_t *near_end,
                   int16_t *out,
                   int samples_per_channel,
                   int delay_ms,
                   float far_volume,
                   float near_volume);

#ifdef __cplusplus
}
#endif

#endif // JK_AEC_H
