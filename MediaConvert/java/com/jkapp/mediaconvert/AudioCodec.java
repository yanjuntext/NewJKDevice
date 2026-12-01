package com.jkapp.mediaconvert;

/**
 * 音频编码格式枚举，codeId 沿用 TUTK 定义，保证与设备端互通。
 */
public enum AudioCodec {
    NONE(0),
    AAC_RAW(134),
    AAC_ADTS(135),
    AAC_LATM(136),
    G711U(137),
    G711A(138),
    ADPCM(139),
    PCM(140),
    SPEEX(141),
    MP3(142),
    G726(143);

    public final int value;

    AudioCodec(int value) {
        this.value = value;
    }

    public int getValue() {
        return value;
    }

    /** 根据 codeId 反查枚举，未匹配返回 NONE。 */
    public static AudioCodec fromCodeId(int codeId) {
        for (AudioCodec c : values()) {
            if (c.value == codeId) {
                return c;
            }
        }
        return NONE;
    }
}
