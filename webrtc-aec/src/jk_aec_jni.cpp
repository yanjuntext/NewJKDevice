// jk_aec_jni.cpp — JNI 桥
//
// 导出与旧 com.android.aec.util.WebRtcUtil 完全一致的三个 JNI 符号，
// 使得可直接替换原 libwebrtc_jni.so / libwebrtc_android.so（配合 jar 内预留的
// InitLibrary 钩子，加载本库即可，Java 侧 WebRtcUtil 无需改动）。
//
// 对应 Java 声明（com.android.aec.util.WebRtcUtil）：
//   public static native int  init(long);                       // (J)I
//   public static native void free();                           // ()V
//   public static native int  bufferFarendAndProcess(           // ([B[B[BIIIFF)I
//       byte[] far, byte[] near, byte[] out,
//       int size, int delay, int unused, float farVolume, float nearVolume);
#include <jni.h>
#include <cstring>
#include <mutex>

#include "jk_aec.h"

namespace {

// WebRtcUtil 是全局单例，同一时刻仅一路有效（与原实现保持一致）。
std::mutex g_mutex;
JkAec *g_aec = nullptr;

// byte[] -> int16_t[]，返回采样数
int CopyBytesToInt16(JNIEnv *env, jbyteArray arr, jint size, int16_t *dst) {
    if (arr == nullptr || dst == nullptr) {
        return -1;
    }
    const jsize len = env->GetArrayLength(arr);
    if (len < size) {
        return -2;
    }
    // 复用外部缓冲，避免每次 JNI 调用都分配
    jbyte buf[4096];
    jsize copied = 0;
    const jsize need = size;
    while (copied < need) {
        const jsize chunk = (need - copied) < (jsize)sizeof(buf) ? (need - copied)
                                                                  : (jsize)sizeof(buf);
        env->GetByteArrayRegion(arr, copied, chunk, buf);
        std::memcpy(reinterpret_cast<jbyte *>(dst) + copied, buf, (size_t)chunk);
        copied += chunk;
    }
    return size / 2;
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_android_aec_util_WebRtcUtil_init(JNIEnv *, jclass, jlong sampleRate) {
    std::lock_guard<std::mutex> lock(g_mutex);
    jk_aec_destroy(g_aec);
    g_aec = jk_aec_create(static_cast<int>(sampleRate));
    return g_aec != nullptr ? 0 : -1;
}

JNIEXPORT void JNICALL
Java_com_android_aec_util_WebRtcUtil_free(JNIEnv *, jclass) {
    std::lock_guard<std::mutex> lock(g_mutex);
    jk_aec_destroy(g_aec);
    g_aec = nullptr;
}

JNIEXPORT jint JNICALL
Java_com_android_aec_util_WebRtcUtil_bufferFarendAndProcess(JNIEnv *env,
                                                            jclass,
                                                            jbyteArray far,
                                                            jbyteArray near,
                                                            jbyteArray out,
                                                            jint size,
                                                            jint delay,
                                                            jint unused,
                                                            jfloat farVolume,
                                                            jfloat nearVolume) {
    (void)unused;

    if (size <= 0 || size % 2 != 0) {
        return -1;
    }
    const int samples = size / 2;

    // 16bit 采样最多 4096 字节（800 字节帧足够），栈上缓冲避免频繁分配
    int16_t far_buf[2048];
    int16_t near_buf[2048];
    int16_t out_buf[2048];
    if (samples > (int)(sizeof(far_buf) / sizeof(far_buf[0]))) {
        return -2; // 帧过大，超出支持范围
    }

    if (CopyBytesToInt16(env, far, size, far_buf) < 0) {
        return -3;
    }
    if (CopyBytesToInt16(env, near, size, near_buf) < 0) {
        return -4;
    }

    int rc;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        rc = jk_aec_process(g_aec, far_buf, near_buf, out_buf, samples, (int)delay,
                            (float)farVolume, (float)nearVolume);
    }
    if (rc != 0) {
        // 处理失败时直通近端，保证上行不中断
        std::memcpy(out_buf, near_buf, (size_t)size);
    }

    env->SetByteArrayRegion(out, 0, size, reinterpret_cast<jbyte *>(out_buf));
    return size;
}

} // extern "C"
