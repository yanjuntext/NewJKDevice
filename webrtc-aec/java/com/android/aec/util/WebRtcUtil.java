package com.android.aec.util;

/**
 * WebRtcUtil —— libjk_aec.so 的 Java 侧声明。
 *
 * <p>与 {@code ingenic_aec_v2.1.5.jar} 内 {@code com.android.aec.util.WebRtcUtil}
 * 的 JNI 符号一一对应，可作为源码版本直接替换（drop-in），也可仅作参考。
 *
 * <p>采样格式固定为 16bit 有符号、单声道；采样率支持 8000 / 16000 / 48000，
 * 推荐与原实现一致使用 8000。音频按 10ms 整数倍分帧喂入。
 */
public class WebRtcUtil {

    private WebRtcUtil() {
    }

    static {
        // 与原 jar 保持兼容：若上层通过 com.ingenic.a.b.a(InitLibrary) 注册了加载钩子，
        // 则由钩子决定加载哪个库；否则默认加载 libjk_aec.so。
        try {
            // 方式一（推荐）：直接加载 libjk_aec.so
            System.loadLibrary("jk_aec");
        } catch (Throwable t) {
            // 方式二：兼容原 jar 的加载路径（libwebrtc_android + libwebrtc_jni）
            System.loadLibrary("webrtc_android");
            System.loadLibrary("webrtc_jni");
        }
    }

    /**
     * 创建 AEC 实例。
     *
     * @param sampleRate 采样率，支持 8000 / 16000 / 48000（推荐 8000）。
     * @return 0 成功；负数失败。
     */
    public static native int init(long sampleRate);

    /**
     * 销毁 AEC 实例。
     */
    public static native void free();

    /**
     * 处理一帧音频：用远端（播放）参考信号消除近端（麦克风）采集信号中的回声。
     *
     * @param far       远端参考 PCM（即将/正在播放的信号），16bit 单声道。
     * @param near      近端麦克风原始 PCM，16bit 单声道。
     * @param out       输出：消回声后的 PCM，16bit 单声道。与 near 等长。
     * @param size      本帧字节数（= 采样数 * 2）。
     * @param delay     流时延（毫秒），AEC3 内部自动估计延迟，通常传 0 即可。
     * @param unused    保留参数，传 0。
     * @param farVolume 远端线性增益（1.0f 为不变）。
     * @param nearVolume 近端线性增益（1.0f 为不变）。
     * @return 成功返回处理后的字节数（等于 size）；负数失败。
     */
    public static native int bufferFarendAndProcess(byte[] far,
                                                    byte[] near,
                                                    byte[] out,
                                                    int size,
                                                    int delay,
                                                    int unused,
                                                    float farVolume,
                                                    float nearVolume);
}
