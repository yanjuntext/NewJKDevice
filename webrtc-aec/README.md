# webrtc-aec

自包含的 Android AEC 原生库，用于替换工程里无法适配 **16KB Page Size** 的
`libwebrtc_android.so` / `libwebrtc_jni.so`。

- 产物：`libjk_aec.so`
- 16KB 页对齐：`-z,max-page-size=16384`（Google Play 16KB 兼容）
- JNI 符号兼容：与旧 `com.android.aec.util.WebRtcUtil` 三个 native 方法完全一致，Java 侧无需改动

## 目录结构

```
webrtc-aec/
├── CMakeLists.txt          顶层构建，选择 AEC 后端 + 16KB 对齐
├── src/
│   ├── jk_aec.h            C ABI（稳定对外接口）
│   ├── jk_aec.cpp          webrtc 后端（AEC3）
│   ├── jk_aec_stub.cpp     透传桩（无外部依赖，验证用）
│   ├── jk_aec_jni.cpp      JNI（导出 WebRtcUtil 兼容符号）
│   └── CMakeLists.txt
└── scripts/                构建脚本
```

## 构建

### 方式一：stub（无外部依赖，先跑通流程）

```bat
scripts\build_android.bat arm64-v8a stub
```

### 方式二：webrtc（真正的 AEC3）

需要 `webrtc-audio-processing`（PulseAudio 维护，版本 >= 1.1，含 AEC3）。

**第 1 步：交叉编译 webrtc-audio-processing（已提供脚本 + Meson cross file）**

```bat
:: Windows：拉取源码并按 ABI 交叉编译静态库，安装到 third_party/install-<ABI>
scripts\build_webrtc_ap.bat arm64-v8a

:: Linux/macOS
scripts/build_webrtc_ap.sh arm64-v8a
```

- cross file：`third_party/cross/android-arm64.ini` / `android-armv7.ini`（API 24）
- 默认 `-Ddefault_library=static`，静态链入 `libjk_aec.so`，避免额外 `.so` 依赖
- 产物：`third_party/install-arm64-v8a/{include,lib}`
- 需预装 `meson`、`ninja`，且 `abseil-cpp` 子项目需联网下载（首次构建）

**第 2 步：构建本项目并指向安装目录**

```bat
cmake -B build-arm64-v8a-webrtc ^
  -DCMAKE_TOOLCHAIN_FILE=%NDK%\build\cmake\android.toolchain.cmake ^
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-24 ^
  -DJK_AEC_BACKEND=webrtc ^
  -DJK_AEC_WEBRTC_AP_INCLUDE_DIR=third_party\install-arm64-v8a\include ^
  -DJK_AEC_WEBRTC_AP_LIBRARY_DIR=third_party\install-arm64-v8a\lib
cmake --build build-arm64-v8a-webrtc --target jk_aec
```

> 不同版本的 `AudioProcessing` API 有差异，升级后需按对应版本微调 `src/jk_aec.cpp`。

## 16KB 校验

```bash
llvm-readelf -l libjk_aec.so | grep LOAD
# 每个 LOAD 段 Align >= 0x4000，且 (VirtAddr - Offset) % 0x4000 == 0
```

## 接入 tutk 工程

`WebRtcUtil` 静态初始化已预留加载钩子（`com.ingenic.a.b.a(InitLibrary)`）：

```kotlin
com.ingenic.a.b.a(object : com.ingenic.api.InitLibrary {
    override fun loadLibrary() = System.loadLibrary("jk_aec")
})
```

然后把 `libjk_aec.so` 放入 `tutk/libs/{arm64-v8a,armeabi-v7a}/`，移除旧
`libwebrtc_android.so` / `libwebrtc_jni.so`（以及 `so/`、`so/t/` 下的旧副本），
`build.gradle` 的 `packagingOptions` / `abiFilters` 同步替换。

## JNI 契约

| Java 方法 | 描述 | 本库符号 |
|---|---|---|
| `int init(long)` | 创建 AEC，采样率 8000/16000/48000 | `Java_com_android_aec_util_WebRtcUtil_init` |
| `void free()` | 销毁 | `Java_com_android_aec_util_WebRtcUtil_free` |
| `int bufferFarendAndProcess(byte[] far, byte[] near, byte[] out, int size, int delay, int unused, float farVol, float nearVol)` | 消回声，返回处理字节数 | `Java_com_android_aec_util_WebRtcUtil_bufferFarendAndProcess` |

## 多实例 JNI（多路双向语音）

除兼容旧的单例契约外，`libjk_aec.so` 还导出 per-instance 接口，供多路双向语音并发使用
（Java 声明：`tutk/src/main/java/com/jkapp/aec/JkAec.java`，封装：`AecProcessor.kt`）：

| Java 方法 | 描述 | 本库符号 |
|---|---|---|
| `long nativeCreate(int sampleRate)` | 创建实例（8000/16000/48000） | `Java_com_jkapp_aec_JkAec_nativeCreate` |
| `int nativeProcess(long h, byte[] far, byte[] near, byte[] out, int size, int delayMs, float farVol, float nearVol)` | 处理一帧，`size` 须为 10ms 整数倍 | `Java_com_jkapp_aec_JkAec_nativeProcess` |
| `void nativeDestroy(long h)` | 销毁实例 | `Java_com_jkapp_aec_JkAec_nativeDestroy` |

调用方（`AecProcessor`）负责远端参考的环形缓冲、10ms 帧对齐与配对深度控制；
每个通道一个句柄，互不影响。

## C ABI

```c
JkAec *jk_aec_create(int sample_rate);
int    jk_aec_process(JkAec *h, const int16_t *far, const int16_t *near,
                      int16_t *out, int samples_per_channel,
                      int delay_ms, float far_volume, float near_volume);
void   jk_aec_destroy(JkAec *h);
```

内部按 WebRTC 10ms 块处理，`samples_per_channel` 须为 10ms 整数倍（8kHz 下 80）。
