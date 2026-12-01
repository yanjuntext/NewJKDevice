// lr_jni.cpp — JNI 桥接：com.jkapp.localrecording.LocalRecorder <-> mp4v2。
// 视频：H.264(avcC) / H.265(hvcC)，Annex-B -> AVCC/HVCC(length-prefixed)。
// 音频：AAC(MP4_MPEG4_AUDIO_TYPE + esds)。
#include <jni.h>
#include <mp4v2/mp4v2.h>

#include <cstdint>
#include <cstring>
#include <vector>

#include <android/log.h>

#define LOG_TAG "jk_local_recording"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

constexpr uint32_t kTimescale = 90000;     // 视频/影片时间标尺（1ms = 90 tick）
constexpr uint32_t kDefaultVideoDur = 4500; // 仅作轨默认时长，实际每样本显式给定

struct Recorder {
    MP4FileHandle hFile = MP4_INVALID_FILE_HANDLE;
    int videoType = 1;                     // 1=AVC(H.264), 2=HEVC(H.265), 3=MJPEG
    int width = 0;
    int height = 0;
    int sampleRate = 0;
    int channels = 0;

    MP4TrackId videoId = MP4_INVALID_TRACK_ID;
    MP4TrackId audioId = MP4_INVALID_TRACK_ID;

    std::vector<uint8_t> vps, sps, pps;
    bool haveVps = false;
    bool haveSps = false;
    bool havePps = false;

    uint64_t videoMs = 0;
    uint64_t audioMs = 0;
};

struct Nal {
    const uint8_t* data;
    size_t len;
};

Recorder* FromHandle(jlong h) { return reinterpret_cast<Recorder*>(h); }

// ---------------------------------------------------------------- NAL 解析 ----

// 解析 Annex-B（00 00 00 01 / 00 00 01）码流，返回去掉起始码后的 NAL 列表。
std::vector<Nal> ParseAnnexB(const uint8_t* p, size_t n) {
    std::vector<Nal> out;
    size_t i = 0;
    while (i < n) {
        size_t scLen = 0;
        if (i + 4 <= n && p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 0 && p[i + 3] == 1) {
            scLen = 4;
        } else if (i + 3 <= n && p[i] == 0 && p[i + 1] == 0 && p[i + 2] == 1) {
            scLen = 3;
        }
        if (scLen == 0) {
            ++i;
            continue;
        }
        size_t body = i + scLen;
        size_t end = n;
        for (size_t j = body; j + 3 <= n; ++j) {
            bool hit = (p[j] == 0 && p[j + 1] == 0 && p[j + 2] == 1);
            if (!hit && j + 4 <= n && p[j] == 0 && p[j + 1] == 0 && p[j + 2] == 0 && p[j + 3] == 1) {
                hit = true;
            }
            if (hit) {
                end = j;
                break;
            }
        }
        if (end > body) out.push_back({p + body, end - body});
        i = end;
    }
    return out;
}

int NalType(const Recorder* r, const Nal& n) {
    if (n.len == 0) return -1;
    if (r->videoType == 2) return (n.data[0] >> 1) & 0x3F; // HEVC: 6bit type
    return n.data[0] & 0x1F;                                // AVC: 5bit type
}

bool IsConfigType(const Recorder* r, int t) {
    if (r->videoType == 2) return t == 32 || t == 33 || t == 34; // VPS/SPS/PPS
    return t == 7 || t == 8;                                     // SPS/PPS
}

bool IsSyncType(const Recorder* r, int t) {
    if (r->videoType == 2) return t >= 16 && t <= 21; // HEVC IRAP
    return t == 5;                                    // AVC IDR
}

// ------------------------------------------------------------ AAC 配置 -------

int FreqIndex(int sr) {
    switch (sr) {
        case 96000: return 0;
        case 88200: return 1;
        case 64000: return 2;
        case 48000: return 3;
        case 44100: return 4;
        case 32000: return 5;
        case 24000: return 6;
        case 22050: return 7;
        case 16000: return 8;
        case 12000: return 9;
        case 11025: return 10;
        case 8000: return 11;
        case 7350: return 12;
        default: return 3; // 48000
    }
}

void BuildAsc(int sampleRate, int channels, uint8_t asc[2]) {
    int freq = FreqIndex(sampleRate);
    const int objectType = 2; // AAC-LC
    asc[0] = static_cast<uint8_t>((objectType << 3) | (freq >> 1));
    asc[1] = static_cast<uint8_t>(((freq & 1) << 7) | (channels << 3));
}

// ------------------------------------------------------------ 轨创建 ----------

void StoreConfig(Recorder* r, int t, const Nal& n) {
    std::vector<uint8_t>* dst = nullptr;
    bool* flag = nullptr;
    if (r->videoType == 2) {
        if (t == 32) { dst = &r->vps; flag = &r->haveVps; }
        else if (t == 33) { dst = &r->sps; flag = &r->haveSps; }
        else if (t == 34) { dst = &r->pps; flag = &r->havePps; }
    } else {
        if (t == 7) { dst = &r->sps; flag = &r->haveSps; }
        else if (t == 8) { dst = &r->pps; flag = &r->havePps; }
    }
    if (dst && flag && !*flag) {
        dst->assign(n.data, n.data + n.len);
        *flag = true;
    }
}

void EnsureVideoTrack(Recorder* r) {
    if (r->videoId != MP4_INVALID_TRACK_ID) return;
    if (r->width <= 0 || r->height <= 0) return;

    // MJPEG：无需 VPS/SPS/PPS，直接建 jpeg 轨。
    if (r->videoType == 3) {
        r->videoId = MP4AddJpegVideoTrack(
            r->hFile, kTimescale, kDefaultVideoDur,
            static_cast<uint16_t>(r->width), static_cast<uint16_t>(r->height));
        return;
    }

    const std::vector<uint8_t>* p = nullptr;
    if (r->videoType == 2) {
        p = r->haveVps ? &r->vps : (r->haveSps ? &r->sps : nullptr);
        if (!p || p->size() < 4) return;
        r->videoId = MP4AddH265VideoTrack(
            r->hFile, kTimescale, kDefaultVideoDur,
            static_cast<uint16_t>(r->width), static_cast<uint16_t>(r->height),
            (*p)[1], (*p)[2], (*p)[3], 3);
    } else {
        if (!r->haveSps || r->sps.size() < 4) return;
        r->videoId = MP4AddH264VideoTrack(
            r->hFile, kTimescale, kDefaultVideoDur,
            static_cast<uint16_t>(r->width), static_cast<uint16_t>(r->height),
            r->sps[1], r->sps[2], r->sps[3], 3);
    }
}

// 用已存储的 VPS/SPS/PPS 确保视频轨已创建、参数集已写入 hvcC/avcC。
// 顺序必须为 VPS -> SPS -> PPS，以匹配 mp4v2 内部的 hvcc 重建逻辑。
void EnsureTrackAndParams(Recorder* r) {
    if (r->videoId != MP4_INVALID_TRACK_ID) return;
    EnsureVideoTrack(r);
    if (r->videoId == MP4_INVALID_TRACK_ID) return;

    if (r->videoType == 2 && r->haveVps) {
        MP4AddH265VideoParameterSet(r->hFile, r->videoId, r->vps.data(),
                                    static_cast<uint16_t>(r->vps.size()));
    }
    if (r->haveSps) {
        if (r->videoType == 2) {
            MP4AddH265SequenceParameterSet(r->hFile, r->videoId, r->sps.data(),
                                           static_cast<uint16_t>(r->sps.size()));
        } else {
            MP4AddH264SequenceParameterSet(r->hFile, r->videoId, r->sps.data(),
                                           static_cast<uint16_t>(r->sps.size()));
        }
    }
    if (r->havePps) {
        if (r->videoType == 2) {
            MP4AddH265PictureParameterSet(r->hFile, r->videoId, r->pps.data(),
                                          static_cast<uint16_t>(r->pps.size()));
        } else {
            MP4AddH264PictureParameterSet(r->hFile, r->videoId, r->pps.data(),
                                          static_cast<uint16_t>(r->pps.size()));
        }
    }
}

bool VideoTrackReady(const Recorder* r) {
    if (r->videoType == 3) return r->videoId != MP4_INVALID_TRACK_ID;
    return r->videoId != MP4_INVALID_TRACK_ID && r->haveSps && r->havePps;
}

void WriteVideoSample(Recorder* r, const Nal& n, int t, int durationMs) {
    if (!VideoTrackReady(r)) return;
    // AVCC/HVCC：4 字节大端长度前缀 + NAL 体。
    std::vector<uint8_t> buf(n.len + 4);
    buf[0] = static_cast<uint8_t>((n.len >> 24) & 0xFF);
    buf[1] = static_cast<uint8_t>((n.len >> 16) & 0xFF);
    buf[2] = static_cast<uint8_t>((n.len >> 8) & 0xFF);
    buf[3] = static_cast<uint8_t>(n.len & 0xFF);
    std::memcpy(buf.data() + 4, n.data, n.len);

    MP4Duration dur = static_cast<MP4Duration>(durationMs) * kTimescale / 1000;
    MP4WriteSample(r->hFile, r->videoId, buf.data(),
                   static_cast<uint32_t>(buf.size()), dur, 0, IsSyncType(r, t));
}

void EnsureAudioTrack(Recorder* r) {
    if (r->audioId != MP4_INVALID_TRACK_ID) return;
    if (r->sampleRate <= 0 || r->channels <= 0) return;

    r->audioId = MP4AddAudioTrack(r->hFile, static_cast<uint32_t>(r->sampleRate),
                                  MP4_INVALID_DURATION, MP4_MPEG4_AUDIO_TYPE);
    if (r->audioId == MP4_INVALID_TRACK_ID) return;

    MP4SetTrackIntegerProperty(r->hFile, r->audioId,
                               "mdia.minf.stbl.stsd.mp4a.timeScale", r->sampleRate);
    MP4SetTrackIntegerProperty(r->hFile, r->audioId,
                               "mdia.minf.stbl.stsd.mp4a.channels", r->channels);
    MP4SetTrackIntegerProperty(r->hFile, r->audioId,
                               "mdia.minf.stbl.stsd.mp4a.sampleSize", 16);

    uint8_t asc[2];
    BuildAsc(r->sampleRate, r->channels, asc);
    MP4SetTrackESConfiguration(r->hFile, r->audioId, asc, sizeof(asc));
}

void WriteVideoInternal(Recorder* r, const uint8_t* data, size_t size, int durationMs) {
    if (!r || !data || size == 0) return;

    // MJPEG：每个 sample 就是一张完整 JPEG（SOI ... EOI），直接写入。
    if (r->videoType == 3) {
        EnsureVideoTrack(r);
        if (r->videoId == MP4_INVALID_TRACK_ID) return;
        MP4Duration dur = static_cast<MP4Duration>(durationMs) * kTimescale / 1000;
        MP4WriteSample(r->hFile, r->videoId, data, static_cast<uint32_t>(size),
                       dur, 0, true);
        r->videoMs += static_cast<uint64_t>(durationMs);
        return;
    }

    std::vector<Nal> nals = ParseAnnexB(data, size);

    // 1) 先收集本帧内的配置 NAL（VPS/SPS/PPS）。
    for (const Nal& n : nals) {
        int t = NalType(r, n);
        if (t >= 0 && IsConfigType(r, t)) StoreConfig(r, t, n);
    }
    // 2) 用已存储的配置确保建轨并写入参数集（兼容仅 SetVideoParser 提供配置的场景）。
    EnsureTrackAndParams(r);
    // 3) 写入非配置 NAL（IDR/P 帧等）。
    for (const Nal& n : nals) {
        int t = NalType(r, n);
        if (t < 0 || IsConfigType(r, t)) continue;
        WriteVideoSample(r, n, t, durationMs);
    }

    r->videoMs += static_cast<uint64_t>(durationMs);
}

void WriteAudioInternal(Recorder* r, const uint8_t* data, size_t size, int durationMs) {
    if (!r || !data || size == 0) return;
    EnsureAudioTrack(r);
    if (r->audioId == MP4_INVALID_TRACK_ID) return;

    MP4Duration dur = static_cast<MP4Duration>(durationMs) * r->sampleRate / 1000;
    MP4WriteSample(r->hFile, r->audioId, data, static_cast<uint32_t>(size),
                   dur, 0, true);
    r->audioMs += static_cast<uint64_t>(durationMs);
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeOpen(
        JNIEnv* env, jobject /*thiz*/, jstring path, jint videoType) {
    if (path == nullptr) return 0;
    const char* c = env->GetStringUTFChars(path, nullptr);
    if (c == nullptr) return 0;

    Recorder* r = new Recorder();
    r->videoType = (videoType == 2) ? 2 : ((videoType == 3) ? 3 : 1);
    try {
        r->hFile = MP4Create(c, 0);
        if (r->hFile != MP4_INVALID_FILE_HANDLE) {
            MP4SetTimeScale(r->hFile, kTimescale);
        }
    } catch (...) {
        LOGE("MP4Create failed");
    }
    env->ReleaseStringUTFChars(path, c);

    if (r->hFile == MP4_INVALID_FILE_HANDLE) {
        delete r;
        return 0;
    }
    return reinterpret_cast<jlong>(r);
}

JNIEXPORT void JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeClose(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    Recorder* r = FromHandle(handle);
    if (!r) return;
    try {
        if (r->hFile != MP4_INVALID_FILE_HANDLE) {
            MP4Close(r->hFile, 0);
        }
    } catch (...) {
        LOGE("MP4Close failed");
    }
    delete r;
}

JNIEXPORT jboolean JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeSetVideoTrack(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jint width, jint height) {
    Recorder* r = FromHandle(handle);
    if (!r || width <= 0 || height <= 0) return JNI_FALSE;
    r->width = width;
    r->height = height;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeSetAudioTrack(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jint sampleRate, jint channels) {
    Recorder* r = FromHandle(handle);
    if (!r || sampleRate <= 0 || channels <= 0) return JNI_FALSE;
    r->sampleRate = sampleRate;
    r->channels = channels;
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeSetVideoParser(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jbyteArray data, jint size) {
    Recorder* r = FromHandle(handle);
    if (!r || data == nullptr || size <= 0) return JNI_FALSE;
    jbyte* p = env->GetByteArrayElements(data, nullptr);
    if (!p) return JNI_FALSE;

    std::vector<Nal> nals = ParseAnnexB(reinterpret_cast<const uint8_t*>(p),
                                        static_cast<size_t>(size));
    for (const Nal& n : nals) {
        int t = NalType(r, n);
        if (t < 0) continue;
        if (IsConfigType(r, t)) {
            StoreConfig(r, t, n);
        }
    }
    env->ReleaseByteArrayElements(data, p, JNI_ABORT);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeWriteVideo(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jbyteArray data, jint size, jint durMs) {
    Recorder* r = FromHandle(handle);
    if (!r || data == nullptr || size <= 0) return;
    jbyte* p = env->GetByteArrayElements(data, nullptr);
    if (!p) return;
    try {
        WriteVideoInternal(r, reinterpret_cast<const uint8_t*>(p),
                           static_cast<size_t>(size), static_cast<int>(durMs));
    } catch (...) {
        LOGE("WriteVideo exception");
    }
    env->ReleaseByteArrayElements(data, p, JNI_ABORT);
}

JNIEXPORT void JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeWriteAudio(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jbyteArray data, jint size, jint durMs) {
    Recorder* r = FromHandle(handle);
    if (!r || data == nullptr || size <= 0) return;
    jbyte* p = env->GetByteArrayElements(data, nullptr);
    if (!p) return;
    try {
        WriteAudioInternal(r, reinterpret_cast<const uint8_t*>(p),
                           static_cast<size_t>(size), static_cast<int>(durMs));
    } catch (...) {
        LOGE("WriteAudio exception");
    }
    env->ReleaseByteArrayElements(data, p, JNI_ABORT);
}

JNIEXPORT jlong JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeGetVideoTimestamp(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    Recorder* r = FromHandle(handle);
    return r ? static_cast<jlong>(r->videoMs) : 0;
}

JNIEXPORT jlong JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeGetAudioTimestamp(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    Recorder* r = FromHandle(handle);
    return r ? static_cast<jlong>(r->audioMs) : 0;
}

JNIEXPORT jint JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeGetVideoDuration(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    Recorder* r = FromHandle(handle);
    return r ? static_cast<jint>(r->videoMs) : 0;
}

} // extern "C"
