package com.android.aec.util;

import java.util.Arrays;

/**
 * libjk_aec.so 的 Java 端接入示例。
 *
 * <p>两种接入方式：</p>
 * <ol>
 *   <li><b>沿用原 jar 的 {@code WebRtcUtil}</b>：只需在首次使用前注册加载钩子，
 *       让原 jar 的静态初始化改为加载 {@code libjk_aec.so}，无需改 jar。</li>
 *   <li><b>使用源码版 {@link WebRtcUtil}</b>：直接编译本目录下的源码，静态初始化
 *       已默认加载 {@code libjk_aec.so}。</li>
 * </ol>
 */
public final class JkAecUsage {

    private static final int SAMPLE_RATE = 8000;   // 8kHz
    private static final int FRAME_MS = 10;        // 10ms 一帧
    private static final int FRAME_SAMPLES = SAMPLE_RATE * FRAME_MS / 1000; // 80 采样

    private JkAecUsage() {
    }

    /**
     * 方式一：沿用手游原 jar 时的加载钩子注册。
     *
     * <p>必须在 {@code WebRtcUtil} 首次被使用（例如 {@code init}）之前调用。
     * 原 jar 的 {@code WebRtcUtil.<clinit>} 逻辑：</p>
     * <pre>
     * if (com.ingenic.a.b.d() != null) {
     *     com.ingenic.a.b.d().loadLibrary();   // 命中钩子
     * } else {
     *     System.loadLibrary("webrtc_android");
     *     System.loadLibrary("webrtc_jni");
     * }
     * </pre>
     */
    public static void installLibraryHook() {
        // Kotlin 写法：
        //   com.ingenic.a.b.a(object : com.ingenic.api.InitLibrary {
        //       override fun loadLibrary() = System.loadLibrary("jk_aec")
        //   })
        //
        // Java 写法（需 jar 在 classpath 中）：
        //   com.ingenic.a.b.a(new com.ingenic.api.InitLibrary() {
        //       @Override public void loadLibrary() { System.loadLibrary("jk_aec"); }
        //   });
        throw new UnsupportedOperationException(
            "仅作示例：请按注释在 App 启动时注册，或直接使用源码版 WebRtcUtil");
    }

    /** 方式二：直接使用源码版 {@link WebRtcUtil}。 */
    public static void runEchoCancellationExample() {
        // 1. 初始化（8kHz / 16bit / 单声道）
        int rc = WebRtcUtil.init(SAMPLE_RATE);
        if (rc != 0) {
            throw new IllegalStateException("WebRtcUtil.init failed: " + rc);
        }

        try {
            byte[] far = new byte[FRAME_SAMPLES * 2];   // 远端参考（播放信号）
            byte[] near = new byte[FRAME_SAMPLES * 2];  // 近端麦克风采集
            byte[] out = new byte[FRAME_SAMPLES * 2];   // 输出

            // 2. 每 10ms 一帧喂入
            while (hasAudio()) {
                readSpeakerFrame(far);          // 填充即将播放的帧
                readMicrophoneFrame(near);      // 填充麦克风采集帧

                int n = WebRtcUtil.bufferFarendAndProcess(
                        far, near, out, out.length,
                        0 /* delay */, 0 /* unused */,
                        1.0f /* farVolume */, 1.0f /* nearVolume */);
                if (n != out.length) {
                    // 处理失败时 JNI 已把 near 直通到 out，仍可继续使用
                    Arrays.fill(out, (byte) 0);
                }
                sendProcessedFrame(out);        // 上行发送消回声后的帧
            }
        } finally {
            // 3. 释放
            WebRtcUtil.free();
        }
    }

    // ---- 仅占位示意 ----
    private static boolean hasAudio() { return false; }
    private static void readSpeakerFrame(byte[] far) {}
    private static void readMicrophoneFrame(byte[] near) {}
    private static void sendProcessedFrame(byte[] out) {}
}
