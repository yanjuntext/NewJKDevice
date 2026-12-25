package com.jkapp.localrecording;

/**
 * 本地录像 MP4 封装器（16KB Page Size 兼容）。
 *
 * <p>替代旧 {@code com.tutk.liblocalrecorder.LocalRecorder}
 * （{@code libLocalRecorder.so}，基于 mp4v2，存在 RELRO 段 16KB 对齐失败问题）。
 *
 * <p>底层为自包含 MP4 封装库 {@code libjk_local_recording.so}：
 * 支持 H.264（avcC）/ H.265（hvcC）视频 + AAC 音频。
 */
public class LocalRecorder {

    /** 视频封装类型：H.264 / AVC。 */
    public static final int VIDEO_TYPE_AVC = 1;
    /** 视频封装类型：H.265 / HEVC。 */
    public static final int VIDEO_TYPE_HEVC = 2;
    /** 视频封装类型：Motion-JPEG（每帧一张完整 JPEG，sample entry 为 jpeg）。 */
    public static final int VIDEO_TYPE_MJPEG = 3;

    private long nativeHandle = 0;

    static {
        System.loadLibrary("jk_local_recording");
    }

    /**
     * 打开录像文件。
     *
     * @param path      输出 MP4 文件路径
     * @param videoType {@link #VIDEO_TYPE_AVC}、{@link #VIDEO_TYPE_HEVC}
     *                  或 {@link #VIDEO_TYPE_MJPEG}
     */
    public void Open(String path, int videoType) {
        nativeHandle = nativeOpen(path, videoType);
    }

    /** 结束封装并关闭文件。 */
    public void Close() {
        if (nativeHandle != 0) {
            nativeClose(nativeHandle);
            nativeHandle = 0;
        }
    }

    /** 设置视频轨参数（像素宽高）。 */
    public void SetVideoTrack(int width, int height) {
        if (nativeHandle == 0) return;
        nativeSetVideoTrack(nativeHandle, width, height);
    }

    /**
     * 设置音频轨参数。
     *
     * @param sampleRate 采样率（如 8000 / 16000 / 44100 / 48000）
     * @param channels   声道数（1 单声道 / 2 立体声）
     */
    public void SetAudioTrack(int sampleRate, int channels) {
        if (nativeHandle == 0) return;
        nativeSetAudioTrack(nativeHandle, sampleRate, channels);
    }

    /**
     * 设置 H.265 的 VPS/SPS/PPS（来自解码器，Annex-B 或长度前缀格式）。
     */
    public boolean SetVideoParser(byte[] data, int size) {
        if (nativeHandle == 0 || data == null || size <= 0) return false;
        return nativeSetVideoParser(nativeHandle, data, size);
    }

    /**
     * 写入一帧视频（已编码 H.264/H.265，durationMs 为该帧时长）。
     *
     * @return true 表示底层按帧内参数集检测到分辨率变化、已丢弃该帧且需要停止录像
     */
    public synchronized boolean WriteVideo(byte[] data, int size, int durationMs) {
        if (nativeHandle == 0 || data == null || size <= 0) return false;
        return nativeWriteVideo(nativeHandle, data, size, durationMs);
    }

    /**
     * 设置录像中检测到视频分辨率变化时是否自动停止录像。
     * 关闭后分辨率变化仍继续写入（不丢弃帧），由上层自行处理。
     */
    public void SetAutoStopOnResolutionChange(boolean enabled) {
        if (nativeHandle == 0) return;
        nativeSetAutoStopOnResolutionChange(nativeHandle, enabled);
    }

    /**
     * 通知底层清晰度/分辨率切换：丢弃过渡帧，从下一个关键帧继续写入，
     * 避免切换瞬间写入依赖旧参考帧的帧导致录像短暂花屏。
     */
    public synchronized void NotifyVideoSwitch() {
        if (nativeHandle == 0) return;
        nativeNotifyVideoSwitch(nativeHandle);
    }

    /** 写入一帧音频（AAC 裸帧，durationMs 为该帧时长）。 */
    public synchronized void WriteAudio(byte[] data, int size, int durationMs) {
        if (nativeHandle == 0 || data == null || size <= 0) return;
        nativeWriteAudio(nativeHandle, data, size, durationMs);
    }

    /** 已写入视频累计时长（毫秒）。 */
    public long GetVideoTimeStamp() {
        return nativeHandle == 0 ? 0 : nativeGetVideoTimestamp(nativeHandle);
    }

    /** 已写入音频累计时长（毫秒）。 */
    public long GetAudioTimeStamp() {
        return nativeHandle == 0 ? 0 : nativeGetAudioTimestamp(nativeHandle);
    }

    /** 视频总时长（毫秒，int）。 */
    public int GetVideoDuration() {
        return nativeHandle == 0 ? 0 : nativeGetVideoDuration(nativeHandle);
    }

    private native long nativeOpen(String path, int videoType);
    private native void nativeClose(long handle);
    private native boolean nativeSetVideoTrack(long handle, int width, int height);
    private native boolean nativeSetAudioTrack(long handle, int sampleRate, int channels);
    private native boolean nativeSetVideoParser(long handle, byte[] data, int size);
    private native void nativeSetAutoStopOnResolutionChange(long handle, boolean enabled);
    private native void nativeNotifyVideoSwitch(long handle);
    private native boolean nativeWriteVideo(long handle, byte[] data, int size, int durationMs);
    private native void nativeWriteAudio(long handle, byte[] data, int size, int durationMs);
    private native long nativeGetVideoTimestamp(long handle);
    private native long nativeGetAudioTimestamp(long handle);
    private native int nativeGetVideoDuration(long handle);
}
