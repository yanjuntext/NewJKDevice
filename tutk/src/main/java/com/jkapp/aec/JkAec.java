package com.jkapp.aec;

/**
 * libjk_aec.so 的多实例 JNI 声明（WebRTC AEC3）。
 *
 * <p>与 {@code com.android.aec.util.WebRtcUtil} 的区别：{@code WebRtcUtil} 是全局单例，
 * 同一时刻只能有一路双向语音；本类按句柄实例化，可多路并发（每个通道一份）。
 *
 * <p>采样格式固定 16bit 有符号、单声道；采样率支持 8000 / 16000 / 48000。
 * 每次处理的帧长必须是 10ms 的整数倍（8kHz 下 160 字节）。
 *
 * <p>使用方式见 {@link AecProcessor}；一般不要直接调用本类。
 */
public final class JkAec {

    static {
        System.loadLibrary("jk_aec");
    }

    private JkAec() {
    }

    /**
     * 创建 AEC 实例。
     *
     * @param sampleRate 8000 / 16000 / 48000
     * @return 非 0 句柄为成功，0 为失败
     */
    public static native long nativeCreate(int sampleRate);

    /**
     * 处理一帧：用远端参考消除近端回声。
     *
     * @param handle     nativeCreate 返回的句柄
     * @param far        远端参考 PCM（正在/即将播放的信号），16bit 单声道
     * @param near       近端麦克风 PCM，16bit 单声道
     * @param out        输出消回声 PCM，与 near 等长
     * @param size       本帧字节数（须为 10ms 整数倍，且 <= 各数组长度）
     * @param delayMs    延迟提示（AEC3 内部自动估计，建议 60）
     * @param farVolume  远端线性增益，1.0f 为不变
     * @param nearVolume 近端线性增益，1.0f 为不变
     * @return 成功返回处理字节数（= size）；负数失败
     */
    public static native int nativeProcess(long handle,
                                           byte[] far,
                                           byte[] near,
                                           byte[] out,
                                           int size,
                                           int delayMs,
                                           float farVolume,
                                           float nearVolume);

    /** 销毁实例，传入 0 安全。 */
    public static native void nativeDestroy(long handle);
}
