package com.tutk.webtrc;

import android.util.Log;

import com.ingenic.api.InitLibrary;

/**
 * libjk_aec.so 加载钩子。
 *
 * <p>背景：{@code ingenic_aec_v2.1.5.jar} 内 {@code com.android.aec.util.WebRtcUtil}
 * 的静态初始化逻辑为：</p>
 * <pre>
 * if (com.ingenic.a.b.d() != null) {
 *     com.ingenic.a.b.d().loadLibrary();   // 命中钩子
 * } else {
 *     System.loadLibrary("webrtc_android");
 *     System.loadLibrary("webrtc_jni");
 * }
 * </pre>
 * 通过 {@code com.ingenic.a.b.a(InitLibrary)} 注册钩子后，WebRtcUtil 首次加载时
 * 将改为加载 {@code libjk_aec.so}，从而完成对旧 {@code libwebrtc_android.so} /
 * {@code libwebrtc_jni.so} 的替换。旧的 .so 仍保留在 jniLibs 中，作为回退。
 */
public final class JkAecLoader {

    private static volatile boolean sInstalled = false;

    private JkAecLoader() {
    }

    /**
     * 注册加载钩子。必须在 {@code WebRtcUtil} 类首次加载（首次调用 init 等）之前执行。
     * 重复调用安全。
     */
    public static void install() {
        if (sInstalled) {
            return;
        }
        synchronized (JkAecLoader.class) {
            if (sInstalled) {
                return;
            }
            com.ingenic.a.b.a(new InitLibrary() {
                @Override
                public void loadLibrary() {
                    try {
                        // 优先加载新的 AEC 实现
                        System.loadLibrary("jk_aec");
                        Log.d("JkAecLoader", "loadLibrary: jk_aec");
                    } catch (UnsatisfiedLinkError e) {
                        // 回退到旧的实现（旧 .so 保留在 jniLibs 中）
//                        System.loadLibrary("webrtc_android");
//                        System.loadLibrary("webrtc_jni");
//                        Log.d("JkAecLoader", "loadLibrary: webrtc_android");
                    }
                }
            });
            sInstalled = true;
        }
    }
}
