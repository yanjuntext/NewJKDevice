// jk_aec_instance_jni.cpp — 多实例 JNI 桥
//
// 与 jk_aec_jni.cpp（WebRtcUtil 全局单例契约）并存，提供 per-instance 句柄，
// 用于多路双向语音并发（每个通道一个 AEC 实例，互不影响）。
//
// 对应 Java 声明：com.jkapp.aec.JkAec
//   public static native long nativeCreate(int sampleRate);
//   public static native int  nativeProcess(long handle, byte[] far, byte[] near,
//                                           byte[] out, int size, int delayMs,
//                                           float farVolume, float nearVolume);
//   public static native void nativeDestroy(long handle);
//
// 说明：
//  - 句柄由调用方独占，本层不加锁；同一个句柄请勿多线程并发调用。
//  - out 可与 near 内容重叠（Java 侧会自行拷贝回写），本层只读 near、只写 out。
#include <jni.h>

#include <cstring>
#include <vector>

#include "jk_aec.h"

namespace {

// 复用线程局部缓冲，避免每次 JNI 调用都分配（单帧通常 320~1280 字节）
std::vector<int16_t> &ScratchFar() {
    static thread_local std::vector<int16_t> v;
    return v;
}

std::vector<int16_t> &ScratchNear() {
    static thread_local std::vector<int16_t> v;
    return v;
}

std::vector<int16_t> &ScratchOut() {
    static thread_local std::vector<int16_t> v;
    return v;
}

bool CheckArray(JNIEnv *env, jbyteArray arr, jint size) {
    return arr != nullptr && env->GetArrayLength(arr) >= size;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_jkapp_aec_JkAec_nativeCreate(JNIEnv *, jclass, jint sampleRate) {
    JkAec *handle = jk_aec_create(static_cast<int>(sampleRate));
    return reinterpret_cast<jlong>(handle);
}

JNIEXPORT void JNICALL
Java_com_jkapp_aec_JkAec_nativeDestroy(JNIEnv *, jclass, jlong handle) {
    jk_aec_destroy(reinterpret_cast<JkAec *>(handle));
}

JNIEXPORT jint JNICALL
Java_com_jkapp_aec_JkAec_nativeProcess(JNIEnv *env,
                                       jclass,
                                       jlong handle,
                                       jbyteArray far,
                                       jbyteArray near,
                                       jbyteArray out,
                                       jint size,
                                       jint delayMs,
                                       jfloat farVolume,
                                       jfloat nearVolume) {
    JkAec *h = reinterpret_cast<JkAec *>(handle);
    if (h == nullptr) {
        return -10;
    }
    if (size <= 0 || (size & 1) != 0) {
        return -11;
    }
    if (!CheckArray(env, far, size) || !CheckArray(env, near, size) ||
        !CheckArray(env, out, size)) {
        return -12;
    }

    const int samples = size / 2;
    std::vector<int16_t> &far_buf = ScratchFar();
    std::vector<int16_t> &near_buf = ScratchNear();
    std::vector<int16_t> &out_buf = ScratchOut();
    far_buf.resize(static_cast<size_t>(samples));
    near_buf.resize(static_cast<size_t>(samples));
    out_buf.resize(static_cast<size_t>(samples));

    env->GetByteArrayRegion(far, 0, size, reinterpret_cast<jbyte *>(far_buf.data()));
    env->GetByteArrayRegion(near, 0, size, reinterpret_cast<jbyte *>(near_buf.data()));

    const int rc = jk_aec_process(h, far_buf.data(), near_buf.data(), out_buf.data(),
                                  samples, static_cast<int>(delayMs),
                                  static_cast<float>(farVolume),
                                  static_cast<float>(nearVolume));
    if (rc != 0) {
        return rc;
    }

    env->SetByteArrayRegion(out, 0, size,
                            reinterpret_cast<const jbyte *>(out_buf.data()));
    return size;
}

} // extern "C"
