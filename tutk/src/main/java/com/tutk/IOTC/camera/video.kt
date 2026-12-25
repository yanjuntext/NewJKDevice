package com.tutk.IOTC.camera

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import com.decoder.util.DecMpeg4
import com.tutk.IOTC.*
import com.tutk.IOTC.listener.OnResultCallback
import com.tutk.IOTC.status.PlayMode
import com.tutk.IOTC.status.RecordStatus
import com.video.decode.MultiDeviceDecoder
import kotlinx.coroutines.*
import java.lang.ref.WeakReference
import java.nio.ByteBuffer

// ===========================================================================
// 日志开关 & 追帧阈值
// ===========================================================================

fun initVideoDebug(debug: Boolean) {
    VIDEO_DEBUG = debug
}

/**
 * 直播链路日志总开关。
 * 直接走 android.util.Log，不依赖 Liotc.setDebugLog（默认关闭）。
 *
 * 默认值跟随当前构建类型：debug 包开、release 包关（[BuildConfig.DEBUG]）。
 * 宿主若以 release aar 方式依赖、又想在 debug 包看日志，
 * 可在 Application.onCreate 里调用 [initVideoDebug] 显式打开。
 */
internal var VIDEO_DEBUG: Boolean = true

private const val LOG_TAG = "JKVideo"

internal fun vLog(tag: String, msg: String) {
    if (VIDEO_DEBUG) Log.d(LOG_TAG, "$tag: $msg")
}

internal fun vErr(tag: String, msg: String) {
    if (VIDEO_DEBUG) Log.e(LOG_TAG, "$tag: $msg")
}

/**
 * 清晰度切换排查追踪。
 *
 * 切清晰度后，[RecvVideoJob]（收帧）与 [DecodeVideoJob]（解码）两侧的日志
 * 都会带上 "SW=xxxms "（距切换请求的相对时间），据此判断卡顿 2~3s 的原因：
 * - 收帧侧断流：NOREADY 期间没有任何帧（设备/链路没给数据）→ 接收问题；
 * - 收帧正常但解码侧 wait I frame / recreate decoder / decode 耗时高 → 解码问题。
 *
 * 切换后前 [PER_FRAME_WINDOW_MS] 内逐帧打印，之后按 [SUMMARY_INTERVAL_MS] 节流，
 * 避免长时间刷屏；[WINDOW_MS] 之外的日志不带 SW 前缀。
 */
internal object VideoQualityTrace {
    private const val PER_FRAME_WINDOW_MS = 5_000L
    private const val SUMMARY_INTERVAL_MS = 500L
    private const val WINDOW_MS = 20_000L

    @Volatile
    private var beginAt = 0L

    /** 各日志源独立的节流时间戳：0=收帧 1=解码，避免互相抢打印窗口 */
    @Volatile
    private var lastLogAt = longArrayOf(0L, 0L)

    fun begin(tag: String, detail: String) {
        if (!VIDEO_DEBUG) return
        beginAt = SystemClock.uptimeMillis()
        lastLogAt = longArrayOf(0L, 0L)
        vLog("QualityTrace", "===== quality switch begin from $tag: $detail =====")
    }

    /** 距切换请求的毫秒数；不在切换窗口内返回 -1 */
    fun elapsed(): Long {
        val at = beginAt
        if (at <= 0L) return -1L
        val d = SystemClock.uptimeMillis() - at
        return if (d in 0L..WINDOW_MS) d else -1L
    }

    /** 日志前缀："SW=123ms "；不在切换窗口内返回空串 */
    fun prefix(): String {
        if (!VIDEO_DEBUG) return ""
        val d = elapsed()
        return if (d < 0L) "" else "SW=${d}ms "
    }

    /** 是否处于切换追踪窗口内 */
    fun isActive(): Boolean = VIDEO_DEBUG && elapsed() >= 0L

    /** 自带 SW 前缀的日志（不受 Liotc 日志开关影响） */
    fun log(tag: String, msg: String) {
        if (!VIDEO_DEBUG) return
        vLog(tag, prefix() + msg)
    }

    /**
     * 切换窗口内是否打印这条逐帧日志。
     * 前 5s 全打；之后每 500ms 打一条；解码耗时 >= 30ms 的帧始终打印。
     *
     * @param slot 日志源，0=收帧 1=解码（各自独立节流）
     */
    fun shouldLogFrame(costMs: Long = 0L, slot: Int = 0): Boolean {
        if (!VIDEO_DEBUG) return false
        val d = elapsed()
        if (d < 0L) return false
        val last = lastLogAt[slot]
        if (d <= PER_FRAME_WINDOW_MS || costMs >= 30L ||
            d - last >= SUMMARY_INTERVAL_MS
        ) {
            lastLogAt[slot] = d
            return true
        }
        return false
    }
}

/** 追帧阈值：应用内队列积压超过该帧数就跳到最新 I 帧（约 400ms @15fps） */
internal const val MAX_VIDEO_BACKLOG_FRAMES = 6

/**
 * 落后阈值：sleepTime 为「预期播放时刻 - 当前时刻」，负得越多说明越落后。
 * 仅用于日志判定与调试，节奏控制本身不再依赖绝对基准。
 */
internal const val LAG_THRESHOLD_MS = 200L

/**
 * 单帧允许的最大等待时间。
 * 计算出的 sleepTime 可能是几百毫秒甚至更多（时间戳抖动、清缓存后重新对齐），
 * 一旦原样 delay，解码吞吐会直接塌到 1~2fps，队列随即积压并无法恢复。
 * 直播场景宁可丢一点点节奏，也不能让单帧阻塞这么久。
 */
internal const val MAX_FRAME_SLEEP_MS = 120L

/** 设备时间戳跳变阈值：超过该值的帧间隔不再作为节奏参考（可能是校时/回绕） */
internal const val MAX_FRAME_TS_JUMP_MS = 2000L

/** 等待 I 帧的最长时间，超时后恢复解码（宁可花屏一帧，也不要画面永久定格） */
internal const val MAX_WAIT_IFRAME_MS = 2000L

/**
 * 绝对延迟追帧阈值。
 *
 * 增量式节奏只能保证「画面播放平滑」，它无法感知「整体已经晚了多久」：
 * 若设备端 / SDK 侧把数据攒了 2s 才吐出来，帧间隔依然均匀，
 * sleepTime 依然是 0，画面就会一直停留在 2s 前，永远追不回来。
 *
 * 用每帧独立的 offset（到达时刻 - 设备时间戳）与滑动窗口基线比较，
 * 超出该阈值说明链路已经积压。
 *
 * 阈值取 1500ms 而不是几百毫秒：追帧的代价是给设备发 511，
 * 设备会重新编码 I 帧并停推 2~3s（实测 bps 从 900 掉到 300 再爆到 2400），
 * 用 2~3s 卡顿去换 900ms 延迟是净亏，只有延迟明显更大时才值得。
 */
internal const val SDK_LAG_CATCHUP_MS = 1500L

/**
 * 延迟超阈值需要持续多久才真正追帧。
 * 单帧晚到（网络抖动、一次重传）会让 offset 瞬时抬高几百毫秒，
 * 但下一个 RTT 内就自然恢复，此时惊动设备反而把短暂抖动放大成数秒卡顿。
 */
internal const val ARR_CATCHUP_SUSTAIN_MS = 1000L

/** 绝对延迟基线的滑动窗口：窗口内取 offset 最小值，避免单次异常样本永久污染基线 */
internal const val ARR_BASELINE_WINDOW_MS = 10_000L

/**
 * 追帧冷却时间。
 * 每次追帧都要向设备请求一个 I 帧，设备侧会重新编码，代价是码率尖峰 + 一次画面重建；
 * 若没有冷却，延迟指标一旦抖动就会连续发 511，反而把画面拖成「一直重建」。
 */
internal const val ARR_CATCHUP_COOLDOWN_MS = 20_000L

/**
 * 请求 I 帧 + 清 SDK 缓存的最小间隔。
 * 每请求一次 I 帧都会带来一次码率尖峰和一次画面重建，
 * 太频繁（2s 一次）会让画面持续处于「重建 → 卡顿 → 重建」的状态。
 */
internal const val CATCH_UP_MIN_INTERVAL_MS = 3000L

/** 周期性落后检查间隔 */
internal const val LAG_CHECK_INTERVAL_MS = 10_000L

/** 连续解码失败多少次后重建解码器（用于兜底分辨率/画质切换） */
internal const val MAX_DECODE_FAIL_BEFORE_RECREATE = 3

/**
 * MJPEG 解码降采样上限：源图任一边超过该上限才用 inSampleSize 降采样。
 * 1080p 及以下保持原分辨率（画质不损失），3MP/4K 等高分辨率 MJPEG 才降，
 * 避免单帧 Bitmap 内存暴涨、软解耗时过长。
 */
internal const val MAX_MJPEG_DECODE_WIDTH = 1920
internal const val MAX_MJPEG_DECODE_HEIGHT = 1080

/**
 * 停推检测阈值：相邻两个完整视频帧的到达间隔超过该值就打印停推日志。
 * 正常 20fps 下帧间隔约 50ms，普通网络抖动一般 <300ms；
 * 取 800ms 既能过滤抖动，又能捕捉设备端周期性停推（实测约 2s）。
 */
internal const val VIDEO_STALL_LOG_MS = 800L

// ===========================================================================
// 主线程视频回调分发器
// ===========================================================================

internal class MainThreadVideoDispatcher(
    listener: IAVChannelListener?,
    private val frameThrottleMs: Long = 0L
) {
    private val handler = Handler(Looper.getMainLooper())
    private val listenerRef = WeakReference(listener)
    private val lock = Any()

    private var pendingBitmap: Bitmap? = null
    private var pendingDeviceTime: Long = 0L
    private var pendingChannel: Int = -1
    private var frameScheduled = false
    private var lastFramePostAt = 0L
    private var frameScheduledAt = 0L

    private val frameRunnable = Runnable {
        val bmp: Bitmap?
        val time: Long
        val ch: Int
        synchronized(lock) {
            frameScheduled = false
            bmp = pendingBitmap
            time = pendingDeviceTime
            ch = pendingChannel
            pendingBitmap = null
        }
        if (bmp != null) {
            lastFramePostAt = SystemClock.uptimeMillis()
            val l = listenerRef.get() ?: return@Runnable
            l.onAVChannelReceiverFrameData(ch, bmp)
            l.onAVChannelReceiverFrameData(ch, bmp, time)
        }
    }

    fun postFrameData(channel: Int, bitmap: Bitmap?, deviceTime: Long) {
        if (bitmap == null) return
        synchronized(lock) {
            // 还没交给下游就被新帧顶掉的旧帧：没有人再显示它，直接归还复用池
            val replaced = pendingBitmap
            pendingBitmap = bitmap
            pendingDeviceTime = deviceTime
            pendingChannel = channel
            if (replaced != null && replaced !== bitmap) {
                FrameBitmapPool.recycle(replaced)
            }

            val now = SystemClock.uptimeMillis()
            // 超时兜底：卡住超过 500ms 强制重置
            if (frameScheduled && now - frameScheduledAt > 500L) {
                Liotc.e(
                    "Dispatcher",
                    "frameScheduled stuck ${now - frameScheduledAt}ms, force reset"
                )
                handler.removeCallbacks(frameRunnable)
                frameScheduled = false
            }
            if (frameScheduled) return

            val posted = if (frameThrottleMs > 0 && now - lastFramePostAt < frameThrottleMs) {
                handler.postDelayed(frameRunnable, frameThrottleMs - (now - lastFramePostAt))
            } else {
                handler.post(frameRunnable)
            }
            frameScheduled = posted
            if (posted) frameScheduledAt = now
        }
    }

    fun postFrameInfo(
        channel: Int,
        bitRate: Int,
        frameRate: Int,
        onlineNm: Int,
        frameCount: Int,
        incompleteFrameCount: Int
    ) {
        handler.post {
            listenerRef.get()?.onAVChannelReceiverFrameInfo(
                channel, bitRate, frameRate, onlineNm, frameCount, incompleteFrameCount
            )
        }
    }

    fun postFrameDataTime(deviceTime: Long) {
        handler.post { listenerRef.get()?.onAVChannelReceiverFrameDataTime(deviceTime) }
    }

    fun postExtraInfo(channel: Int, type: Int, value: Int, extra: Int) {
        handler.post {
            listenerRef.get()?.onAVChannelReceiveExtraInfo(channel, type, value, extra)
        }
    }

    fun release() {
        synchronized(lock) {
            handler.removeCallbacksAndMessages(null)
            FrameBitmapPool.recycle(pendingBitmap)
            pendingBitmap = null
            frameScheduled = false
            pendingChannel = -1
        }
    }
}

// ===========================================================================
// 视频数据
// ===========================================================================

data class RecvVideoInfo(
    val eventType: Int,
    val recvFrame: Int = 0,
    val dispFrame: Int = 0,
    val bitRate: Int = 0,
    val frameRate: Int = 0,
    val onlineNm: Int = 0,
    val frameCount: Int = 0,
    val incompleteFrameCount: Int = 0,
    val bitmap: Bitmap? = null,
    val deviceTime: Long = 0L,
)

// ===========================================================================
// 视频数据接收
// ===========================================================================

/**
 * 视频数据接收 Job。
 *
 * 修复点（相对上一版）：
 * - 新增 [isWaitFirstIFrame]：首帧必须是 I 帧才入队，非 I 帧直接丢弃。
 *   这保证 [DecodeVideoJob] 拿到的第一帧一定是 I 帧，避免首帧 P 帧送 native
 *   导致“前几秒黑屏”。
 * - 其余保持 scope + MainThreadVideoDispatcher 结构。
 */
class RecvVideoJob(
    val avChannel: AVChannel?,
    @Volatile var isRunning: Boolean = false,
    iavChannelStatus: IAVChannelListener?
) {

    private val TAG = "RecvVideoJob"

    private val dispatcher = MainThreadVideoDispatcher(iavChannelStatus)

    @Volatile
    private var mSID = -1

    private var mNoFramIndex = 0
    private var isFirstIFrame = true
    private var isFirstRecording = false

    /** 首帧 I 帧过滤：true 时只放行 I 帧入队，P 帧丢弃 */
    private var isWaitFirstIFrame = true

    @Volatile
    private var isChangeVideoQuality = false

    private var scope: CoroutineScope? = null
    private var runJob: Job? = null

    fun setSid(sid: Int) {
        mSID = sid
    }

    private fun getAvIndex() = avChannel?.mAvIndex ?: -1

    private fun requestIFrame() {
        if (isRunning && getAvIndex() >= 0) {
            d("JKVideo 发送511命令")
            avChannel?.IOCtrlQueue?.Enqueue(
                getAvIndex(),
                511,
                Packet.intToByteArray_Little(0)
            )
        }
    }

    fun start() {
        isRunning = true
        d("RecvVideoJob start-----0000")
        if (runJob?.isActive == true) {
            d("RecvVideoJob is Running,not rerun")
            return
        }
        d("RecvVideoJob start-----111111")
        isChangeVideoQuality = false

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        runJob = newScope.launch {
            try {
                d("RecvVideoJob start-----22222")
                receiveLoop()
            } catch (e: CancellationException) {
                d("recv cancelled")
            } catch (e: Exception) {
                e("recv loop crashed", e)
            } finally {
                cleanup()
            }
        }
    }

    private suspend fun receiveLoop() {
        avChannel?.refreshSid()
        while (isRunning && currentCoroutineContext().isActive
            && (mSID < 0 || getAvIndex() < 0 || mSID == IOTC_CONNECT_ING)
        ) {
            avChannel?.refreshSid()
            delay(100)
        }
        if (!currentCoroutineContext().isActive || !isRunning) return

        isFirstIFrame = true
        isWaitFirstIFrame = true          // 重置首帧 I 帧过滤
        avChannel?.videoBPS = 0

        val buf = ByteArray(MAX_BUF_SIZE)
        val pFrmInfoBuf = ByteArray(24)
        val pFrmNo = IntArray(1)
        var nCodecId = 0
        var nFrmCount = 0
        var nIncompleteFrmCount = 0
        var nOnlineNumber = 0
        var nPrevFrmNo: Long = -1L
        var nLastTimeStamp = System.currentTimeMillis()
        var nLastCatchUpAt = 0L
        var nLastFrmCountLog = 0
        // NB 清缓存是否可用（不可用时只告警一次，之后走 IO 线程的阻塞版）
        var cleanBufNbUnsupported = false
        // ★ 停推检测：上一次收到完整视频帧的单调时钟时刻 + 期间连续 NOREADY 次数
        var nLastRecvFrameAt = 0L
        var nNoDataCount = 0
        // ★ 清晰度切换排查：切换窗口内「取不到帧」的起点与持续次数（0 表示当前未断流）
        var traceNoDataSince = 0L
        var traceNoDataCount = 0

        val outBufSize = IntArray(1)
        val outFrmSize = IntArray(1)
        val outFrmInfoBufSize = IntArray(1)

        d("start: RecvVideoJob start")

        mNoFramIndex = 0

        if (isRunning && getAvIndex() >= 0) {
            d("JKVideo 发送511命令 222")
            avChannel?.IOCtrlQueue?.Enqueue(
                getAvIndex(),
                511,
                Packet.intToByteArray_Little(0)
            )
        }

        dispatcher.postExtraInfo(
            avChannel?.mChannel ?: -1,
            Camera.EXTRA_EVENT_HAD_CLEAN_VIDEOBUF,
            0,
            0
        )

        while (isRunning && currentCoroutineContext().isActive) {
            avChannel?.refreshSid()
            if (mSID < 0 || getAvIndex() < 0) {
                delay(32)
                continue
            }

            // ★ 追帧：解码线程判定画面落后时置位。
            // 顺序很关键：先请求 I 帧（只是入队一条 511），再清 SDK 缓冲。
            // avClientCleanVideoBuf（阻塞版）实测会卡住本线程 0.3~2s，
            // 放在前面会让 I 帧请求被推迟，画面空窗被放大到 2s 以上。
            if (avChannel?.requestCatchUp == true) {
                avChannel?.requestCatchUp = false
                val nowUp = SystemClock.uptimeMillis()
                //回放模式不能发 511、也不能清 SDK 视频缓冲：
                //回放流是设备按文件顺序推送的，511 会让设备重新编码/打断回放，
                //清缓冲会丢掉还没播放的文件数据，实测表现为画面卡死在某一帧
                if (avChannel?.playMode != PlayMode.PLAY_BACK &&
                    nowUp - nLastCatchUpAt >= CATCH_UP_MIN_INTERVAL_MS
                ) {
                    nLastCatchUpAt = nowUp
                    d(VideoQualityTrace.prefix() + "catch up: request I frame + clean sdk video buf")
                    requestIFrame()
                    // 用 NB（non-blocking）版本，避免阻塞接收线程导致缓冲继续堆积。
                    // 实测部分 SDK 上 NB 版直接返回 -1（等于没清）。这种情况**不要**
                    // 降级到阻塞版：阻塞版虽然能清空 SDK 缓冲，但设备需要重新推流，
                    // 实测会断流 4s，随后突发 31fps 把队列塞到 26 帧，
                    // 为追 800ms 延迟付出 4s 卡顿，得不偿失。
                    // 只靠 511 请求关键帧 + App 侧丢帧即可，SDK 里滞留的旧数据
                    // 会被接收线程全速读掉（读速度远快于实时）。
                    val t0 = SystemClock.uptimeMillis()
                    val ret = runCatching {
                        AVAPIs.avClientCleanVideoBufNB(getAvIndex())
                    }.getOrDefault(-1)
                    if (ret >= 0) {
                        d(
                            VideoQualityTrace.prefix() +
                                    "catch up done: cleanNB ret=$ret cost=${SystemClock.uptimeMillis() - t0}ms"
                        )
                    } else if (!cleanBufNbUnsupported) {
                        cleanBufNbUnsupported = true
                        d("clean video buf NB unsupported (ret=$ret), skip cleaning (blocking version causes 4s stall)")
                    }
                }
            }

            if (System.currentTimeMillis() - nLastTimeStamp > 1000L) {
                val nowMs = System.currentTimeMillis()
                val elapsed = (nowMs - nLastTimeStamp).coerceAtLeast(1L)
                val audioBytes = (avChannel?.audioBPS ?: 0).toLong()
                val videoBytes = (avChannel?.videoBPS ?: 0).toLong()
                // 按真实窗口时长折算 kbps：重连/清缓存时窗口可能被拉长到 >1s，
                // 若固定按 1s 折算会让码率虚高。
                val bitRate = (((audioBytes + videoBytes) * 8L) / elapsed).toInt()
                nLastTimeStamp = nowMs
                dispatcher.postFrameInfo(
                    avChannel?.mChannel ?: -1,
                    bitRate,
                    avChannel?.videoFPS ?: 0,
                    nOnlineNumber,
                    nFrmCount,
                    nIncompleteFrmCount
                )
                d(
                    "recv fps=${nFrmCount - nLastFrmCountLog}" +
                            " queue=${avChannel?.VideoFrameQueue?.mSize}" +
                            " incomplete=$nIncompleteFrmCount online=$nOnlineNumber" +
                            " codec=$nCodecId bps=$bitRate noData=$nNoDataCount" +
                            " mode=${avChannel?.playMode} avIndex=${getAvIndex()}"
                )
                nLastFrmCountLog = nFrmCount
                avChannel?.videoFPS = 0
                avChannel?.videoBPS = 0
                // audioBPS 由音频协程累加，必须一起清零，
                // 否则它只是“开播以来的累计字节”，会让码率越算越大
                avChannel?.audioBPS = 0
            }

            val nReadSize = AVAPIs.avRecvFrameData2(
                getAvIndex(), buf, buf.size, outBufSize, outFrmSize, pFrmInfoBuf,
                pFrmInfoBuf.size, outFrmInfoBufSize, pFrmNo
            )
//            d(
//                "recv nReadSize=${nReadSize}" +
//                        " channel=${avChannel?.mChannel}" +
//                        " avIndex=${getAvIndex()}" +
//                        " mode=${avChannel?.playMode}"
//            )
            when {
                nReadSize >= 0 -> {
                    avChannel?.videoBPS = (avChannel?.videoBPS ?: 0) + outBufSize[0]
                    nFrmCount++

                    val framData = ByteArray(nReadSize)
                    System.arraycopy(buf, 0, framData, 0, nReadSize)

                    val fram = AVFrame(
                        pFrmNo[0].toLong(),
                        AVFrame.FRM_STATE_COMPLETE,
                        pFrmInfoBuf,
                        framData,
                        nReadSize,
                        avChannel?.playMode?.value ?: PlayMode.PLAY_LIVE.value
                    )
                    fram.recvLocalTime = SystemClock.uptimeMillis()
                    dispatcher.postFrameDataTime(fram.deviceCurrentTime)
                    avChannel?.codeId = fram.codec_id.toInt()
                    nCodecId = fram.codec_id.toInt()

                    if (!fram.isIFrame() && LocalRecordHelper.recording
                        && !isFirstRecording && nCodecId != AVFrame.MEDIA_CODEC_VIDEO_MJPEG
                    ) {
                        isFirstRecording = true
                        requestIFrame()
                    }
                    if (nCodecId == AVFrame.MEDIA_CODEC_VIDEO_MJPEG
                        && !isFirstRecording && LocalRecordHelper.recording
                    ) {
                        isFirstIFrame = true
                    }

                    if ((fram.isIFrame() || nCodecId == AVFrame.MEDIA_CODEC_VIDEO_MJPEG)
                        && LocalRecordHelper.recording
                    ) {
                        if (LocalRecordHelper.isRecordingOwner(avChannel)) {
                            LocalRecordHelper.setParseBuffer(fram.frmData)
                            LocalRecordHelper.canRecording = true
                        }
                    }

                    if (!LocalRecordHelper.recording) {
                        isFirstRecording = false
                    }

                    nOnlineNumber = fram.onlineNum.toInt()

                    val currFrmNo = pFrmNo[0].toLong()

                    // ★ 停推检测：相邻两个完整帧的到达间隔过大，说明设备/上行链路停止推流。
                    // noData 很大 → SDK 一直拿不到数据（设备没推）；
                    // noData 很小 → 期间有数据但都是不完整帧或被上层丢弃。
                    val recvNow = SystemClock.uptimeMillis()
                    if (nLastRecvFrameAt > 0L) {
                        val gap = recvNow - nLastRecvFrameAt
                        if (VIDEO_DEBUG && gap >= VIDEO_STALL_LOG_MS) {
                            d(
                                VideoQualityTrace.prefix() +
                                        "video stall: gap=${gap}ms noData=${nNoDataCount}" +
                                        " prevFrmNo=$nPrevFrmNo currFrmNo=$currFrmNo" +
                                        " devTime=${fram.deviceCurrentTime}" +
                                        " queue=${avChannel?.VideoFrameQueue?.mSize}"
                            )
                        }
                    }
                    nLastRecvFrameAt = recvNow
                    nNoDataCount = 0

                    // ★ 清晰度切换排查：断流恢复 + 每帧到达情况（判断帧是否到、间隔多大）
                    if (VideoQualityTrace.isActive()) {
                        if (traceNoDataSince > 0L) {
                            val stall = SystemClock.uptimeMillis() - traceNoDataSince
                            d(
                                VideoQualityTrace.prefix() +
                                        "recv data resumed after ${stall}ms" +
                                        " NOREADY($traceNoDataCount) frmNo=$currFrmNo iF=${fram.isIFrame()}"
                            )
                            traceNoDataSince = 0L
                            traceNoDataCount = 0
                        }
                        if (VideoQualityTrace.shouldLogFrame()) {
                            d(
                                VideoQualityTrace.prefix() +
                                        "recv frm frmNo=$currFrmNo iF=${fram.isIFrame()}" +
                                        " codec=$nCodecId size=$nReadSize" +
                                        " devTime=${fram.deviceCurrentTime}" +
                                        " queue=${avChannel?.VideoFrameQueue?.mSize}"
                            )
                        }
                    }

                    when (nCodecId) {
                        AVFrame.MEDIA_CODEC_VIDEO_H264,
                        AVFrame.MEDIA_CODEC_VIDEO_H265 -> {
                            if (fram.isIFrame()) {
                                mNoFramIndex = -1
                            }

                            // ★ 首帧 I 帧过滤：
                            // 启动后收到的第一个视频帧必须是 I 帧才入队，
                            // 否则丢弃，直到 I 帧到来。这保证 DecodeVideoJob
                            // 拿到的第一帧一定是 I 帧，避免首帧 P 帧送 native
                            // 导致“前几秒黑屏”。
                            if (isWaitFirstIFrame) {
                                if (fram.isIFrame()) {
                                    isWaitFirstIFrame = false
                                    nPrevFrmNo = currFrmNo
                                    avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
                                    avChannel?.VideoFrameQueue?.addLast(fram)
                                    d("first I frame arrived, frmNo=$currFrmNo")
                                } else {
                                    d("wait first I frame, drop P frame frmNo=$currFrmNo")
                                }
                            } else {
                                val isContinuous = currFrmNo == nPrevFrmNo + 1 ||
                                        (nPrevFrmNo == 0xFFFFFFFL && currFrmNo == 0L)
                                if (fram.isIFrame() || isContinuous) {
                                    nPrevFrmNo = currFrmNo
                                    avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
                                    avChannel?.VideoFrameQueue?.addLast(fram)
                                } else if (VideoQualityTrace.isActive()) {
                                    // 切换分辨率后帧号可能重排，非 I 帧会被这里丢弃
                                    d(
                                        VideoQualityTrace.prefix() +
                                                "recv drop discontinuous frmNo=$currFrmNo" +
                                                " prevFrmNo=$nPrevFrmNo iF=${fram.isIFrame()}"
                                    )
                                }
                            }
                        }

                        AVFrame.MEDIA_CODEC_VIDEO_MPEG4 -> {
                            if (fram.isIFrame() && isFirstIFrame) {
                                avChannel?.IOCtrlQueue?.Enqueue(
                                    getAvIndex(),
                                    4098,
                                    AVIOCTRLDEFs.receiveFirstIFrame(
                                        avChannel.mChannel, 0
                                    )
                                )
                                isFirstIFrame = false
                            }

                            if (isWaitFirstIFrame) {
                                if (fram.isIFrame()) {
                                    isWaitFirstIFrame = false
                                    nPrevFrmNo = currFrmNo
                                    avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
                                    avChannel?.VideoFrameQueue?.addLast(fram)
                                }
                            } else {
                                val isContinuous = currFrmNo == nPrevFrmNo + 1 ||
                                        (nPrevFrmNo == 0xFFFFFFFL && currFrmNo == 0L)
                                if (fram.isIFrame() || isContinuous) {
                                    nPrevFrmNo = currFrmNo
                                    avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
                                    avChannel?.VideoFrameQueue?.addLast(fram)
                                }
                            }
                        }

                        AVFrame.MEDIA_CODEC_VIDEO_MJPEG -> {
                            // MJPEG 每帧独立，本身即关键帧。强制 I 帧标志后统一走
                            // VideoFrameQueue → DecodeVideoJob 解码管线，
                            // 避免在接收线程同步软解阻塞后续帧接收。
                            isWaitFirstIFrame = false
                            fram.flags = (fram.flags.toInt() or
                                    AVFrame.IPC_FRAME_FLAG_IFRAME).toByte()
                            nPrevFrmNo = currFrmNo
                            avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
                            avChannel?.VideoFrameQueue?.addLast(fram)
                        }
                    }
                }

                nReadSize == AVAPIs.AV_ER_SESSION_CLOSE_BY_REMOTE
                        || nReadSize == AVAPIs.AV_ER_REMOTE_TIMEOUT_DISCONNECT -> {
                    d("session closed nReadSize=[$nReadSize]")
                }

                nReadSize == AVAPIs.AV_ER_DATA_NOREADY -> {
                    nNoDataCount++
                    // ★ 清晰度切换排查：记录「SDK 取不到帧」的起点，恢复时打印断开时长
                    if (VideoQualityTrace.isActive()) {
                        if (traceNoDataSince == 0L) {
                            traceNoDataSince = SystemClock.uptimeMillis()
                            traceNoDataCount = 0
                            d(
                                VideoQualityTrace.prefix() +
                                        "recv NOREADY start (no video data) codec=$nCodecId" +
                                        " queue=${avChannel?.VideoFrameQueue?.mSize}"
                            )
                        }
                        traceNoDataCount++
                    }
                    delay(32)
                    if (mNoFramIndex >= 0) {
                        mNoFramIndex++
                        if (mNoFramIndex >= 35) {
                            if (isRunning && getAvIndex() >= 0 && mSID >= 0
                                && nCodecId != AVFrame.MEDIA_CODEC_VIDEO_MJPEG
                            ) {
                                d("JKVideo send 511 mNoFramIndex=${mNoFramIndex}")
                                avChannel?.IOCtrlQueue?.Enqueue(
                                    getAvIndex(), 511,
                                    Packet.intToByteArray_Little(0)
                                )
                            }
                            mNoFramIndex = 0
                        }
                    }
                }

                nReadSize == AVAPIs.AV_ER_MEM_INSUFF
                        || nReadSize == AVAPIs.AV_ER_LOSED_THIS_FRAME -> {
                    mNoFramIndex = 0
                    nFrmCount++
                    nIncompleteFrmCount++
                    if (VideoQualityTrace.shouldLogFrame()) {
                        d(
                            VideoQualityTrace.prefix() +
                                    "recv lost frame nReadSize=$nReadSize codec=$nCodecId" +
                                    " incompleteTotal=$nIncompleteFrmCount"
                        )
                    }
                }

                nReadSize == AVAPIs.AV_ER_INCOMPLETE_FRAME -> {
                    mNoFramIndex = 0
                    nFrmCount++
                    avChannel?.videoBPS = (avChannel?.videoBPS ?: 0) + outBufSize[0]

                    if (outFrmInfoBufSize[0] == 0
                        || outFrmSize[0] != outBufSize[0]
                        || pFrmInfoBuf[2].toInt() == 0
                    ) {
                        nIncompleteFrmCount++
                        if (VideoQualityTrace.shouldLogFrame()) {
                            d(
                                VideoQualityTrace.prefix() +
                                        "recv incomplete frame codec=$nCodecId" +
                                        " frmSize=${outFrmSize[0]} bufSize=${outBufSize[0]}" +
                                        " infoSize=${outFrmInfoBufSize[0]}"
                            )
                        }
                    } else {
                        val _framData = ByteArray(outFrmSize[0])
                        System.arraycopy(buf, 0, _framData, 0, outFrmSize[0])
                        nCodecId = Packet.byteArrayToShort_Little(pFrmInfoBuf, 0).toInt()

                        when (nCodecId) {
                            AVFrame.MEDIA_CODEC_VIDEO_MJPEG,
                            AVFrame.MEDIA_CODEC_VIDEO_MPEG4 -> {
                                nIncompleteFrmCount++
                            }

                            AVFrame.MEDIA_CODEC_VIDEO_H264,
                            AVFrame.MEDIA_CODEC_VIDEO_H265 -> {
                                val frame = AVFrame(
                                    pFrmNo[0].toLong(),
                                    AVFrame.FRM_STATE_COMPLETE,
                                    pFrmInfoBuf,
                                    _framData,
                                    outFrmSize[0],
                                    avChannel?.playMode?.value
                                        ?: PlayMode.PLAY_LIVE.value
                                )
                                frame.recvLocalTime = SystemClock.uptimeMillis()
                                val currFrmNo = pFrmNo[0].toLong()

                                if (isWaitFirstIFrame) {
                                    if (frame.isIFrame()) {
                                        isWaitFirstIFrame = false
                                        nPrevFrmNo = currFrmNo
                                        avChannel?.VideoFrameQueue?.addLast(frame)
                                    }
                                } else {
                                    val isContinuous = currFrmNo == nPrevFrmNo + 1 ||
                                            (nPrevFrmNo == 0xFFFFFFFL && currFrmNo == 0L)
                                    if (frame.isIFrame() || isContinuous) {
                                        nPrevFrmNo = currFrmNo
                                        avChannel?.VideoFrameQueue?.addLast(frame)
                                    } else {
                                        nIncompleteFrmCount++
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private fun cleanup() {
        d("JKVideo recv cleanup")
        isRunning = false

        avChannel?.VideoFrameQueue?.removeAll()
        if (mSID >= 0 && getAvIndex() >= 0) {
            avChannel?.IOCtrlQueue?.Enqueue(
                getAvIndex(),
                767,
                Packet.intToByteArray_Little(0)
            )
            AVAPIs.avClientCleanLocalVideoBuf(getAvIndex())
        }

        d("JKVideo recv cleanup done")
        Handler(Looper.getMainLooper()).post { dispatcher.release() }
    }

    fun stop() {
        isRunning = false
        scope?.cancel()
        scope = null
        runJob = null
    }

    fun setChangeVideoQuality(changeVideoQuality: Boolean) {
        Liotc.d("AvChannel", "changeQualityStopDecoderVideo: recv $changeVideoQuality")
        isChangeVideoQuality = changeVideoQuality
    }

    private fun d(msg: String) {
        vLog(TAG, "$msg uid[${avChannel?.uid}]")
    }

    private fun e(msg: String, t: Throwable? = null) {
        vErr(TAG, "$msg uid[${avChannel?.uid}] error=${t?.message}")
    }
}

// ===========================================================================
// 视频数据解析
// ===========================================================================

internal class DecoderVideoInfo(val bitmap: Bitmap?, val time: Long)

/**
 * 视频数据解析 Job。
 *
 * 修复点（相对上一版）：
 * - [isWaitIFrame] 初始为 true：首帧必须是 I 帧才送 native，
 *   即使 RecvVideoJob 首帧过滤漏了，这里也能兜底丢弃 P 帧。
 * - decode pts：直播传 0（native 用 AV_NOPTS_VALUE），回放传 timestamp。
 */
class DecodeVideoJob(
    val avChannel: AVChannel?,
    @Volatile var isRunning: Boolean = false,
    iavChannelStatus: IAVChannelListener?,
    var withYuv: Boolean = false
) {

    private var mContext: WeakReference<Context?>? = null

    private val TAG = "DecodeVideoJob"

    private val dispatcher = MainThreadVideoDispatcher(iavChannelStatus)

    private var multipDeviceDecoderVideoInfo: MultiDeviceDecoder? = null
    private var mVideoBuffer: ByteBuffer? = null
    private var mYuvData: ByteArray? = null
    private var mArgbData: ByteArray? = null

    private var scope: CoroutineScope? = null
    private var runJob: Job? = null

    private var ratation = 0

    @Volatile
    private var isChangeVideoQuality = false

    private var isMpeg4Init = false
    private val mpeg4OutBuf: ByteArray = ByteArray(MAX_FRAMEBUF)
    private val mpeg4OutSize = IntArray(1)
    private val mpeg4OutW = IntArray(1)
    private val mpeg4OutH = IntArray(1)

    fun setRatation(ratation: Int) {
        this.ratation = ratation
    }

    fun start(context: Context?) {
        d("RecvVideoJob start-----0000  DecodeVideoJob")
        if (context == null) return
        mContext = WeakReference(context)
        d("RecvVideoJob start-----11111  DecodeVideoJob")
        if (isRunning) {
            d("DecodeVideoJob is Running,not rerun")
            return
        }
        d("RecvVideoJob start-----2222  DecodeVideoJob")
        isRunning = true
        isChangeVideoQuality = false
        avChannel?.videoFPS = 0

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        runJob = newScope.launch {
            try {
                d("RecvVideoJob start-----3333  DecodeVideoJob")
                decodeLoop()
            } catch (e: CancellationException) {
                d("decode cancelled")
            } catch (e: Exception) {
                e("decode loop crashed", e)
            } finally {
                cleanup()
            }
        }
    }

    private suspend fun decodeLoop() {
        // 连续解码失败计数：达到阈值才重建解码器
        var decodeFailCount = 0

        avChannel?.refreshSid()
        avChannel?.lastAudioPlaybackTimeStamp = -1

        // A/V 同步基准：上一帧的设备时间戳与本地播放时刻。
        // 用「相邻两帧增量」而不是「首帧 + 累计进度」：
        // 绝对基准一旦配对偏晚（清缓存 / 丢帧 / 时间戳跳变后重置），
        // 就会一直算出恒正的几百毫秒 sleepTime，每帧都睡，
        // 解码吞吐掉到 1~2fps，队列持续积压，追帧又因无 I 帧而无效。
        var lastFrameTs = 0L
        var lastFrameLocal = 0L

        // 最近一次的落后量（负数表示落后），用于周期检查与日志
        var lastSleepTime = 0L

        // ★ 绝对延迟探测：每帧独立计算 offset = 到达时刻 - 设备时间戳，
        // 用「滑动窗口最小值」作基线，offset 超出基线多少就是当前的积压量。
        // 注意不能用「累计进度差」：断流期间没有样本，恢复后一个样本就能把
        // 累计差拉低 3s，基线被永久污染，之后每帧都误判成延迟。
        var arrMinOffset = 0L
        var arrMinOffsetAt = 0L
        var lastArrLagMs = 0L
        var lastArrLagCatchUpAt = 0L
        // 延迟首次超阈值的时刻，用于「持续超阈值才追帧」的判定
        var arrLagViolationSince = 0L

        // 统计
        var decodedInWindow = 0
        var droppedTotal = 0L
        var logAt = SystemClock.uptimeMillis()
        var lastLagCheckAt = logAt
        var lastLagLogAt = 0L

        // ★ 首帧必须是 I 帧：初始 true，丢弃首帧 P 帧，直到 I 帧
        var isWaitIFrame = true
        // 开始等待 I 帧的时刻，用于超时兜底（避免设备不响应 511 时画面永久定格）
        var waitIFrameAt = 0L
        // 上一帧送显时刻，用于打印「出图间隔」（即肉眼看到的卡顿时长）
        var lastPostedAt = 0L

        while (isRunning && currentCoroutineContext().isActive) {
            avChannel?.refreshSid()

            if (isChangeVideoQuality) {
                val releaseStart = SystemClock.uptimeMillis()
                d(VideoQualityTrace.prefix() + "changeQuality: destroy decoder")
                releaseDecoder()
                d(
                    VideoQualityTrace.prefix() +
                            "changeQuality: decoder released cost=${SystemClock.uptimeMillis() - releaseStart}ms"
                )
                isChangeVideoQuality = false
                decodeFailCount = 0
                isWaitIFrame = true
                continue
            }

            val queue = avChannel?.VideoFrameQueue ?: return
            if (queue.mSize <= 0) {
                delay(4L)
                continue
            }

            // ★ 追帧 1（按积压帧数）：队列积压超过阈值，丢弃到最新的 I 帧。
            // dropToLatestIFrame 丢到「最后一个 I 帧」之前，之后从该 I 帧继续解码。
            if (queue.mSize > MAX_VIDEO_BACKLOG_FRAMES) {
                val dropped = queue.dropToLatestIFrame()
                if (dropped > 0) {
                    droppedTotal += dropped
                    isWaitIFrame = true
                    // ★ 这里绝不请求 511：积压的帧已经在本地队列里，
                    // 丢到最新 I 帧后延迟当场归零，数据全都到了。
                    // 再发 511 会让设备重新编码 I 帧并停推 2~3s，
                    // 实测能把 900ms 延迟放大到 1500ms 并造成数秒卡顿。
                    d("catch up: backlog drop=$dropped total=$droppedTotal queue=${queue.mSize}")
                    continue
                }
                // 队列里的帧都在同一个 GOP 内（没有 I 帧可跳）：
                // 这里绝不能「边丢边等
                // I 帧」——那会让画面定格整整一个 GOP（数秒），
                // 比多看几百毫秒的旧画面卡得多。按正常流程快速解码即可，
                // 节奏控制已经保证有积压时不 sleep，队列会自然被抽干。
            }

            val mAvFrame = queue.removeHead() ?: run {
                delay(4L)
                null
            } ?: continue

            if (isWaitIFrame) {
                val waitNow = SystemClock.uptimeMillis()
                if (waitIFrameAt == 0L) {
                    waitIFrameAt = waitNow
                    d(
                        VideoQualityTrace.prefix() +
                                "decode wait I frame start, frmNo=${mAvFrame.frmNo}" +
                                " iF=${mAvFrame.isIFrame()} queue=${queue.mSize}" +
                                " decoder=${multipDeviceDecoderVideoInfo != null}"
                    )
                }
                if (!mAvFrame.isIFrame()) {
                    // 等不到 I 帧时不能无限丢弃：设备若不响应 511，
                    // 画面会一直定格在上一帧，比花屏更糟。
                    if (waitNow - waitIFrameAt > MAX_WAIT_IFRAME_MS) {
                        d("wait I frame timeout(${waitNow - waitIFrameAt}ms), resume decoding")
                        isWaitIFrame = false
                        waitIFrameAt = 0L
                    } else {
                        delay(10L)
                        mAvFrame.frmData = null
                        continue
                    }
                } else {
                    d(
                        VideoQualityTrace.prefix() +
                                "decode got I frame after ${waitNow - waitIFrameAt}ms," +
                                " frmNo=${mAvFrame.frmNo} size=${mAvFrame.frmSize} queue=${queue.mSize}"
                    )
                    waitIFrameAt = 0L
                }
            }
            isWaitIFrame = false

            val avFrameSize = mAvFrame.frmSize

            if (avFrameSize <= 0) {
                mAvFrame.frmData = null
                continue
            }

            val frmData = mAvFrame.frmData
            if (frmData == null || frmData.size < avFrameSize) {
                mAvFrame.frmData = null
                continue
            }

            val _data = ByteArray(avFrameSize)
            System.arraycopy(frmData, 0, _data, 0, avFrameSize)

            avChannel?.lastAudioPlaybackTimeStamp = mAvFrame.timestamp

            val codecId = mAvFrame.codec_id.toInt()
            when (codecId) {
                AVFrame.MEDIA_CODEC_VIDEO_H264,
                AVFrame.MEDIA_CODEC_VIDEO_H265 -> {
                    if (!ensureDecoder(codecId)) {
                        mAvFrame.frmData = null
                        continue
                    }

                    mVideoBuffer?.clear()
                    if (avFrameSize < MAX_FRAMEBUF) {
                        mVideoBuffer?.put(frmData, 0, avFrameSize)
                    }
                    mVideoBuffer?.flip()

                    // 直播传 0（native 用 AV_NOPTS_VALUE），回放传真实 timestamp
                    val pts = if (avChannel.playMode == PlayMode.PLAY_BACK) {
                        mAvFrame.timestamp.toLong()
                    } else {
                        0L
                    }

                    val decodeStart = SystemClock.uptimeMillis()
                    val decodeResult = if (withYuv) {
                        mVideoBuffer?.let { b ->
                            multipDeviceDecoderVideoInfo?.decode(b, avFrameSize, pts, mYuvData)
                        } ?: -1
                    } else {
                        mVideoBuffer?.let { b ->
                            multipDeviceDecoderVideoInfo?.decode(b, avFrameSize, pts)
                        } ?: -1
                    }
                    val decodeCost = SystemClock.uptimeMillis() - decodeStart

                    val w = multipDeviceDecoderVideoInfo?.getWidth() ?: 0
                    val h = multipDeviceDecoderVideoInfo?.getHeight() ?: 0

                    // ★ 清晰度切换排查：解码耗时 / 输出分辨率 / 出图间隔（= 肉眼卡顿时长）
                    if (VideoQualityTrace.shouldLogFrame(decodeCost, 1)) {
                        d(
                            VideoQualityTrace.prefix() +
                                    "decode frmNo=${mAvFrame.frmNo} iF=${mAvFrame.isIFrame()}" +
                                    " cost=${decodeCost}ms result=$decodeResult" +
                                    " out=${w}x$h size=$avFrameSize" +
                                    " gap=${if (lastPostedAt > 0L) SystemClock.uptimeMillis() - lastPostedAt else -1}ms" +
                                    " queue=${queue.mSize}"
                        )
                    }
                    // 注意：result==0 且 w/h==0 表示“数据已喂入但还没解出完整帧”，
                    // 是解码器刚创建后的正常状态，不是错误，只有 result<0 才是真失败。
                    if (decodeResult < 0) {
                        decodeFailCount++
                        if (decodeFailCount <= 3 || decodeFailCount % 30 == 0) {
                            e(
                                VideoQualityTrace.prefix() +
                                        "decode fail count=$decodeFailCount w=$w h=$h" +
                                        " result=$decodeResult iF=${mAvFrame.isIFrame()}" +
                                        " size=$avFrameSize cost=${decodeCost}ms"
                            )
                        }
                        // 连续失败多次：解码器状态与码流不匹配（分辨率/画质被设备侧切换），
                        // 重建解码器并从下一个 I 帧重新开始，代替旧的“按 I 帧大小猜”逻辑。
                        if (decodeFailCount >= MAX_DECODE_FAIL_BEFORE_RECREATE) {
                            decodeFailCount = 0
                            d(
                                VideoQualityTrace.prefix() +
                                        "recreate decoder after $MAX_DECODE_FAIL_BEFORE_RECREATE decode failures"
                            )
                            releaseDecoder()
                            isWaitIFrame = true
                            // 让接收线程清缓存并请求 I 帧，避免长时间等不到关键帧
                            avChannel?.requestCatchUp = true
                            mAvFrame.frmData = null
                            continue
                        }
                    } else {
                        decodeFailCount = 0
                    }

                    if (w > 0 && h > 0 && decodeResult >= 0) {
                        // 从复用池取帧，避免每帧 8~12MB 的 Bitmap 分配（25fps 下约 200MB/s）
                        val bmp = FrameBitmapPool.obtain(w, h)
                        // 新版本的如果YUV数据的同时，也会把RGB数据写入到RGBFullBuffer中，无需在通过YUV转RGB了
//                        if (withYuv) {
//                            LibyuvUtils.I420ToRGBA(mYuvData, mArgbData, w, h)
//                            val wrap = ByteBuffer.wrap(mArgbData)
//                            wrap.rewind()
//                            wrap.position(0)
//                            bmp.copyPixelsFromBuffer(wrap)
//                        } else

                        if (w * h * 4 <= MAX_FRAMEBUF) {
                            val rgb = multipDeviceDecoderVideoInfo?.getRgbFullBuffer()
                            if (rgb != null) {
                                rgb.rewind()
                                bmp.copyPixelsFromBuffer(rgb)
                            } else {
                                // bmp 来自复用池，不清空会显示上一帧的旧画面
                                bmp.eraseColor(0xFF000000.toInt())
                            }
                        } else {
                            bmp.eraseColor(0xFF000000.toInt())
                        }

                        // 音视频同步：增量式节奏控制（相邻帧的设备时间戳差 ↔ 本地时间差）。
                        // 只做「平滑」，不做「追赶」：落后时靠丢帧（上面的积压分支）解决，
                        // 等待永远解决不了落后，只会让积压更严重。
                        val now = SystemClock.uptimeMillis()
                        val frameTs = mAvFrame.timestamp.toLong()
                        val deltaTs = frameTs - lastFrameTs
                        if (lastFrameTs == 0L || deltaTs <= 0L || deltaTs > MAX_FRAME_TS_JUMP_MS) {
                            // 首帧 / 时间戳回绕 / 设备校时跳变：直接对齐，不等待
                            lastFrameTs = frameTs
                            lastFrameLocal = now
                            lastSleepTime = 0L
                        } else {
                            val sleepTime = (lastFrameLocal + deltaTs) - now
                            lastSleepTime = sleepTime
                            // 关键：队列里已有积压时绝不睡眠。
                            // 积压说明我们比设备慢，再睡只会越积越多；
                            // 睡眠量还必须有上限，让异常时间戳最多造成一帧的抖动。
                            if (sleepTime > 0 && queue.mSize <= 1) {
                                delay(sleepTime.coerceAtMost(MAX_FRAME_SLEEP_MS))
                            }
                            lastFrameTs = frameTs
                            // 用「实际播放时刻」推进基准，避免误差累积
                            lastFrameLocal = SystemClock.uptimeMillis()
                        }

                        // ★ 绝对延迟探测：设备/SDK 攒数据后成批吐出时，上面的增量节奏
                        // 依然认为「帧间隔均匀」，会一直播放旧画面。
                        // 这里用每帧独立的 offset = 到达时刻 - 设备时间戳，
                        // 10s 滑动窗口的最小值作基线，超出阈值才追帧。
                        val recvLocal =
                            if (mAvFrame.recvLocalTime > 0L) mAvFrame.recvLocalTime else now
                        val offset = recvLocal - frameTs
                        if (arrMinOffsetAt == 0L || now - arrMinOffsetAt >= ARR_BASELINE_WINDOW_MS) {
                            arrMinOffsetAt = now
                            arrMinOffset = offset
                        } else if (offset < arrMinOffset) {
                            arrMinOffset = offset
                        }
                        lastArrLagMs = offset - arrMinOffset
                        if (lastArrLagMs > SDK_LAG_CATCHUP_MS) {
                            if (arrLagViolationSince == 0L) arrLagViolationSince = now
                        } else {
                            arrLagViolationSince = 0L
                        }
                        // ★ 必须「持续超阈值」才请求 511：
                        // 单帧晚到几百毫秒是网络抖动，会自己恢复；
                        // 一超阈值就发 511，设备要重编码 I 帧并停推 2~3s，
                        // 等于把一次短暂抖动放大成数秒卡顿（实测延迟 900ms → 1500ms）。
                        //回放模式下 frameTs 是「录像时间」，和本地到达时刻没有可比性，
                        //offset 会被文件内容和推送节奏带偏；误判成延迟后发的 511 会打断设备侧回放，
                        //所以回放只做本地节奏控制，不做延迟追帧
                        if (avChannel?.playMode != PlayMode.PLAY_BACK &&
                            arrLagViolationSince != 0L &&
                            now - arrLagViolationSince >= ARR_CATCHUP_SUSTAIN_MS &&
                            now - lastArrLagCatchUpAt >= ARR_CATCHUP_COOLDOWN_MS
                        ) {
                            lastArrLagCatchUpAt = now
                            arrLagViolationSince = 0L
                            d(
                                "arrival lag ${lastArrLagMs}ms sustained, (offset=$offset" +
                                        " base=$arrMinOffset queue=${queue.mSize}) → request I frame"
                            )
                            // 只请求 511，不动解码状态：
                            // 设备响应后会推新 I 帧，SDK 里滞留的旧数据由接收线程
                            // 全速读掉，比「清缓冲 + 断流数秒」温和得多。
                            avChannel?.requestCatchUp = true
                            arrMinOffsetAt = now
                            arrMinOffset = offset
                            lastArrLagMs = 0L
                        }
                        avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
                        decodedInWindow++

                        dispatcher.postFrameData(
                            avChannel?.mChannel ?: -1,
                            bmp,
                            mAvFrame.deviceCurrentTime
                        )
                        avChannel.lastFrame = bmp
                        lastPostedAt = SystemClock.uptimeMillis()
                    }

                    if (LocalRecordHelper.recording
                        && LocalRecordHelper.isRecordingOwner(avChannel)
                    ) {
                        LocalRecordHelper.recordVideoFrame(
                            _data,
                            avFrameSize,
                            mAvFrame.isIFrame(),
                            w,
                            h
                        )
                    }
                }

                AVFrame.MEDIA_CODEC_VIDEO_MJPEG -> {
                    val bmp = decodeMjpeg(frmData, avFrameSize)
                    if (bmp != null) {
                        avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
                        decodedInWindow++
                        dispatcher.postFrameData(
                            avChannel?.mChannel ?: -1,
                            bmp,
                            mAvFrame.deviceCurrentTime
                        )
                        avChannel.lastFrame = bmp
                    }

                    if (LocalRecordHelper.recording
                        && LocalRecordHelper.isRecordingOwner(avChannel)
                    ) {
                        LocalRecordHelper.recordVideoFrame(
                            _data,
                            avFrameSize,
                            true,
                            bmp?.width ?: 0,
                            bmp?.height ?: 0
                        )
                    }

                    // 解码与录像都已完成，尽早释放原始 JPEG 数据
                    mAvFrame.frmData = null
                }

                AVFrame.MEDIA_CODEC_VIDEO_MPEG4 -> {
                    if (!isMpeg4Init && frmData.size >= 27) {
                        val w = ((frmData[23].toInt() and 0xF) shl 9) or
                                ((frmData[24].toInt() and 0xFF) shl 1) or
                                ((frmData[25].toInt() and 0x80) shr 7)
                        val h = ((frmData[25].toInt() and 0x3F) shl 7) or
                                ((frmData[26].toInt() and 0xFE) shr 1)
                        d("mpeg4 init w=$w h=$h")
                        isMpeg4Init = true
                    }
                    if (isMpeg4Init) {
                        DecMpeg4.Decode(
                            frmData,
                            avFrameSize,
                            mpeg4OutBuf,
                            mpeg4OutSize,
                            mpeg4OutW,
                            mpeg4OutH
                        )
                    }
                }

                else -> {
                    // 其他 codec 暂不处理
                }
            }

            mAvFrame.frmData = null

            // ---- 1s 状态日志：观察延迟是在 SDK 缓存还是 App 队列里累积 ----
            val nowUp = SystemClock.uptimeMillis()
            if (nowUp - logAt >= 1000L) {
                val wallNow = System.currentTimeMillis()
                // 设备时间只有是 epoch 时间（已联网校时）时，差值才是真正的端到端延迟
                val endToEnd = if (mAvFrame.deviceCurrentTime > 1_500_000_000_000L) {
                    "${wallNow - mAvFrame.deviceCurrentTime}"
                } else {
                    "n/a"
                }
                d(
                    "decode fps=$decodedInWindow queue=${queue.mSize}" +
                            " lagMs=$lastSleepTime arrLagMs=$lastArrLagMs" +
                            " dropped=$droppedTotal" +
                            " frmNo=${mAvFrame.frmNo} devTime=${mAvFrame.deviceCurrentTime}" +
                            " localNow=$wallNow endToEnd=$endToEnd"
                )
                decodedInWindow = 0
                logAt = nowUp
            }

            // ---- 周期性兜底检查 ----
            // 只在「有积压 且 队列里确实存在可跳转的 I 帧」时才动作：
            // 队列为空说明数据还没到，丢帧/清缓存都追不回来；
            // 队列里没有 I 帧时丢帧只会让画面定格，不如继续正常解码。
            if (nowUp - lastLagCheckAt >= LAG_CHECK_INTERVAL_MS) {
                lastLagCheckAt = nowUp
                if (queue.mSize > MAX_VIDEO_BACKLOG_FRAMES) {
                    val dropped = queue.dropToLatestIFrame()
                    if (dropped > 0) {
                        droppedTotal += dropped
                        isWaitIFrame = true
                        d("periodic lag check: queue=${queue.mSize} lagMs=$lastSleepTime drop=$dropped → catch up")
                    }
                }
            }
        }
    }

    private fun ensureDecoder(codecId: Int): Boolean {
        if (multipDeviceDecoderVideoInfo != null) return true
        val createStart = SystemClock.uptimeMillis()
        e(VideoQualityTrace.prefix() + "ensureDecoder creating codec=$codecId")
        return runCatching {
            multipDeviceDecoderVideoInfo = MultiDeviceDecoder(
                avChannel?.camera?.uid ?: "",
                MultiDeviceDecoder.COLOR_FORMAT_RGBA,
                if (codecId == AVFrame.MEDIA_CODEC_VIDEO_H265) 1 else 0,
            )
            mVideoBuffer = ByteBuffer.allocateDirect(MAX_FRAMEBUF)
            mYuvData = ByteArray(MAX_FRAMEBUF)
            mArgbData = ByteArray(MAX_FRAMEBUF)
            e(
                VideoQualityTrace.prefix() +
                        "ensureDecoder created ok cost=${SystemClock.uptimeMillis() - createStart}ms"
            )
            true
        }.getOrElse {
            e("ensureDecoder fail codec=$codecId err=${it.message}", it)
            releaseDecoder()
            false
        }
    }

    private fun releaseDecoder() {
        e("releaseDecoder")
        runCatching { multipDeviceDecoderVideoInfo?.release() }.onFailure {
            e("releaseDecoder error", it)
        }
        multipDeviceDecoderVideoInfo = null
        mVideoBuffer?.clear()
        mVideoBuffer = null
        mYuvData = null
        mArgbData = null
    }

    /**
     * MJPEG 软解：先只读尺寸并按上限降采样，再用复用池 Bitmap 做 inBitmap 内存复用。
     *
     * 返回的 Bitmap 归调用方所有（来自 [FrameBitmapPool] 或新建），
     * 由 dispatcher 在切帧时归还复用池，调用方不要长时间持有。
     */
    private fun decodeMjpeg(data: ByteArray, size: Int): Bitmap? {
        if (size <= 0) return null

        val opts = BitmapFactory.Options()
        try {
            // 第一遍只读尺寸（不分配像素）
            opts.inJustDecodeBounds = true
            BitmapFactory.decodeByteArray(data, 0, size, opts)
            val srcW = opts.outWidth
            val srcH = opts.outHeight
            if (srcW <= 0 || srcH <= 0) return null

            // inSampleSize 只能是 2 的幂次：按上限算出最小降采样倍率
            var sample = 1
            while (srcW / sample > MAX_MJPEG_DECODE_WIDTH ||
                srcH / sample > MAX_MJPEG_DECODE_HEIGHT
            ) {
                sample *= 2
            }
            opts.inSampleSize = sample

            // 第二遍拿到采样后的精确输出尺寸，保证 inBitmap 尺寸完全匹配
            BitmapFactory.decodeByteArray(data, 0, size, opts)
            val outW = opts.outWidth
            val outH = opts.outHeight
            if (outW <= 0 || outH <= 0) return null

            val pooled = FrameBitmapPool.obtain(outW, outH)
            opts.inJustDecodeBounds = false
            opts.inBitmap = pooled

            return try {
                BitmapFactory.decodeByteArray(data, 0, size, opts) ?: run {
                    FrameBitmapPool.recycle(pooled)
                    null
                }
            } catch (ex: Exception) {
                // inBitmap 复用失败（ROM 实现差异等极少见）：归还后回退普通解码
                FrameBitmapPool.recycle(pooled)
                opts.inBitmap = null
                runCatching {
                    BitmapFactory.decodeByteArray(data, 0, size, opts)
                }.getOrNull()
            }
        } catch (ex: Exception) {
            e("decode mjpeg fail", ex)
            return null
        }
    }

    private fun cleanup() {
        e("stop decode cleanup")
        isRunning = false

        releaseDecoder()

        if (isMpeg4Init) {
            runCatching { DecMpeg4.UninitDecoder() }
            isMpeg4Init = false
        }

        avChannel?.VideoFrameQueue?.removeAll()

        // 停止解码后释放复用池，避免缓存帧长期占用内存
        FrameBitmapPool.clear()

        d("decode cleanup done")
        Handler(Looper.getMainLooper()).post { dispatcher.release() }
    }

    fun stop() {
        e("stop decode")
        isRunning = false
        scope?.cancel()
        scope = null
        runJob = null
    }

    fun setChangeVideoQuality(changeVideoQuality: Boolean) {
        Liotc.d("AvChannel", "changeQualityStopDecoderVideo: decode $changeVideoQuality")
        isChangeVideoQuality = changeVideoQuality
    }

    private fun d(msg: String) {
        vLog(TAG, "$msg uid[${avChannel?.uid}]")
    }

    private fun e(msg: String, t: Throwable? = null) {
        vErr(TAG, "$msg uid[${avChannel?.uid}] error=${t?.message} $msg")
    }
}

// ===========================================================================
// 录像帮助类（单路录像）
// ===========================================================================

internal object LocalRecordHelper {

    private val TAG = "LocalRecordHelper"
    private val mLocalRecord: LocalRecording by lazy { LocalRecording() }

    private var mContext: WeakReference<Context?>? = null
    private var mAvChannel: WeakReference<AVChannel?>? = null

    private var fileName: String? = null

    @Volatile
    internal var recording = false

    @Volatile
    private var startRecording = false

    @Volatile
    internal var canRecording = false

    private var mRecordJob: Job? = null
    private var runJob: Job? = null
    private var mRecordTime = 0

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    @Volatile
    private var isSetAudioEnvironment = false

    private var lastEnvSampleRate = -1
    private var lastEnvChannel = -1
    private var lastEnvDatabits = -1

    // 录像基准视频尺寸（第一帧实际解码尺寸）。切清晰度后若解码出的宽高与基准不一致，
    // 说明尺寸真的变了，应停止录像并通知上层；尺寸不变仅码率变化则继续录。
    private var recordWidth = 0
    private var recordHeight = 0
    private var stopByResolution = false

    // 录像中检测到尺寸变化时是否自动结束录像（由 Camera 传入，默认为开）。
    private var autoStopOnResolutionChange = true

    internal fun isRecordingOwner(avChannel: AVChannel?): Boolean {
        if (!recording || avChannel == null) return false
        return mAvChannel?.get() === avChannel
    }

    @Synchronized
    fun startRecord(
        context: Context?,
        name: String?,
        width: Int,
        height: Int,
        avChannel: AVChannel?,
        autoStopOnResolutionChange: Boolean = true,
        onResultCallback: OnResultCallback<RecordStatus>?
    ) {
        vLog("LocalRecord","startRecord 333")
        if (context == null) {
            d(TAG, "don't record because context is null")
            onResultCallback?.onResult(RecordStatus.CONTEXT_NULL)
            return
        }
        vLog("LocalRecord","startRecord 444")
        if (name.isNullOrEmpty()) {
            d(TAG, "don't record because file name is null [$name]")
            onResultCallback?.onResult(RecordStatus.FILE_NAME_ILLEGAL)
            return
        }
        vLog("LocalRecord","startRecord 555")
        if (avChannel == null || (avChannel.codeId != AVFrame.MEDIA_CODEC_VIDEO_H265
                    && avChannel.codeId != AVFrame.MEDIA_CODEC_VIDEO_H264
                    && avChannel.codeId != AVFrame.MEDIA_CODEC_VIDEO_MJPEG
                    && avChannel.codeId != AVFrame.MEDIA_CODEC_VIDEO_MPEG4)
        ) {
            d(TAG, "don't record because avChannel codec null [${avChannel?.codeId}]")
            onResultCallback?.onResult(RecordStatus.VIDEO_CODEC_NULL)
            return
        }
        vLog("LocalRecord","startRecord 666")
        if (recording) {
            d(TAG, "have a video recording, reject new one from uid[${avChannel.uid}]")
            onResultCallback?.onResult(RecordStatus.HAD_RECORDING)
            return
        }
        vLog("LocalRecord","startRecord 777")
        fileName = name
        mContext = WeakReference(context)
        mAvChannel = WeakReference(avChannel)

        recordWidth = 0
        recordHeight = 0
        stopByResolution = false
        this.autoStopOnResolutionChange = autoStopOnResolutionChange
        vLog("LocalRecord","startRecord 888 width:$width height:$height")
        startRecordInternal(
            if (width == 0) 1280 else width,
            if (height == 0) 720 else height,
            onResultCallback
        )
    }

    private fun startRecordInternal(
        width: Int,
        height: Int,
        onResultCallback: OnResultCallback<RecordStatus>?
    ) {
        vLog("LocalRecord","startRecord 999 width:$width height:$height")
        if (recording) {
            d(TAG, "have a video recording")
            onResultCallback?.onResult(RecordStatus.HAD_RECORDING)
            return
        }
        vLog("LocalRecord","startRecord 101010")
        val codeId = when (mAvChannel?.get()?.codeId) {
            AVFrame.MEDIA_CODEC_VIDEO_H264 -> AVFrame.MEDIA_CODEC_VIDEO_H264
            AVFrame.MEDIA_CODEC_VIDEO_H265 -> AVFrame.MEDIA_CODEC_VIDEO_H265
            AVFrame.MEDIA_CODEC_VIDEO_MJPEG -> AVFrame.MEDIA_CODEC_VIDEO_MJPEG
            AVFrame.MEDIA_CODEC_VIDEO_MPEG4 -> AVFrame.MEDIA_CODEC_VIDEO_MPEG4
            else -> null
        }
        vLog("LocalRecord","startRecord 111111111111")
        if (codeId == null) {
            onResultCallback?.onResult(RecordStatus.VIDEO_CODEC_NULL)
            return
        }
        vLog("LocalRecord","startRecord 1212121212")
        if (fileName.isNullOrEmpty()) {
            onResultCallback?.onResult(RecordStatus.FILE_NAME_ILLEGAL)
            return
        }
        vLog("LocalRecord","startRecord 13131313")
        isSetAudioEnvironment = false

        mRecordJob = scope.launch {
            try {
                recording = true
                vLog("LocalRecord","startRecord 141414")
                mAvChannel?.get()?.let { avChannel ->
                    avChannel.setAudioTrackStatus(mContext?.get(), avChannel.audioPlayStatus, true)
                }
                vLog("LocalRecord","startRecord 151515 codeId=${codeId}")
                if (codeId == AVFrame.MEDIA_CODEC_VIDEO_H265) {
                    var delayCount = 0
                    while (!canRecording && delayCount < 700) {
                        delay(5)
                        delayCount++
                    }
                }
                vLog("LocalRecord","startRecord 161616")
                if (recording && isActive) {
                    // startRecording 内部会 wait 音频环境(最长 1s)与第一个 I 帧
                    // (GOP 通常 1~2s)。这些阻塞 wait 不能落在 Main 线程，否则
                    // 点击录像的瞬间 UI 会卡 1~2 秒。移到 IO 线程等待，
                    // Main 立即返回，录像在 I 帧到达后照常开始。
                    withContext(Dispatchers.IO) {
                        mLocalRecord.setAutoStopOnResolutionChange(autoStopOnResolutionChange)
                        mLocalRecord.setRecorderVideoTrack(width, height)
                        mLocalRecord.startRecording(codeId, fileName, true)
                    }
                    vLog("LocalRecord","startRecord 171717")
                    startRecording = true
                    mRecordTime = 0

                    withContext(Dispatchers.Main) {
                        vLog("LocalRecord","startRecord 181818")
                        onResultCallback?.onResult(RecordStatus.RECORDING)
                        mAvChannel?.get()?.iavChannelStatus?.onAVChannelRecordStatus(
                            RecordStatus.RECORD_START,
                            fileName,
                            0
                        )
                        startRecordTime()
                    }
                }
            } catch (e: CancellationException) {
                d(TAG, "record job cancelled")
                vLog("LocalRecord","startRecord 0000 error=${e.message}")
            } catch (e: Exception) {
                e(TAG, "record job crashed ${e.message}")
                vLog("LocalRecord","startRecord error=${e.message}")
            }
        }
    }

    private fun startRecordTime() {
        if (runJob?.isActive == true) return
        runJob?.cancel()
        runJob = scope.launch {
            while (recording && isActive) {
                mAvChannel?.get()?.iavChannelStatus?.onAVChannelRecordStatus(
                    RecordStatus.RECORDING,
                    fileName,
                    mRecordTime++
                )
                delay(1000L)
            }
        }
    }

    internal fun setParseBuffer(data: ByteArray?) {
        if (!recording || data == null) return
        mLocalRecord.setParserBuffer(data)
    }

    internal fun recordVideoFrame(data: ByteArray?, size: Int, isIFrame: Boolean, width: Int, height: Int) {
        if (data == null || !recording) return

        // 切清晰度后若实际解码尺寸发生变化：
        // - 开关打开：停止录像并通知上层；
        // - 开关关闭：继续录，仅更新基准尺寸。
        // 尺寸不变（仅码率变化）继续录。宽高为 0 表示该帧尚未解出完整画面，跳过检测。
        if (width > 0 && height > 0) {
            if (recordWidth == 0 || recordHeight == 0) {
                recordWidth = width
                recordHeight = height
                d(TAG, "record video size init ${recordWidth}x$recordHeight")
            } else if (recordWidth != width || recordHeight != height) {
                if (autoStopOnResolutionChange) {
                    if (!stopByResolution) {
                        stopByResolution = true
                        e(TAG, "record video size changed ${recordWidth}x$recordHeight -> ${width}x$height, stop recording")
                        scope.launch { stopRecord() }
                    }
                    return
                } else {
                    d(TAG, "record video size changed ${recordWidth}x$recordHeight -> ${width}x$height, keep recording (auto stop disabled)")
                    recordWidth = width
                    recordHeight = height
                }
            }
        }

        // 底层按帧内 SPS 判定分辨率：变化时已丢弃该帧并返回是否需要停止录像。
        // 解码宽高可能滞后（切换首帧仍报旧尺寸），以该判定为准可避免新尺寸帧写入旧尺寸轨。
        if (mLocalRecord.recordVideoFrame(data, size, isIFrame)) {
            if (autoStopOnResolutionChange && !stopByResolution) {
                stopByResolution = true
                e(TAG, "native detected video size changed, stop recording")
                scope.launch { stopRecord() }
            }
        }
    }

    /** 当前通道切换清晰度：录像从下一个关键帧重新对齐，丢弃切换过渡帧。 */
    internal fun notifyVideoSwitch(channel: Int) {
        if (!recording) return
        if (mAvChannel?.get()?.mChannel != channel) return
        mLocalRecord.notifyVideoSwitch()
    }

    internal fun setAudioEnvironment(samplerate: Int, channel: Int, databits: Int) {
        if (!recording) return
        val unchanged = samplerate == lastEnvSampleRate &&
                channel == lastEnvChannel && databits == lastEnvDatabits
        // isSetAudioEnvironment 每次开始录像都会复位，但本对象的 lastEnv* 不会复位。
        // 若仅按"格式变化"判断，先看画面再点录像时格式没变，就会一直不设置，
        // 1s 后 LocalRecording 认为没有音频环境而不建音轨（录出的文件没有声音）。
        if (unchanged && isSetAudioEnvironment) return
        isSetAudioEnvironment = true
        lastEnvSampleRate = samplerate
        lastEnvChannel = channel
        lastEnvDatabits = databits
        mLocalRecord.setAudioEnvironment(samplerate, channel, databits)
    }

    internal fun recodeAudioFrame(data: ByteArray?, size: Int, length: Int) {
        if (data == null || !recording || data.size < size) return
        mLocalRecord.recodeAudioFrame(data, size, length)
    }

    @Synchronized
    internal fun stopRecord(avChannel: AVChannel? = null) {
        if (!recording && !startRecording) {
            d(TAG, "stopRecord ignored, not recording")
            return
        }

        val owner = mAvChannel?.get()
        if (avChannel != null && owner != null && avChannel !== owner) {
            d(TAG, "stopRecord ignored, uid[${avChannel.uid}] is not owner uid[${owner.uid}]")
            return
        }

        d(TAG, "stopRecord 111 uid[${owner?.uid}]")

        canRecording = false

        mRecordJob?.cancel()
        mRecordJob = null

        recording = false
        startRecording = false
        mLocalRecord.stopRecording()

        runJob?.cancel()
        runJob = null

        owner?.let {
            it.setAudioTrackStatus(mContext?.get(), it.audioPlayStatus, false)
        }

        owner?.iavChannelStatus?.onAVChannelRecordStatus(
            RecordStatus.RECORD_STOP,
            fileName,
            mRecordTime
        )

        mRecordTime = 0
        mContext?.clear()
        mContext = null
        mAvChannel?.clear()
        mAvChannel = null
        fileName = null
        isSetAudioEnvironment = false

        d(TAG, "stopRecord 222")
    }

    private fun d(tag: String, msg: String) {
        vLog(tag, msg)
    }

    private fun e(tag: String, msg: String) {
        vErr(tag, msg)
    }
}

// ===========================================================================
// 视频分辨率
// ===========================================================================

enum class VideoQuality(val value: Int) {
    FHD(1), HD(2), SD(3), SSD(4), SMOOTH(5)
}