# localrecording

16KB Page Size 兼容的本地录像封装库，用于替代旧 `libLocalRecorder.so`。

## 背景

旧库 `com.tutk.liblocalrecorder.LocalRecorder`（`libLocalRecorder.so`，基于 mp4v2）在
16KB Page Size 设备上加载失败，报错：

```
RELRO is not a suffix and its end is not 16KB aligned
```

本工程以纯 C++ 重写 MP4 封装（无第三方依赖），并通过
`-Wl,-z,max-page-size=16384 -Wl,-z,common-page-size=16384` 保证所有段 16KB 对齐。

## 产物

- `libjk_local_recording.so`
- Java 包：`com.jkapp.localrecording.LocalRecorder`

## 能力

- 视频：H.264（`avcC`）/ H.265（`hvcC`），支持 Annex-B 与长度前缀输入，自动提取 SPS/PPS/VPS，自动识别关键帧。
- 音频：AAC 裸帧，自动由采样率/声道生成 AudioSpecificConfig。
- 输出：标准 MP4（`ftyp + mdat + moov`，流式写盘，不占大内存）。

## 构建

```bat
scripts\build_android.bat arm64-v8a
scripts\build_android.bat armeabi-v7a
```

构建完成后，将 `build-<abi>/libjk_local_recording.so` 拷贝到
`tutk/libs/<abi>/`，并将 `java/com/jkapp/localrecording/LocalRecorder.java` 拷贝到
`tutk/src/main/java/com/jkapp/localrecording/`。

## 集成

在 `tutk` 模块中把 `LocalRecording` 的依赖由
`com.tutk.liblocalrecorder.LocalRecorder` 替换为 `com.jkapp.localrecording.LocalRecorder`。
