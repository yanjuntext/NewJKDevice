# MediaConvert

自包含的 Android 音视频编解码原生库，用于替换工程里无法适配 **16KB Page Size** 的
`libMediaConvert.so`（旧 TUTK 库，RELRO 段 16KB 对齐失败）。

- 产物：`libjk_media_convert.so`
- 16KB 页对齐：`-Wl,-z,max-page-size=16384`（Google Play 16KB 兼容）
- 新包名：`com.jkapp.mediaconvert`（新 API，旧 `com.tutk.libmediaconvert` 废弃）

## codec 覆盖

| codeId | 格式 | 状态 |
|---|---|---|
| 134 | AAC_RAW | ✅ FFmpeg（裸帧） |
| 135 | AAC_ADTS | ✅ FFmpeg（加 ADTS header） |
| 136 | AAC_LATM | ⚠️ FFmpeg（暂按裸帧，待联调补 LATM 封装） |
| 137 | G711U | ✅ 软实现 |
| 138 | G711A | ✅ 软实现 |
| 139 | ADPCM (IMA) | ✅ 软实现 |
| 140 | PCM | ✅ 透传 |
| 141 | SPEEX | ✅ libspeex（窄带 q8，约 15kbps） |
| 142 | MP3 | ✅ FFmpeg（仅解码） |
| 143 | G726 (32k) | ✅ 软实现 |

## 构建顺序

1. 首次：交叉编译 FFmpeg（裁剪，仅 avcodec/avutil + aac 编解码 + mp3 解码）
   ```bash
   bash scripts/build_ffmpeg.sh arm64-v8a
   bash scripts/build_ffmpeg.sh armeabi-v7a
   ```
2. 编译 so（libspeex 源码直编，无需单独编译）
   ```bat
   scripts\build_android.bat arm64-v8a
   scripts\build_android.bat armeabi-v7a
   ```

## 目录结构

```
MediaConvert/
├── CMakeLists.txt          顶层构建（16KB 对齐）
├── src/
│   ├── mc_codec.h/.cpp      C++ 核心接口 + 工厂
│   ├── mc_jni.cpp           JNI 桥（com.jkapp.mediaconvert）
│   ├── codec_pcm.cpp        PCM 透传
│   ├── codec_g711.cpp       G711A/u-law
│   ├── codec_g726.cpp       ITU-T G.726
│   ├── codec_adpcm.cpp      IMA ADPCM
│   └── codec_stub.cpp       阶段 1 占位（Speex/AAC/MP3）
├── scripts/build_android.bat
└── java/com/jkapp/mediaconvert/   Java API
```

## 构建

```bat
scripts\build_android.bat arm64-v8a
scripts\build_android.bat armeabi-v7a
```

产物：`build-<abi>/libjk_media_convert.so`

## 16KB 校验

```bash
llvm-readelf -l libjk_media_convert.so | grep LOAD
# 每个 LOAD 段 Align >= 0x4000
```

## Java API

```java
import com.jkapp.mediaconvert.*;

AudioDecoder decoder = new AudioDecoder();
decoder.create(AudioCodec.G711A.value, 8000, 1, 0); // 16bit mono
int pcmLen = decoder.decode(in, inSize, out);
decoder.release();

AudioEncoder encoder = new AudioEncoder();
encoder.create(AudioCodec.AAC_RAW.value, 8000, 1, 0);
int aacLen = encoder.encode(pcm, pcmSize, out);
encoder.release();
```

## 语义说明

- `sampleFmt`：0 = 8bit PCM，1 = 16bit PCM（小端）
- `channelFmt`：0 = 单声道，1 = 双声道
- `encode/decode` 返回写入 out 的字节数，`<= 0` 表示失败
- G726 采用 32kbps（4bit/样本）；ADPCM 采用 IMA/DVI（4bit/样本，无 block header）
