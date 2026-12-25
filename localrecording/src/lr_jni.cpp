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
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

namespace {

constexpr uint32_t kTimescale = 90000;     // 视频/影片时间标尺（1ms = 90 tick）
constexpr uint32_t kDefaultVideoDur = 4500; // 仅作轨默认时长，实际每样本显式给定
// 等待关键帧的告警阈值。超过后只记录告警日志、仍然丢弃非关键帧：
// 切换后的非关键帧参考链已断（缺少被丢弃的参考帧），写入文件必然花屏。
constexpr uint64_t kMaxWaitKeyFrameMs = 2000;

struct Recorder {
    MP4FileHandle hFile = MP4_INVALID_FILE_HANDLE;
    int videoType = 1;                     // 1=AVC(H.264), 2=HEVC(H.265), 3=MJPEG
    int width = 0;
    int height = 0;
    int sampleRate = 0;
    int channels = 0;

    MP4TrackId videoId = MP4_INVALID_TRACK_ID;
    MP4TrackId audioId = MP4_INVALID_TRACK_ID;

    // 建轨时写入 avcC/hvcC 的初始参数集（仅首次有效，不随后续码流变化）
    std::vector<uint8_t> vps, sps, pps;
    bool haveVps = false;
    bool haveSps = false;
    bool havePps = false;

    // 当前码流生效的参数集。设备切换分辨率/码率（即使宽高不变）时可能重发
    // 新的 SPS/PPS，若录像仍只使用 avcC/hvcC 中的初始参数集，后续帧会用
    // 旧参数集解码，表现为“无语法错误但画面严重花屏/失真”。
    std::vector<uint8_t> curVps, curSps, curPps;
    bool curHaveVps = false;
    bool curHaveSps = false;
    bool curHavePps = false;
    // 当前生效参数集是否已偏离 avcC/hvcC 中的初始参数集
    bool configChanged = false;
    // 有新参数集尚未写入样本，需要在下一个含图像的访问单元前带内发送
    bool pendingConfig = false;
    // 清晰度切换或参数集变化后，丢弃非关键帧直到下一个同步帧（IDR/IRAP）。
    // 设备切换瞬间的若干帧可能依赖旧编码器状态/旧参考帧，写入文件会表现为
    // 短暂的部分花屏、一闪而过。
    bool waitingKeyFrame = false;
    uint64_t waitKeyFrameMs = 0;
    bool waitKeyFrameWarned = false;
    // 仅含参数集、无图像数据的帧所累积的时长，并入下一个视频样本
    uint64_t pendingVideoMs = 0;

    // 录像基准尺寸：以首个成功解析的 SPS 宽高为准（解析失败时回退 SetVideoTrack 传入值）。
    // 之后 SPS 宽高与基准不一致即视为分辨率变化。
    int baseWidth = 0;
    int baseHeight = 0;
    // SPS 分辨率变化时是否自动停止录像（由 Java 传入，默认开启）
    bool autoStopOnResolutionChange = true;
    // 已检测到分辨率变化、需要 Java 侧停止录像；置位后丢弃后续所有视频帧
    bool needStop = false;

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

// 是否为携带图像数据的 VCL NAL（AVC 1~5，HEVC 0~31）。
// SEI/AUD/Filler 等非 VCL NAL 不能单独构成一个图像 sample，否则播放器解出黑帧/花帧。
bool IsVclType(const Recorder* r, int t) {
    if (r->videoType == 2) return t >= 0 && t < 32;
    return t >= 1 && t <= 5;
}

// ---------------------------------------------------------- SPS 尺寸解析 -----
// 从 SPS 解析出图像宽高（已做裁剪校正）。用于在写入前判断分辨率是否变化，
// 不依赖解码器输出的宽高，避免切换分辨率时把新尺寸关键帧写进旧尺寸轨道。

// 去掉防竞争字节（00 00 03 -> 00 00）
std::vector<uint8_t> UnescapeRbsp(const uint8_t* d, size_t n) {
    std::vector<uint8_t> out;
    out.reserve(n);
    for (size_t i = 0; i < n; ++i) {
        if (i + 2 < n && d[i] == 0 && d[i + 1] == 0 && d[i + 2] == 3) {
            out.push_back(0);
            out.push_back(0);
            i += 2;
        } else {
            out.push_back(d[i]);
        }
    }
    return out;
}

class BitReader {
public:
    explicit BitReader(const std::vector<uint8_t>& d) : d_(d) {}
    bool ok() const { return ok_; }

    uint32_t u(int bits) {
        uint32_t v = 0;
        for (int i = 0; i < bits; ++i) {
            if (bitPos_ >= d_.size() * 8) { ok_ = false; return 0; }
            v = (v << 1) | ((d_[bitPos_ >> 3] >> (7 - (bitPos_ & 7))) & 1);
            ++bitPos_;
        }
        return v;
    }
    void skip(int bits) {
        if (bitPos_ + static_cast<size_t>(bits) > d_.size() * 8) {
            ok_ = false;
            return;
        }
        bitPos_ += static_cast<size_t>(bits);
    }
    uint32_t ue() {
        int zeros = 0;
        for (;;) {
            if (bitPos_ >= d_.size() * 8) { ok_ = false; return 0; }
            uint32_t b = u(1);
            if (!ok_) return 0;
            if (b) break;
            if (++zeros > 31) { ok_ = false; return 0; }
        }
        if (zeros == 0) return 0;
        uint32_t rest = u(zeros);
        if (!ok_) return 0;
        return ((1u << zeros) - 1) + rest;
    }
    int32_t se() {
        uint32_t k = ue();
        if (!ok_) return 0;
        if (k & 1) return static_cast<int32_t>((k + 1) >> 1);
        return -static_cast<int32_t>(k >> 1);
    }

private:
    const std::vector<uint8_t>& d_;
    size_t bitPos_ = 0;
    bool ok_ = true;
};

// AVC SPS（NAL type 7）：按 ITU-T H.264 7.3.2.1.1 解析
bool ParseAvcSpsSize(const uint8_t* data, size_t len, int* outW, int* outH) {
    if (!data || len < 4) return false;
    std::vector<uint8_t> rbsp = UnescapeRbsp(data, len);
    BitReader b(rbsp);
    b.u(8); // NAL header
    uint32_t profileIdc = b.u(8);
    b.u(8); // constraint flags
    b.u(8); // level_idc
    b.ue(); // seq_parameter_set_id

    uint32_t chromaFormatIdc = 1;
    bool separateColourPlane = false;
    if (profileIdc == 100 || profileIdc == 110 || profileIdc == 122 ||
        profileIdc == 244 || profileIdc == 44 || profileIdc == 83 ||
        profileIdc == 86 || profileIdc == 118 || profileIdc == 128 ||
        profileIdc == 138 || profileIdc == 139 || profileIdc == 134 ||
        profileIdc == 135) {
        chromaFormatIdc = b.ue();
        if (chromaFormatIdc == 3) separateColourPlane = b.u(1) != 0;
        b.ue(); // bit_depth_luma_minus8
        b.ue(); // bit_depth_chroma_minus8
        b.u(1); // qpprime_y_zero_transform_bypass_flag
        if (b.u(1)) { // seq_scaling_matrix_present_flag
            int count = (chromaFormatIdc != 3) ? 8 : 12;
            for (int i = 0; i < count && b.ok(); ++i) {
                if (!b.u(1)) continue;
                int size = (i < 6) ? 16 : 64;
                int nextScale = 8;
                for (int j = 0; j < size && b.ok(); ++j) {
                    int32_t delta = b.se();
                    if (nextScale != 0) nextScale = (nextScale + delta + 256) % 256;
                }
            }
        }
    }
    if (!b.ok()) return false;

    b.ue(); // log2_max_frame_num_minus4
    uint32_t pocType = b.ue();
    if (pocType == 0) {
        b.ue(); // log2_max_pic_order_cnt_lsb_minus4
    } else if (pocType == 1) {
        b.u(1); // delta_pic_order_always_zero_flag
        b.se(); // offset_for_non_ref_pic
        b.se(); // offset_for_top_to_bottom_field
        uint32_t cycle = b.ue();
        if (cycle > 256) return false;
        for (uint32_t i = 0; i < cycle && b.ok(); ++i) b.se();
    }
    if (!b.ok()) return false;

    b.ue(); // max_num_ref_frames
    b.u(1); // gaps_in_frame_num_value_allowed_flag
    uint32_t widthMbs = b.ue() + 1;
    uint32_t heightMapUnits = b.ue() + 1;
    uint32_t frameMbsOnly = b.u(1);
    if (!frameMbsOnly) b.u(1); // mb_adaptive_frame_field_flag
    b.u(1); // direct_8x8_inference_flag
    uint32_t cropLeft = 0, cropRight = 0, cropTop = 0, cropBottom = 0;
    if (b.u(1)) { // frame_cropping_flag
        cropLeft = b.ue();
        cropRight = b.ue();
        cropTop = b.ue();
        cropBottom = b.ue();
    }
    if (!b.ok()) return false;

    int subWidthC = 1, subHeightC = 1;
    if (!separateColourPlane) {
        if (chromaFormatIdc == 1) { subWidthC = 2; subHeightC = 2; }
        else if (chromaFormatIdc == 2) { subWidthC = 2; subHeightC = 1; }
    }
    int cropUnitX = (chromaFormatIdc == 0 || separateColourPlane) ? 1 : subWidthC;
    int cropUnitY = (chromaFormatIdc == 0 || separateColourPlane)
                        ? static_cast<int>(2 - frameMbsOnly)
                        : subHeightC * static_cast<int>(2 - frameMbsOnly);

    int64_t w = static_cast<int64_t>(widthMbs) * 16 -
                static_cast<int64_t>(cropLeft + cropRight) * cropUnitX;
    int64_t h = static_cast<int64_t>(2 - frameMbsOnly) * heightMapUnits * 16 -
                static_cast<int64_t>(cropTop + cropBottom) * cropUnitY;
    if (w <= 0 || h <= 0) return false;
    *outW = static_cast<int>(w);
    *outH = static_cast<int>(h);
    return true;
}

// HEVC SPS（NAL type 33）：按 ITU-T H.265 7.3.2.2.1 解析
bool ParseHevcSpsSize(const uint8_t* data, size_t len, int* outW, int* outH) {
    if (!data || len < 4) return false;
    std::vector<uint8_t> rbsp = UnescapeRbsp(data, len);
    BitReader b(rbsp);
    b.u(16); // NAL header（2 字节）
    b.u(4);  // sps_video_parameter_set_id
    uint32_t maxSubLayersMinus1 = b.u(3);
    b.u(1);  // sps_temporal_id_nesting_flag

    // profile_tier_level(1, maxSubLayersMinus1)
    b.skip(2 + 1 + 5); // profile_space, tier_flag, profile_idc
    b.skip(32);        // general_profile_compatibility_flag[32]
    b.skip(48);        // 4 source/constraint 标志 + 43 bits 约束 + 1 inbld
    b.skip(8);         // general_level_idc
    if (maxSubLayersMinus1 > 0) {
        if (maxSubLayersMinus1 > 7) return false;
        uint8_t profilePresent[8] = {0};
        uint8_t levelPresent[8] = {0};
        for (uint32_t i = 0; i < maxSubLayersMinus1; ++i) {
            profilePresent[i] = static_cast<uint8_t>(b.u(1));
            levelPresent[i] = static_cast<uint8_t>(b.u(1));
        }
        for (uint32_t i = maxSubLayersMinus1; i < 8; ++i) b.u(2); // reserved_zero_2bits
        for (uint32_t i = 0; i < maxSubLayersMinus1 && b.ok(); ++i) {
            if (profilePresent[i]) b.skip(2 + 1 + 5 + 32 + 48);
            if (levelPresent[i]) b.skip(8);
        }
    }
    if (!b.ok()) return false;

    b.ue(); // sps_seq_parameter_set_id
    uint32_t chromaFormatIdc = b.ue();
    bool separateColourPlane = false;
    if (chromaFormatIdc == 3) separateColourPlane = b.u(1) != 0;
    uint32_t picWidth = b.ue();
    uint32_t picHeight = b.ue();
    uint32_t confLeft = 0, confRight = 0, confTop = 0, confBottom = 0;
    if (b.u(1)) { // conformance_window_flag
        confLeft = b.ue();
        confRight = b.ue();
        confTop = b.ue();
        confBottom = b.ue();
    }
    if (!b.ok()) return false;

    int subWidthC = 1, subHeightC = 1;
    if (!separateColourPlane) {
        if (chromaFormatIdc == 1) { subWidthC = 2; subHeightC = 2; }
        else if (chromaFormatIdc == 2) { subWidthC = 2; subHeightC = 1; }
    }
    int64_t w = static_cast<int64_t>(picWidth) -
                static_cast<int64_t>(confLeft + confRight) * subWidthC;
    int64_t h = static_cast<int64_t>(picHeight) -
                static_cast<int64_t>(confTop + confBottom) * subHeightC;
    if (w <= 0 || h <= 0) return false;
    *outW = static_cast<int>(w);
    *outH = static_cast<int>(h);
    return true;
}

bool IsSpsType(const Recorder* r, int t) {
    if (r->videoType == 2) return t == 33;
    return t == 7;
}

// 从单个 NAL 解析 SPS 宽高（非 SPS 返回 false）
bool ParseSpsSize(const Recorder* r, const Nal& n, int* outW, int* outH) {
    if (!n.data || n.len == 0) return false;
    int t = NalType(r, n);
    if (t < 0 || !IsSpsType(r, t)) return false;
    if (r->videoType == 2) return ParseHevcSpsSize(n.data, n.len, outW, outH);
    return ParseAvcSpsSize(n.data, n.len, outW, outH);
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

bool SameBytes(const std::vector<uint8_t>& a, const uint8_t* data, size_t len) {
    return a.size() == len && (len == 0 || std::memcmp(a.data(), data, len) == 0);
}

bool ConfigDiffersFromInitial(const Recorder* r) {
    auto differs = [](const std::vector<uint8_t>& cur, const std::vector<uint8_t>& init,
                      bool curHave, bool initHave) {
        if (!curHave) return false;
        if (!initHave) return true;
        return !SameBytes(cur, init.data(), init.size());
    };
    if (r->videoType == 2) {
        return differs(r->curVps, r->vps, r->curHaveVps, r->haveVps)
            || differs(r->curSps, r->sps, r->curHaveSps, r->haveSps)
            || differs(r->curPps, r->pps, r->curHavePps, r->havePps);
    }
    return differs(r->curSps, r->sps, r->curHaveSps, r->haveSps)
        || differs(r->curPps, r->pps, r->curHavePps, r->havePps);
}

// 建轨前：保存最新出现的 VPS/SPS/PPS 作为 avcC/hvcC 初始参数集；
// 建轨后：跟踪当前生效参数集，若与初始参数集不同，标记需在后续样本中带内下发。
// 注意：建轨后绝不能把新参数集追加进 hvcC/avcC —— 同一路流中途分辨率变化时，
// 新旧 SPS 往往复用相同的 sps_seq_parameter_set_id（通常都是 0），在 hvcC 里并存
// 两套同 ID 不同分辨率参数集会让解码器初始化失败，整段录像直接无画面。
// 正确的做法是 extradata 保持首帧配置，中途变化只通过带内参数集更新。
void UpdateConfig(Recorder* r, int t, const Nal& n) {
    if (n.len == 0) return;
    const bool trackCreated = (r->videoId != MP4_INVALID_TRACK_ID);

    if (!trackCreated) {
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
        // 建轨前始终以最新参数集为准：SetVideoParser 可能带入上一轮录像的
        // 旧参数集，若不允许首帧覆盖，hvcC/avcC 会与首帧实际码流不一致。
        if (dst && flag && !(SameBytes(*dst, n.data, n.len))) {
            dst->assign(n.data, n.data + n.len);
            *flag = true;
        }
        return;
    }

    std::vector<uint8_t>* cur = nullptr;
    bool* curFlag = nullptr;
    if (r->videoType == 2) {
        if (t == 32) { cur = &r->curVps; curFlag = &r->curHaveVps; }
        else if (t == 33) { cur = &r->curSps; curFlag = &r->curHaveSps; }
        else if (t == 34) { cur = &r->curPps; curFlag = &r->curHavePps; }
    } else {
        if (t == 7) { cur = &r->curSps; curFlag = &r->curHaveSps; }
        else if (t == 8) { cur = &r->curPps; curFlag = &r->curHavePps; }
    }
    if (!cur || !curFlag) return;
    if (*curFlag && SameBytes(*cur, n.data, n.len)) return;

    cur->assign(n.data, n.data + n.len);
    *curFlag = true;
    r->configChanged = ConfigDiffersFromInitial(r);
    r->pendingConfig = true;
    // 参数集变化说明设备重启/重配了编码器，从下一个同步帧重新对齐录像，
    // 避免把依赖旧参考帧的过渡 P 帧用新参数集写入导致一闪而过的花屏。
    r->waitingKeyFrame = true;
    r->waitKeyFrameMs = 0;
    r->waitKeyFrameWarned = false;
    LOGI("video parameter set updated: type=%d len=%u configChanged=%d",
         t, static_cast<unsigned>(n.len), r->configChanged ? 1 : 0);
}

// 外部（Java 层切换清晰度时）通知录像库：后续从下一个关键帧继续写，
// 处理切换时参数集未变化（仅码率变化）但设备重启编码器产生过渡帧的情况。
void NotifyVideoSwitch(Recorder* r) {
    if (!r || r->videoType == 3) return;
    r->waitingKeyFrame = true;
    r->waitKeyFrameMs = 0;
    r->waitKeyFrameWarned = false;
    LOGI("video quality switch notified, wait next key frame");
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

    // 当前生效参数集初始值与 avcC/hvcC 保持一致
    if (!r->curHaveVps && r->haveVps) { r->curVps = r->vps; r->curHaveVps = true; }
    if (!r->curHaveSps && r->haveSps) { r->curSps = r->sps; r->curHaveSps = true; }
    if (!r->curHavePps && r->havePps) { r->curPps = r->pps; r->curHavePps = true; }
}

bool VideoTrackReady(const Recorder* r) {
    if (r->videoType == 3) return r->videoId != MP4_INVALID_TRACK_ID;
    return r->videoId != MP4_INVALID_TRACK_ID && r->haveSps && r->havePps;
}

// AVCC/HVCC：4 字节大端长度前缀 + NAL 体，追加到一个访问单元中。
void AppendNal(std::vector<uint8_t>* out, const uint8_t* data, size_t len) {
    if (!out || !data || len == 0) return;
    size_t oldSize = out->size();
    out->resize(oldSize + 4 + len);
    (*out)[oldSize] = static_cast<uint8_t>((len >> 24) & 0xFF);
    (*out)[oldSize + 1] = static_cast<uint8_t>((len >> 16) & 0xFF);
    (*out)[oldSize + 2] = static_cast<uint8_t>((len >> 8) & 0xFF);
    (*out)[oldSize + 3] = static_cast<uint8_t>(len & 0xFF);
    std::memcpy(out->data() + oldSize + 4, data, len);
}

// 写入一个访问单元（一帧）的所有 NAL。同一帧的多个 NAL 必须放在同一个 sample 中。
void WriteVideoSample(Recorder* r, const std::vector<uint8_t>& payload,
                      bool isSync, int durationMs) {
    if (!VideoTrackReady(r) || payload.empty()) return;
    MP4Duration dur = static_cast<MP4Duration>(durationMs) * kTimescale / 1000;
    MP4WriteSample(r->hFile, r->videoId, payload.data(),
                   static_cast<uint32_t>(payload.size()), dur, 0, isSync);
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

    // 已请求停止：丢弃后续帧，等待 Java 侧关闭文件
    if (r->needStop) return;

    // 1) 写入前按本帧 SPS 判定分辨率：基准尺寸取首个成功解析的 SPS 宽高。
    //    尺寸变化时：
    //    - 开关开启：丢弃本帧及后续帧并请求 Java 停止录像；不更新当前参数集，
    //      避免把新尺寸的 VPS/SPS/PPS 带内写进旧尺寸轨道；
    //    - 开关关闭：更新基准后继续录制。轨道头与样本条目保持首帧尺寸/初始参数集，
    //      与 hvcC/avcC、首帧码流保持一致；中途变化仅通过带内参数集更新，
    //      避免容器头、extradata 与采样数据三者冲突导致播放器无画面。
    for (const Nal& n : nals) {
        int sw = 0, sh = 0;
        if (!ParseSpsSize(r, n, &sw, &sh)) continue;
        if (r->baseWidth == 0 || r->baseHeight == 0) {
            r->baseWidth = sw;
            r->baseHeight = sh;
            // 尚未建轨：用实际参数集尺寸校正轨道尺寸，保证轨道头与码流一致
            if (r->videoId == MP4_INVALID_TRACK_ID) {
                r->width = sw;
                r->height = sh;
            }
        } else if (sw != r->baseWidth || sh != r->baseHeight) {
            if (r->autoStopOnResolutionChange) {
                LOGI("video resolution changed %dx%d -> %dx%d, drop frame and request stop",
                     r->baseWidth, r->baseHeight, sw, sh);
                r->needStop = true;
                return;
            }
            LOGI("video resolution changed %dx%d -> %dx%d, keep recording (auto stop disabled)",
                 r->baseWidth, r->baseHeight, sw, sh);
            r->baseWidth = sw;
            r->baseHeight = sh;
        }
        break;
    }
    // 本帧不带 SPS 时，用已保存的 SPS（SetVideoParser 或先前帧提供）初始化基准
    if (r->baseWidth == 0 || r->baseHeight == 0) {
        if (r->haveSps && !r->sps.empty()) {
            Nal sn{r->sps.data(), r->sps.size()};
            int sw = 0, sh = 0;
            if (ParseSpsSize(r, sn, &sw, &sh)) {
                r->baseWidth = sw;
                r->baseHeight = sh;
                if (r->videoId == MP4_INVALID_TRACK_ID) {
                    r->width = sw;
                    r->height = sh;
                }
            }
        }
    }

    // 2) 收集本帧内的配置 NAL（VPS/SPS/PPS）。建轨前作为 avcC/hvcC 初始值，
    //    建轨后若参数集发生变化则标记为需要带内下发。
    for (const Nal& n : nals) {
        int t = NalType(r, n);
        if (t >= 0 && IsConfigType(r, t)) UpdateConfig(r, t, n);
    }
    // 3) 用已存储的配置确保建轨并写入参数集（兼容仅 SetVideoParser 提供配置的场景）。
    EnsureTrackAndParams(r);

    // 4) 组装完整的访问单元：同一帧内的所有非配置 NAL 必须合并在同一个 sample，
    //    否则多 slice 帧会被当成多帧，画面花屏且时间轴被拉长。
    bool hasImage = false;
    bool isSync = false;
    for (const Nal& n : nals) {
        int t = NalType(r, n);
        if (t < 0 || IsConfigType(r, t) || n.len == 0) continue;
        if (IsVclType(r, t)) hasImage = true;
        if (IsSyncType(r, t)) isSync = true;
    }
    if (!hasImage) {
        // 只有配置 NAL（如切换清晰度时设备先单独下发 SPS/PPS），暂存时长到下一帧
        if (durationMs > 0) r->pendingVideoMs += static_cast<uint64_t>(durationMs);
        return;
    }
    if (!VideoTrackReady(r)) {
        if (durationMs > 0) r->pendingVideoMs += static_cast<uint64_t>(durationMs);
        return;
    }

    const int addDur = durationMs > 0 ? durationMs : 0;
    if (r->waitingKeyFrame) {
        if (isSync) {
            if (r->waitKeyFrameMs > 0) {
                LOGI("recording resume at key frame, dropped %llu ms transition frames",
                     static_cast<unsigned long long>(r->waitKeyFrameMs));
            }
            r->waitingKeyFrame = false;
            r->waitKeyFrameMs = 0;
            r->waitKeyFrameWarned = false;
        } else {
            r->waitKeyFrameMs += static_cast<uint64_t>(addDur);
            if (addDur > 0) r->pendingVideoMs += static_cast<uint64_t>(addDur);
            // 超时后也不能写入非关键帧：该帧参考的被丢弃帧不在文件里，
            // 解码必然花屏。超时仅用于告警，继续等待下一个同步帧。
            if (!r->waitKeyFrameWarned && r->waitKeyFrameMs >= kMaxWaitKeyFrameMs) {
                r->waitKeyFrameWarned = true;
                LOGI("wait key frame exceeds %llu ms, keep dropping non-key frames",
                     static_cast<unsigned long long>(r->waitKeyFrameMs));
            }
            return;
        }
    }

    std::vector<uint8_t> accessUnit;
    // 参数集相对 avcC/hvcC 发生变化后，在样本开头带内写入当前生效的 SPS/PPS：
    // 1) 变化后的第一个图像帧立即下发，避免继续用旧参数集解码；
    // 2) 之后每个同步样本都重复携带，保证从任意关键帧 seek 后也能正确解码。
    if (r->pendingConfig || (r->configChanged && isSync)) {
        if (r->videoType == 2) {
            if (r->curHaveVps) AppendNal(&accessUnit, r->curVps.data(), r->curVps.size());
            if (r->curHaveSps) AppendNal(&accessUnit, r->curSps.data(), r->curSps.size());
            if (r->curHavePps) AppendNal(&accessUnit, r->curPps.data(), r->curPps.size());
        } else {
            if (r->curHaveSps) AppendNal(&accessUnit, r->curSps.data(), r->curSps.size());
            if (r->curHavePps) AppendNal(&accessUnit, r->curPps.data(), r->curPps.size());
        }
        r->pendingConfig = false;
    }
    for (const Nal& n : nals) {
        int t = NalType(r, n);
        if (t < 0 || IsConfigType(r, t) || n.len == 0) continue;
        AppendNal(&accessUnit, n.data, n.len);
    }
    if (accessUnit.empty()) {
        if (durationMs > 0) r->pendingVideoMs += static_cast<uint64_t>(durationMs);
        return;
    }

    int totalDur = durationMs + static_cast<int>(r->pendingVideoMs);
    if (totalDur < 0) totalDur = 0;
    r->pendingVideoMs = 0;
    WriteVideoSample(r, accessUnit, isSync, totalDur);
    r->videoMs += static_cast<uint64_t>(totalDur);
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
            UpdateConfig(r, t, n);
        }
    }
    env->ReleaseByteArrayElements(data, p, JNI_ABORT);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeNotifyVideoSwitch(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle) {
    Recorder* r = FromHandle(handle);
    if (!r) return;
    NotifyVideoSwitch(r);
}

JNIEXPORT void JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeSetAutoStopOnResolutionChange(
        JNIEnv* /*env*/, jobject /*thiz*/, jlong handle, jboolean enabled) {
    Recorder* r = FromHandle(handle);
    if (r) r->autoStopOnResolutionChange = (enabled != JNI_FALSE);
}

// 返回 JNI_TRUE 表示检测到视频分辨率变化、需要调用方停止录像
JNIEXPORT jboolean JNICALL
Java_com_jkapp_localrecording_LocalRecorder_nativeWriteVideo(
        JNIEnv* env, jobject /*thiz*/, jlong handle, jbyteArray data, jint size, jint durMs) {
    Recorder* r = FromHandle(handle);
    if (!r || data == nullptr || size <= 0) return (r && r->needStop) ? JNI_TRUE : JNI_FALSE;
    jbyte* p = env->GetByteArrayElements(data, nullptr);
    if (!p) return r->needStop ? JNI_TRUE : JNI_FALSE;
    try {
        WriteVideoInternal(r, reinterpret_cast<const uint8_t*>(p),
                           static_cast<size_t>(size), static_cast<int>(durMs));
    } catch (...) {
        LOGE("WriteVideo exception");
    }
    env->ReleaseByteArrayElements(data, p, JNI_ABORT);
    return r->needStop ? JNI_TRUE : JNI_FALSE;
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
