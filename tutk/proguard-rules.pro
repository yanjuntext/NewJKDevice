# ============================================================
# TUTK IoT SDK 混淆规则
# ============================================================

# 保留行号/源文件名信息，便于崩溃日志定位
-keepattributes SourceFile, LineNumberTable
-renamesourcefileattribute SourceFile

# 保留注解、内部类、封闭方法、异常与泛型签名信息（*Annotation* 已包含各类注解属性）
-keepattributes *Annotation*, InnerClasses, EnclosingMethod, Signature, Exceptions

# 保留 Kotlin Metadata 注解类。
# 关键：R8 混淆时若 kotlin.Metadata 类未显式保留，会剥离所有类上的 @Metadata 注解。
# 而下游 Kotlin 编译器解析扩展函数/顶层函数（如 ByteArray.littleByteArray()、
# ByteArray.getUtfString2()）完全依赖 @Metadata，注解丢失即报 Unresolved reference。
-keep class kotlin.Metadata { *; }
-keep class kotlin.annotation.AnnotationRetention { *; }

# 保留所有 native 方法名（JNI 静态绑定依赖方法名）
-keepclasseswithmembernames class * {
    native <methods>;
}

# ---------- JNI 结构体（C 层通过 JNI 读写字段，字段名不可混淆） ----------
-keep class com.tutk.IOTC.St_* { *; }
-keep class com.tutk.IOTC.st_* { *; }

# ---------- TUTK 核心 API（使用方直接调用的公开类） ----------
-keep class com.tutk.IOTC.AVAPIs { *; }
# AVAPIs 的嵌套回调接口由 native 层按方法名回调，必须连内部类一起保留
-keep class com.tutk.IOTC.AVAPIs$* { *; }
-keep class com.tutk.IOTC.IOTCAPIs { *; }
-keep class com.tutk.IOTC.RDTAPIs { *; }
# RDTAPIs 的嵌套回调接口同理
-keep class com.tutk.IOTC.RDTAPIs$* { *; }
-keep class com.tutk.IOTC.TUTKGlobalAPIs { *; }
-keep class com.tutk.IOTC.AVAbort { *; }
-keep class com.tutk.IOTC.LocalRecording { *; }
-keep class com.tutk.IOTC.Camera { *; }
-keep class com.tutk.IOTC.CameraProvider { *; }
-keep class com.tutk.IOTC.AVIOCTRLDEFs { *; }
-keep class com.tutk.IOTC.RDCTRLDEFs { *; }
-keep class com.tutk.IOTC.AVFrame { *; }
-keep class com.tutk.IOTC.AVFrameQueue { *; }
-keep class com.tutk.IOTC.Packet { *; }
-keep class com.tutk.IOTC.Liotc { *; }
-keep class com.tutk.IOTC.AudioProcess { *; }
# AudioProcess.Decode / Encode 是公开嵌套类，需与外部类一起保留
-keep class com.tutk.IOTC.AudioProcess$* { *; }
-keep class com.tutk.IOTC.OnLineResultCBListener { *; }
-keep class com.tutk.IOTC.LogLevel { *; }
# 作为 native 方法参数/返回类型在 JNI 中访问，枚举类及字段不可混淆
-keep class com.tutk.IOTC.TUTKRegion { *; }
-keep class com.tutk.IOTC.RDTSendMode { *; }
-keep class com.tutk.IOTC.Region { *; }
-keep class com.tutk.IOTC.VSaaSContractInfo { *; }
-keep class com.tutk.IOTC.VSaaSPullStreamAttr { *; }
# util 工具包（LoadLibrary / Uint8 / Uint16 / Uint32）
-keep class com.tutk.IOTC.util.** { *; }

# ---------- GIF 录制（对外 API：GifEncoder 编码器 / GifFrameBuffer 最近 N 秒缓冲） ----------
# 二者是 com.tutk.IOTC 下的公开类，使用方直接 new + 调用（Monitor.saveRecentGif*
# 不涉及这些类，但允许业务单独用它们做自定义录制）。无 JNI、无反射，
# 保留类名与全部方法即可，内部类（BlockWriter 等）可正常混淆。
-keep class com.tutk.IOTC.GifEncoder { *; }
-keep class com.tutk.IOTC.GifFrameBuffer { *; }

# ---------- 对外 API 包（bean/监听器/通道/播放器/状态/解析/工具） ----------
-keep class com.tutk.bean.** { *; }
-keep class com.tutk.IOTC.listener.** { *; }
-keep class com.tutk.IOTC.camera.** { *; }
-keep class com.tutk.IOTC.player.** { *; }
-keep class com.tutk.IOTC.status.** { *; }
-keep class com.tutk.io.** { *; }
-keep class com.tutk.utils.** { *; }

# ---------- Kotlin 顶层函数/扩展函数类（*Kt） ----------
# 顶层函数/常量编译后生成独立静态类：Camera.kt -> CameraKt（IOTC_CONNECT_ING）、
# Packet.kt -> PacketKt、AVIOCTRLDEFs.kt -> AVIOCTRLDEFsKt。
# 单类 keep（如 -keep ... Packet）不会覆盖对应的 *Kt 类，这里统一保留包内全部 *Kt；
# 子包（如 camera.FileKt）已由上面的 camera.** 覆盖。
-keep class com.tutk.IOTC.*Kt { *; }

# ---------- JNI 编解码/音视频类（无 @Keep 注解，必须整类保留） ----------
-keep class com.jkapp.android.media.VideoDecoder { *; }
# 新增 AEC（libjk_aec.so）：JkAec 为静态 JNI 绑定，AecProcessor 为其 Kotlin 封装
-keep class com.jkapp.aec.** { *; }
-keep class com.qxt.yuv420.** { *; }
-keep class com.encoder.util.** { *; }
-keep class com.decoder.util.** { *; }
# 包含 Companion（System.loadLibrary("multidevicedecoder") 在 companion init 中）
-keep class com.video.decode.** { *; }

# ---------- WebRTC/AEC 桥接层 ----------
-keep class com.tutk.webtrc.** { *; }

# ---------- 第三方库（libs/*.jar，保留以免破坏其内部调用/反射） ----------
-keep class com.ingenic.** { *; }
-keep class com.android.aec.** { *; }
-keep class com.tutk.liblocalrecorder.** { *; }
-keep class com.jkapp.mediaconvert.** { *; }
-keep class com.jkapp.localrecording.** { *; }
-keep class com.google.protobuf.** { *; }

# ---------- 枚举 values/valueOf 兜底 ----------
-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# 缺失引用警告忽略
-dontwarn com.ingenic.**
-dontwarn com.android.aec.**
-dontwarn com.google.protobuf.**
-dontwarn com.tutk.liblocalrecorder.**
-dontwarn com.jkapp.mediaconvert.**
-dontwarn com.jkapp.localrecording.**

# 禁用代码压缩（shrink），仅做混淆重命名。
# 本库大量使用 JNI/反射，且作为 JitPack 依赖供第三方调用，
# 保守起见不删除未直接引用的代码，避免误删被反射使用的类。
-dontshrink
