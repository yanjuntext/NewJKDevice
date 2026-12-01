package com.jkapp.mediaconvert;

/**
 * 音频解码器（压缩音频 -> PCM）。
 *
 * 采样位深：0 = 8bit，1 = 16bit；声道：0 = 单声道，1 = 双声道。
 */
public class AudioDecoder {

    static {
        System.loadLibrary("jk_media_convert");
    }

    private long nativeHandle = 0;

    /**
     * 创建解码器。
     *
     * @return true 成功；false 失败（如该编码格式暂不支持）
     */
    public native boolean create(int codec, int sampleRate, int sampleFmt, int channelFmt);

    /** 解码一帧压缩音频，返回写入 output 的 PCM 字节数；<= 0 表示失败。 */
    public native int decode(byte[] input, int inputSize, byte[] output);

    /** 释放底层资源。 */
    public native void release();

    @Override
    protected void finalize() throws Throwable {
        if (nativeHandle != 0) {
            release();
        }
        super.finalize();
    }
}
