// mc_jni.cpp — JNI 桥
//
// 导出新 API（包名 com.jkapp.mediaconvert）的 native 方法：
//   AudioEncoder.create / encode / release
//   AudioDecoder.create / decode / release
#include <jni.h>
#include <mutex>
#include <vector>

#include "mc_codec.h"

using jkmc::AudioCodec;
using jkmc::AudioConfig;
using jkmc::IAudioCodec;
using jkmc::CreateAudioCodec;

namespace {

std::mutex g_mutex;

jfieldID GetNativeHandleField(JNIEnv* env, jobject thiz) {
    jclass cls = env->GetObjectClass(thiz);
    return env->GetFieldID(cls, "nativeHandle", "J");
}

jlong GetHandle(JNIEnv* env, jobject thiz) {
    jfieldID fid = GetNativeHandleField(env, thiz);
    return env->GetLongField(thiz, fid);
}

void SetHandle(JNIEnv* env, jobject thiz, jlong handle) {
    jfieldID fid = GetNativeHandleField(env, thiz);
    env->SetLongField(thiz, fid, handle);
}

IAudioCodec* AsCodec(jlong handle) {
    return reinterpret_cast<IAudioCodec*>(handle);
}

// 读取 byte[] 到 vector
bool ReadBytes(JNIEnv* env, jbyteArray arr, jint size, std::vector<uint8_t>& dst) {
    if (arr == nullptr || size <= 0) return false;
    const jsize len = env->GetArrayLength(arr);
    if (len < size) return false;
    dst.resize(static_cast<size_t>(size));
    env->GetByteArrayRegion(arr, 0, size, reinterpret_cast<jbyte*>(dst.data()));
    return true;
}

// 通用 create
jboolean CommonCreate(JNIEnv* env, jobject thiz, jint codec, jint sampleRate,
                      jint sampleFmt, jint channelFmt) {
    std::lock_guard<std::mutex> lock(g_mutex);
    jlong old = GetHandle(env, thiz);
    if (old != 0) {
        delete AsCodec(old);
        SetHandle(env, thiz, 0);
    }
    AudioConfig cfg(sampleRate, sampleFmt, channelFmt);
    std::unique_ptr<IAudioCodec> c = CreateAudioCodec(static_cast<AudioCodec>(codec), cfg);
    if (!c) return JNI_FALSE;
    SetHandle(env, thiz, reinterpret_cast<jlong>(c.release()));
    return JNI_TRUE;
}

void CommonRelease(JNIEnv* env, jobject thiz) {
    std::lock_guard<std::mutex> lock(g_mutex);
    jlong handle = GetHandle(env, thiz);
    if (handle != 0) {
        delete AsCodec(handle);
        SetHandle(env, thiz, 0);
    }
}

} // namespace

extern "C" {

// ============================ AudioEncoder ============================

JNIEXPORT jboolean JNICALL
Java_com_jkapp_mediaconvert_AudioEncoder_create(JNIEnv* env, jobject thiz,
                                                jint codec, jint sampleRate,
                                                jint sampleFmt, jint channelFmt) {
    return CommonCreate(env, thiz, codec, sampleRate, sampleFmt, channelFmt);
}

JNIEXPORT jint JNICALL
Java_com_jkapp_mediaconvert_AudioEncoder_encode(JNIEnv* env, jobject thiz,
                                                jbyteArray input, jint inputSize,
                                                jbyteArray output) {
    std::lock_guard<std::mutex> lock(g_mutex);
    IAudioCodec* codec = AsCodec(GetHandle(env, thiz));
    if (codec == nullptr) return -1;

    std::vector<uint8_t> in;
    if (!ReadBytes(env, input, inputSize, in)) return -1;

    const jsize outCap = env->GetArrayLength(output);
    std::vector<uint8_t> out(static_cast<size_t>(outCap));

    const int n = codec->encode(in.data(), inputSize, out.data(), static_cast<int>(outCap));
    if (n <= 0) return n;

    env->SetByteArrayRegion(output, 0, n, reinterpret_cast<jbyte*>(out.data()));
    return n;
}

JNIEXPORT void JNICALL
Java_com_jkapp_mediaconvert_AudioEncoder_release(JNIEnv* env, jobject thiz) {
    CommonRelease(env, thiz);
}

// ============================ AudioDecoder ============================

JNIEXPORT jboolean JNICALL
Java_com_jkapp_mediaconvert_AudioDecoder_create(JNIEnv* env, jobject thiz,
                                                jint codec, jint sampleRate,
                                                jint sampleFmt, jint channelFmt) {
    return CommonCreate(env, thiz, codec, sampleRate, sampleFmt, channelFmt);
}

JNIEXPORT jint JNICALL
Java_com_jkapp_mediaconvert_AudioDecoder_decode(JNIEnv* env, jobject thiz,
                                                jbyteArray input, jint inputSize,
                                                jbyteArray output) {
    std::lock_guard<std::mutex> lock(g_mutex);
    IAudioCodec* codec = AsCodec(GetHandle(env, thiz));
    if (codec == nullptr) return -1;

    std::vector<uint8_t> in;
    if (!ReadBytes(env, input, inputSize, in)) return -1;

    const jsize outCap = env->GetArrayLength(output);
    std::vector<uint8_t> out(static_cast<size_t>(outCap));

    const int n = codec->decode(in.data(), inputSize, out.data(), static_cast<int>(outCap));
    if (n <= 0) return n;

    env->SetByteArrayRegion(output, 0, n, reinterpret_cast<jbyte*>(out.data()));
    return n;
}

JNIEXPORT void JNICALL
Java_com_jkapp_mediaconvert_AudioDecoder_release(JNIEnv* env, jobject thiz) {
    CommonRelease(env, thiz);
}

} // extern "C"
