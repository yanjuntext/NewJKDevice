//package com.tutk.IOTC.camera
//
//import android.content.Context
//import android.graphics.Bitmap
//import android.graphics.BitmapFactory
//import android.os.Handler
//import android.os.Looper
//import android.os.SystemClock
//import com.decoder.util.DecMpeg4
//import com.qxt.yuv420.LibyuvUtils
//import com.tutk.IOTC.*
//import com.tutk.IOTC.listener.OnResultCallback
//import com.tutk.IOTC.status.PlayMode
//import com.tutk.IOTC.status.RecordStatus
//import com.video.decode.MultiDeviceDecoder
//import kotlinx.coroutines.*
//import java.lang.ref.WeakReference
//import java.nio.ByteBuffer
//
//// ===========================================================================
//// 主线程视频回调分发器
//// ===========================================================================
//
//internal class MainThreadVideoDispatcher(
//    listener: IAVChannelListener?,
//    private val frameThrottleMs: Long = 0L
//) {
//    private val handler = Handler(Looper.getMainLooper())
//    private val listenerRef = WeakReference(listener)
//
//    private var pendingBitmap: Bitmap? = null
//    private var pendingDeviceTime: Long = 0L
//    private var pendingChannel: Int = -1
//    private var frameScheduled = false
//    private var lastFramePostAt = 0L
//
//    private val frameRunnable = Runnable {
//        frameScheduled = false
//        val bmp = pendingBitmap
//        val time = pendingDeviceTime
//        val ch = pendingChannel
//        pendingBitmap = null
//        if (bmp != null) {
//            lastFramePostAt = SystemClock.uptimeMillis()
//            val l = listenerRef.get() ?: return@Runnable
//            l.onAVChannelReceiverFrameData(ch, bmp)
//            l.onAVChannelReceiverFrameData(ch, bmp, time)
//        }
//    }
//
//    fun postFrameData(channel: Int, bitmap: Bitmap?, deviceTime: Long) {
//        if (bitmap == null) return
//        pendingBitmap = bitmap
//        pendingDeviceTime = deviceTime
//        pendingChannel = channel
//        if (frameScheduled) return
//        val now = SystemClock.uptimeMillis()
//        if (frameThrottleMs > 0 && now - lastFramePostAt < frameThrottleMs) {
//            handler.postDelayed(frameRunnable, frameThrottleMs - (now - lastFramePostAt))
//        } else {
//            handler.post(frameRunnable)
//        }
//        frameScheduled = true
//    }
//
//    fun postFrameInfo(
//        channel: Int,
//        bitRate: Int,
//        frameRate: Int,
//        onlineNm: Int,
//        frameCount: Int,
//        incompleteFrameCount: Int
//    ) {
//        handler.post {
//            listenerRef.get()?.onAVChannelReceiverFrameInfo(
//                channel, bitRate, frameRate, onlineNm, frameCount, incompleteFrameCount
//            )
//        }
//    }
//
//    fun postFrameDataTime(deviceTime: Long) {
//        handler.post { listenerRef.get()?.onAVChannelReceiverFrameDataTime(deviceTime) }
//    }
//
//    fun postExtraInfo(channel: Int, type: Int, value: Int, extra: Int) {
//        handler.post {
//            listenerRef.get()?.onAVChannelReceiveExtraInfo(channel, type, value, extra)
//        }
//    }
//
//    fun release() {
//        handler.removeCallbacksAndMessages(null)
//        pendingBitmap = null
//        frameScheduled = false
//        pendingChannel = -1
//    }
//}
//
//// ===========================================================================
//// 视频数据
//// ===========================================================================
//
//data class RecvVideoInfo(
//    val eventType: Int,
//    val recvFrame: Int = 0,
//    val dispFrame: Int = 0,
//    val bitRate: Int = 0,
//    val frameRate: Int = 0,
//    val onlineNm: Int = 0,
//    val frameCount: Int = 0,
//    val incompleteFrameCount: Int = 0,
//    val bitmap: Bitmap? = null,
//    val deviceTime: Long = 0L,
//)
//
//// ===========================================================================
//// 视频数据接收
//// ===========================================================================
//
///**
// * 视频数据接收 Job。
// *
// * 修复点（相对上一版）：
// * - 新增 [isWaitFirstIFrame]：首帧必须是 I 帧才入队，非 I 帧直接丢弃。
// *   这保证 [DecodeVideoJob] 拿到的第一帧一定是 I 帧，避免首帧 P 帧送 native
// *   导致“前几秒黑屏”。
// * - 其余保持 scope + MainThreadVideoDispatcher 结构。
// */
//class RecvVideoJob(
//    val avChannel: AVChannel?,
//    @Volatile var isRunning: Boolean = false,
//    iavChannelStatus: IAVChannelListener?
//) {
//
//    private val TAG = "RecvVideoJob"
//
//    private val dispatcher = MainThreadVideoDispatcher(iavChannelStatus)
//
//    @Volatile
//    private var mSID = -1
//
//    private var mNoFramIndex = 0
//    private var isFirstIFrame = true
//    private var isFirstRecording = false
//
//    /** 首帧 I 帧过滤：true 时只放行 I 帧入队，P 帧丢弃 */
//    private var isWaitFirstIFrame = true
//
//    @Volatile
//    private var isChangeVideoQuality = false
//
//    private var scope: CoroutineScope? = null
//    private var runJob: Job? = null
//
//    fun setSid(sid: Int) {
//        mSID = sid
//    }
//
//    private fun getAvIndex() = avChannel?.mAvIndex ?: -1
//
//    private fun requestIFrame() {
//        if (isRunning && getAvIndex() >= 0) {
//            d("发送511命令")
//            avChannel?.IOCtrlQueue?.Enqueue(
//                getAvIndex(),
//                511,
//                Packet.intToByteArray_Little(0)
//            )
//        }
//    }
//
//    fun start() {
//        isRunning = true
//        if (runJob?.isActive == true) {
//            d("RecvVideoJob is Running,not rerun")
//            return
//        }
//        isChangeVideoQuality = false
//
//        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
//        scope = newScope
//        runJob = newScope.launch {
//            try {
//                receiveLoop()
//            } catch (e: CancellationException) {
//                d("recv cancelled")
//            } catch (e: Exception) {
//                e("recv loop crashed", e)
//            } finally {
//                cleanup()
//            }
//        }
//    }
//
//    private suspend fun receiveLoop() {
//        avChannel?.refreshSid()
//        while (isRunning && currentCoroutineContext().isActive
//            && (mSID < 0 || getAvIndex() < 0 || mSID == IOTC_CONNECT_ING)
//        ) {
//            avChannel?.refreshSid()
//            delay(100)
//        }
//        if (!currentCoroutineContext().isActive || !isRunning) return
//
//        isFirstIFrame = true
//        isWaitFirstIFrame = true          // 重置首帧 I 帧过滤
//        avChannel?.videoBPS = 0
//
//        val buf = ByteArray(MAX_BUF_SIZE)
//        val pFrmInfoBuf = ByteArray(24)
//        val pFrmNo = IntArray(1)
//        var nCodecId = 0
//        var nFrmCount = 0
//        var nIncompleteFrmCount = 0
//        var nOnlineNumber = 0
//        var nPrevFrmNo: Long = -1L
//        var nLastTimeStamp = System.currentTimeMillis()
//
//        val outBufSize = IntArray(1)
//        val outFrmSize = IntArray(1)
//        val outFrmInfoBufSize = IntArray(1)
//
//        d("start: RecvVideoJob start")
//
//        mNoFramIndex = 0
//
//        if (isRunning && getAvIndex() >= 0) {
//            d("发送511命令")
//            avChannel?.IOCtrlQueue?.Enqueue(
//                getAvIndex(),
//                511,
//                Packet.intToByteArray_Little(0)
//            )
//        }
//
//        dispatcher.postExtraInfo(
//            avChannel?.mChannel ?: -1,
//            Camera.EXTRA_EVENT_HAD_CLEAN_VIDEOBUF,
//            0,
//            0
//        )
//
//        while (isRunning && currentCoroutineContext().isActive) {
//            avChannel?.refreshSid()
//            if (mSID < 0 || getAvIndex() < 0) {
//                delay(32)
//                continue
//            }
//
//            if (System.currentTimeMillis() - nLastTimeStamp > 1000L) {
//                nLastTimeStamp = System.currentTimeMillis()
//                dispatcher.postFrameInfo(
//                    avChannel?.mChannel ?: -1,
//                    ((avChannel?.audioBPS ?: 0) + (avChannel?.videoBPS ?: 0)) * 8 / 1024,
//                    avChannel?.videoFPS ?: 0,
//                    nOnlineNumber,
//                    nFrmCount,
//                    nIncompleteFrmCount
//                )
//                avChannel?.videoFPS = 0
//                avChannel?.videoBPS = 0
//            }
//
//            val nReadSize = AVAPIs.avRecvFrameData2(
//                getAvIndex(), buf, buf.size, outBufSize, outFrmSize, pFrmInfoBuf,
//                pFrmInfoBuf.size, outFrmInfoBufSize, pFrmNo
//            )
//            d("camera video data nReadSize=[$nReadSize],running[$isRunning]")
//
//            when {
//                nReadSize >= 0 -> {
//                    i("RecvVideoJob recv frame")
//                    avChannel?.videoBPS = (avChannel?.videoBPS ?: 0) + outBufSize[0]
//                    nFrmCount++
//
//                    val framData = ByteArray(nReadSize)
//                    System.arraycopy(buf, 0, framData, 0, nReadSize)
//
//                    val fram = AVFrame(
//                        pFrmNo[0].toLong(),
//                        AVFrame.FRM_STATE_COMPLETE,
//                        pFrmInfoBuf,
//                        framData,
//                        nReadSize,
//                        avChannel?.playMode?.value ?: PlayMode.PLAY_LIVE.value
//                    )
//                    dispatcher.postFrameDataTime(fram.deviceCurrentTime)
//                    avChannel?.codeId = fram.codec_id.toInt()
//                    nCodecId = fram.codec_id.toInt()
//
//                    if (!fram.isIFrame() && LocalRecordHelper.recording
//                        && !isFirstRecording && nCodecId != AVFrame.MEDIA_CODEC_VIDEO_MJPEG
//                    ) {
//                        isFirstRecording = true
//                        requestIFrame()
//                    }
//                    if (nCodecId == AVFrame.MEDIA_CODEC_VIDEO_MJPEG
//                        && !isFirstRecording && LocalRecordHelper.recording
//                    ) {
//                        isFirstIFrame = true
//                    }
//
//                    if ((fram.isIFrame() || nCodecId == AVFrame.MEDIA_CODEC_VIDEO_MJPEG)
//                        && LocalRecordHelper.recording
//                    ) {
//                        if (LocalRecordHelper.isRecordingOwner(avChannel)) {
//                            LocalRecordHelper.setParseBuffer(fram.frmData)
//                            LocalRecordHelper.canRecording = true
//                        }
//                    }
//
//                    if (!LocalRecordHelper.recording) {
//                        isFirstRecording = false
//                    }
//
//                    nOnlineNumber = fram.onlineNum.toInt()
//
//                    val currFrmNo = pFrmNo[0].toLong()
//
//                    when (nCodecId) {
//                        AVFrame.MEDIA_CODEC_VIDEO_H264,
//                        AVFrame.MEDIA_CODEC_VIDEO_H265 -> {
//                            if (fram.isIFrame()) {
//                                mNoFramIndex = -1
//                            }
//
//                            // ★ 首帧 I 帧过滤：
//                            // 启动后收到的第一个视频帧必须是 I 帧才入队，
//                            // 否则丢弃，直到 I 帧到来。这保证 DecodeVideoJob
//                            // 拿到的第一帧一定是 I 帧，避免首帧 P 帧送 native
//                            // 导致“前几秒黑屏”。
//                            if (isWaitFirstIFrame) {
//                                if (fram.isIFrame()) {
//                                    isWaitFirstIFrame = false
//                                    nPrevFrmNo = currFrmNo
//                                    avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
//                                    avChannel?.VideoFrameQueue?.addLast(fram)
//                                    d("first I frame arrived, frmNo=$currFrmNo")
//                                } else {
//                                    d("wait first I frame, drop P frame frmNo=$currFrmNo")
//                                }
//                            } else {
//                                val isContinuous = currFrmNo == nPrevFrmNo + 1 ||
//                                        (nPrevFrmNo == 0xFFFFFFFL && currFrmNo == 0L)
//                                if (fram.isIFrame() || isContinuous) {
//                                    nPrevFrmNo = currFrmNo
//                                    avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
//                                    avChannel?.VideoFrameQueue?.addLast(fram)
//                                }
//                            }
//                        }
//
//                        AVFrame.MEDIA_CODEC_VIDEO_MPEG4 -> {
//                            if (fram.isIFrame() && isFirstIFrame) {
//                                avChannel?.IOCtrlQueue?.Enqueue(
//                                    getAvIndex(),
//                                    4098,
//                                    AVIOCTRLDEFs.receiveFirstIFrame(
//                                        avChannel.mChannel, 0
//                                    )
//                                )
//                                isFirstIFrame = false
//                            }
//
//                            if (isWaitFirstIFrame) {
//                                if (fram.isIFrame()) {
//                                    isWaitFirstIFrame = false
//                                    nPrevFrmNo = currFrmNo
//                                    avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
//                                    avChannel?.VideoFrameQueue?.addLast(fram)
//                                }
//                            } else {
//                                val isContinuous = currFrmNo == nPrevFrmNo + 1 ||
//                                        (nPrevFrmNo == 0xFFFFFFFL && currFrmNo == 0L)
//                                if (fram.isIFrame() || isContinuous) {
//                                    nPrevFrmNo = currFrmNo
//                                    avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
//                                    avChannel?.VideoFrameQueue?.addLast(fram)
//                                }
//                            }
//                        }
//
//                        AVFrame.MEDIA_CODEC_VIDEO_MJPEG -> {
//                            // MJPEG 每帧独立，不需要 I 帧过滤
//                            isWaitFirstIFrame = false
//                            if (LocalRecordHelper.recording
//                                && LocalRecordHelper.isRecordingOwner(avChannel)
//                            ) {
//                                LocalRecordHelper.recordVideoFrame(
//                                    fram.frmData,
//                                    fram.frmSize,
//                                    true
//                                )
//                            }
//                            try {
//                                val bmp = BitmapFactory.decodeByteArray(
//                                    framData, 0, nReadSize
//                                )
//                                dispatcher.postFrameData(
//                                    avChannel?.mChannel ?: -1,
//                                    bmp,
//                                    fram.deviceCurrentTime
//                                )
//                                avChannel?.lastFrame = bmp
//                            } catch (e: Exception) {
//                                e("decode mjpeg fail", e)
//                            }
//                            delay(32L)
//                        }
//                    }
//                }
//
//                nReadSize == AVAPIs.AV_ER_SESSION_CLOSE_BY_REMOTE
//                        || nReadSize == AVAPIs.AV_ER_REMOTE_TIMEOUT_DISCONNECT -> {
//                    d("session closed nReadSize=[$nReadSize]")
//                }
//
//                nReadSize == AVAPIs.AV_ER_DATA_NOREADY -> {
//                    delay(32)
//                    if (mNoFramIndex >= 0) {
//                        mNoFramIndex++
//                        if (mNoFramIndex >= 35) {
//                            if (isRunning && getAvIndex() >= 0 && mSID >= 0
//                                && nCodecId != AVFrame.MEDIA_CODEC_VIDEO_MJPEG
//                            ) {
//                                avChannel?.IOCtrlQueue?.Enqueue(
//                                    getAvIndex(), 511,
//                                    Packet.intToByteArray_Little(0)
//                                )
//                            }
//                            mNoFramIndex = 0
//                        }
//                    }
//                }
//
//                nReadSize == AVAPIs.AV_ER_MEM_INSUFF
//                        || nReadSize == AVAPIs.AV_ER_LOSED_THIS_FRAME -> {
//                    mNoFramIndex = 0
//                    nFrmCount++
//                    nIncompleteFrmCount++
//                }
//
//                nReadSize == AVAPIs.AV_ER_INCOMPLETE_FRAME -> {
//                    mNoFramIndex = 0
//                    nFrmCount++
//                    avChannel?.videoBPS = (avChannel?.videoBPS ?: 0) + outBufSize[0]
//
//                    if (outFrmInfoBufSize[0] == 0
//                        || outFrmSize[0] != outBufSize[0]
//                        || pFrmInfoBuf[2].toInt() == 0
//                    ) {
//                        nIncompleteFrmCount++
//                    } else {
//                        val _framData = ByteArray(outFrmSize[0])
//                        System.arraycopy(buf, 0, _framData, 0, outFrmSize[0])
//                        nCodecId = Packet.byteArrayToShort_Little(pFrmInfoBuf, 0).toInt()
//
//                        when (nCodecId) {
//                            AVFrame.MEDIA_CODEC_VIDEO_MJPEG,
//                            AVFrame.MEDIA_CODEC_VIDEO_MPEG4 -> {
//                                nIncompleteFrmCount++
//                            }
//
//                            AVFrame.MEDIA_CODEC_VIDEO_H264,
//                            AVFrame.MEDIA_CODEC_VIDEO_H265 -> {
//                                val frame = AVFrame(
//                                    pFrmNo[0].toLong(),
//                                    AVFrame.FRM_STATE_COMPLETE,
//                                    pFrmInfoBuf,
//                                    _framData,
//                                    outFrmSize[0],
//                                    avChannel?.playMode?.value
//                                        ?: PlayMode.PLAY_LIVE.value
//                                )
//                                val currFrmNo = pFrmNo[0].toLong()
//
//                                if (isWaitFirstIFrame) {
//                                    if (frame.isIFrame()) {
//                                        isWaitFirstIFrame = false
//                                        nPrevFrmNo = currFrmNo
//                                        avChannel?.VideoFrameQueue?.addLast(frame)
//                                    }
//                                } else {
//                                    val isContinuous = currFrmNo == nPrevFrmNo + 1 ||
//                                            (nPrevFrmNo == 0xFFFFFFFL && currFrmNo == 0L)
//                                    if (frame.isIFrame() || isContinuous) {
//                                        nPrevFrmNo = currFrmNo
//                                        avChannel?.VideoFrameQueue?.addLast(frame)
//                                    } else {
//                                        nIncompleteFrmCount++
//                                    }
//                                }
//                            }
//                        }
//                    }
//                }
//            }
//        }
//    }
//
//    private fun cleanup() {
//        d("recv cleanup")
//        isRunning = false
//
//        avChannel?.VideoFrameQueue?.removeAll()
//        if (mSID >= 0 && getAvIndex() >= 0) {
//            avChannel?.IOCtrlQueue?.Enqueue(
//                getAvIndex(),
//                767,
//                Packet.intToByteArray_Little(0)
//            )
//            AVAPIs.avClientCleanLocalVideoBuf(getAvIndex())
//        }
//
//        d("recv cleanup done")
//        Handler(Looper.getMainLooper()).post { dispatcher.release() }
//    }
//
//    fun stop() {
//        isRunning = false
//        scope?.cancel()
//        scope = null
//        runJob = null
//    }
//
//    fun setChangeVideoQuality(changeVideoQuality: Boolean) {
//        Liotc.d("AvChannel", "changeQualityStopDecoderVideo: recv $changeVideoQuality")
//        isChangeVideoQuality = changeVideoQuality
//    }
//
//    private fun d(msg: String) {
//        Liotc.d(TAG, "$msg uid[${avChannel?.uid}]")
//    }
//
//    private fun i(msg: String) {
//        Liotc.i(TAG, "$msg uid[${avChannel?.uid}]")
//    }
//
//    private fun e(msg: String, t: Throwable? = null) {
//        Liotc.e(TAG, "$msg uid[${avChannel?.uid}] error=${t?.message}")
//    }
//}
//
//// ===========================================================================
//// 视频数据解析
//// ===========================================================================
//
//internal class DecoderVideoInfo(val bitmap: Bitmap?, val time: Long)
//
///**
// * 视频数据解析 Job。
// *
// * 修复点（相对上一版）：
// * - [isWaitIFrame] 初始为 true：首帧必须是 I 帧才送 native，
// *   即使 RecvVideoJob 首帧过滤漏了，这里也能兜底丢弃 P 帧。
// * - decode pts：直播传 0（native 用 AV_NOPTS_VALUE），回放传 timestamp。
// */
//class DecodeVideoJob(
//    val avChannel: AVChannel?,
//    @Volatile var isRunning: Boolean = false,
//    iavChannelStatus: IAVChannelListener?,
//    var withYuv: Boolean = false
//) {
//
//    private var mContext: WeakReference<Context?>? = null
//
//    private val TAG = "DecodeVideoJob"
//
//    private val dispatcher = MainThreadVideoDispatcher(iavChannelStatus)
//
//    private var multipDeviceDecoderVideoInfo: MultiDeviceDecoder? = null
//    private var mVideoBuffer: ByteBuffer? = null
//    private var mYuvData: ByteArray? = null
//    private var mArgbData: ByteArray? = null
//
//    private var scope: CoroutineScope? = null
//    private var runJob: Job? = null
//
//    private var ratation = 0
//
//    @Volatile
//    private var isChangeVideoQuality = false
//
//    private var isMpeg4Init = false
//    private val mpeg4OutBuf: ByteArray = ByteArray(MAX_FRAMEBUF)
//    private val mpeg4OutSize = IntArray(1)
//    private val mpeg4OutW = IntArray(1)
//    private val mpeg4OutH = IntArray(1)
//
//    fun setRatation(ratation: Int) {
//        this.ratation = ratation
//    }
//
//    fun start(context: Context?) {
//        if (context == null) return
//        mContext = WeakReference(context)
//
//        if (isRunning) {
//            d("DecodeVideoJob is Running,not rerun")
//            return
//        }
//
//        isRunning = true
//        isChangeVideoQuality = false
//        avChannel?.videoFPS = 0
//
//        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
//        scope = newScope
//        runJob = newScope.launch {
//            try {
//                decodeLoop()
//            } catch (e: CancellationException) {
//                d("decode cancelled")
//            } catch (e: Exception) {
//                e("decode loop crashed", e)
//            } finally {
//                cleanup()
//            }
//        }
//    }
//
//    private suspend fun decodeLoop() {
//        var lastIFrameSize = -1
//
//        avChannel?.refreshSid()
//        avChannel?.lastAudioPlaybackTimeStamp = -1
//
//        var firstTimeStampFromDevice = 0L
//        var firstTimeStampFromLocal = 0L
//        var sleepTime = 0L
//        var t1 = 0L
//        var lastFrameTimeStamp = 0L
//        var delayTime = 0L
//
//        // ★ 首帧必须是 I 帧：初始 true，丢弃首帧 P 帧，直到 I 帧
//        var isWaitIFrame = true
//
//        while (isRunning && currentCoroutineContext().isActive) {
//            avChannel?.refreshSid()
//
//            if (isChangeVideoQuality) {
//                d("changeQuality: destroy decoder")
//                releaseDecoder()
//                isChangeVideoQuality = false
//                lastIFrameSize = -1
//                isWaitIFrame = true
//                continue
//            }
//
//            val queue = avChannel?.VideoFrameQueue ?: return
//            if (queue.mSize <= 0) {
//                delay(4L)
//                continue
//            }
//
//            val mAvFrame = queue.removeHead() ?: run {
//                delay(4L)
//                null
//            } ?: continue
//
//            if (isWaitIFrame && !mAvFrame.isIFrame()) {
//                delay(10L)
//                mAvFrame.frmData = null
//                continue
//            }
//            isWaitIFrame = false
//
//            val avFrameSize = mAvFrame.frmSize
//            d("i=${mAvFrame.isIFrame()} w=${mAvFrame.videoWidth} h=${mAvFrame.videoHeight} q=${queue.mSize}")
//
//            if (queue.mSize > 0 && delayTime > 2000) {
//                queue.isDroping = true
//
//                val firstFrame = queue.removeHead()
//                if (firstFrame == null) {
//                    mAvFrame.frmData = null
//                    continue
//                }
//                avChannel?.lastAudioPlaybackTimeStamp = firstFrame.timestamp
//                var skipTime = firstFrame.timestamp - lastFrameTimeStamp
//                lastFrameTimeStamp = firstFrame.timestamp.toLong()
//
//                var droppedCount = 0
//                val maxDropPerRound = 300
//
//                while (currentCoroutineContext().isActive) {
//                    yield()
//
//                    val next = queue.removeHeadIfNotIFrame() ?: break
//
//                    skipTime += (next.timestamp - lastFrameTimeStamp)
//                    d("drop frame skip=${next.timestamp - lastFrameTimeStamp} total=$skipTime frmNo=${next.frmNo}")
//                    lastFrameTimeStamp = next.timestamp.toLong()
//
//                    if (++droppedCount >= maxDropPerRound) {
//                        isWaitIFrame = true
//                        break
//                    }
//                }
//
//                queue.isDroping = false
//                isWaitIFrame = true
//                delayTime -= skipTime
//
//                mAvFrame.frmData = null
//                continue
//            }
//
//            if (avFrameSize <= 0) {
//                mAvFrame.frmData = null
//                continue
//            }
//
//            val frmData = mAvFrame.frmData
//            if (frmData == null || frmData.size < avFrameSize) {
//                mAvFrame.frmData = null
//                continue
//            }
//
//            val _data = ByteArray(avFrameSize)
//            System.arraycopy(frmData, 0, _data, 0, avFrameSize)
//
//            avChannel?.lastAudioPlaybackTimeStamp = mAvFrame.timestamp
//
//            if (mAvFrame.isIFrame()) {
//                if (lastIFrameSize < 0) {
//                    lastIFrameSize = mAvFrame.frmSize
//                } else if (lastIFrameSize * 2 < mAvFrame.frmSize
//                    || mAvFrame.frmSize * 2 < lastIFrameSize
//                ) {
//                    d("change I Frame last=$lastIFrameSize cur=${mAvFrame.frmSize}")
//                    releaseDecoder()
//                }
//                lastIFrameSize = mAvFrame.frmSize
//            }
//
//            val codecId = mAvFrame.codec_id.toInt()
//            when (codecId) {
//                AVFrame.MEDIA_CODEC_VIDEO_H264,
//                AVFrame.MEDIA_CODEC_VIDEO_H265 -> {
//                    if (!ensureDecoder(codecId)) {
//                        mAvFrame.frmData = null
//                        continue
//                    }
//
//                    mVideoBuffer?.clear()
//                    if (avFrameSize < MAX_FRAMEBUF) {
//                        mVideoBuffer?.put(frmData, 0, avFrameSize)
//                    }
//                    mVideoBuffer?.flip()
//
//                    // 直播传 0（native 用 AV_NOPTS_VALUE），回放传真实 timestamp
//                    val pts = if (avChannel.playMode == PlayMode.PLAY_BACK) {
//                        mAvFrame.timestamp.toLong()
//                    } else {
//                        0L
//                    }
//
//                    val decodeResult = if (withYuv) {
//                        mVideoBuffer?.let { b ->
//                            multipDeviceDecoderVideoInfo?.decode(b, avFrameSize, pts, mYuvData)
//                        } ?: -1
//                    } else {
//                        mVideoBuffer?.let { b ->
//                            multipDeviceDecoderVideoInfo?.decode(b, avFrameSize, pts)
//                        } ?: -1
//                    }
//
//                    val w = multipDeviceDecoderVideoInfo?.getWidth() ?: 0
//                    val h = multipDeviceDecoderVideoInfo?.getHeight() ?: 0
//                    e("decode w=${w} h=${h} result=${decodeResult} iF=${mAvFrame.isIFrame()}")
//
//                    if (w > 0 && h > 0 && decodeResult >= 0) {
//                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
//                        if (withYuv) {
//                            LibyuvUtils.I420ToRGBA(mYuvData, mArgbData, w, h)
//                            val wrap = ByteBuffer.wrap(mArgbData)
//                            wrap.rewind()
//                            wrap.position(0)
//                            bmp.copyPixelsFromBuffer(wrap)
//                        } else if (w * h * 4 <= MAX_FRAMEBUF) {
//                            multipDeviceDecoderVideoInfo?.getRgbFullBuffer()?.let { b ->
//                                b.rewind()
//                                bmp.copyPixelsFromBuffer(b)
//                            }
//                        }
//
//                        if (firstTimeStampFromDevice != 0L && firstTimeStampFromLocal != 0L) {
//                            val l = System.currentTimeMillis() - t1
//                            sleepTime = firstTimeStampFromLocal +
//                                    (mAvFrame.timestamp - firstTimeStampFromDevice) - l
//                            delayTime = -sleepTime
//
//                            if (sleepTime >= 0) {
//                                if (mAvFrame.timestamp - lastFrameTimeStamp > 500L) {
//                                    firstTimeStampFromDevice = mAvFrame.timestamp.toLong()
//                                    firstTimeStampFromLocal = l
//                                    if (sleepTime > 1000) sleepTime = 33
//                                }
//                                if (sleepTime > 1000) sleepTime = 1000
//                                delay(sleepTime)
//                            }
//                            lastFrameTimeStamp = mAvFrame.timestamp.toLong()
//                        } else {
//                            firstTimeStampFromDevice = mAvFrame.timestamp.toLong()
//                            firstTimeStampFromLocal = System.currentTimeMillis()
//                        }
//
//                        avChannel?.videoFPS = (avChannel?.videoFPS ?: 0) + 1
//
//                        dispatcher.postFrameData(
//                            avChannel?.mChannel ?: -1,
//                            bmp,
//                            mAvFrame.deviceCurrentTime
//                        )
//                        avChannel.lastFrame = bmp
//                    }
//
//                    if (LocalRecordHelper.recording
//                        && LocalRecordHelper.isRecordingOwner(avChannel)
//                    ) {
//                        LocalRecordHelper.recordVideoFrame(
//                            _data,
//                            avFrameSize,
//                            mAvFrame.isIFrame()
//                        )
//                    }
//                }
//
//                AVFrame.MEDIA_CODEC_VIDEO_MPEG4 -> {
//                    if (!isMpeg4Init && frmData.size >= 27) {
//                        val w = ((frmData[23].toInt() and 0xF) shl 9) or
//                                ((frmData[24].toInt() and 0xFF) shl 1) or
//                                ((frmData[25].toInt() and 0x80) shr 7)
//                        val h = ((frmData[25].toInt() and 0x3F) shl 7) or
//                                ((frmData[26].toInt() and 0xFE) shr 1)
//                        d("mpeg4 init w=$w h=$h")
//                        isMpeg4Init = true
//                    }
//                    if (isMpeg4Init) {
//                        DecMpeg4.Decode(
//                            frmData,
//                            avFrameSize,
//                            mpeg4OutBuf,
//                            mpeg4OutSize,
//                            mpeg4OutW,
//                            mpeg4OutH
//                        )
//                    }
//                }
//
//                else -> {
//                    // 其他 codec 暂不处理
//                }
//            }
//
//            mAvFrame.frmData = null
//        }
//    }
//
//    private fun ensureDecoder(codecId: Int): Boolean {
//        if (multipDeviceDecoderVideoInfo != null) return true
//        e("ensureDecoder creating codec=$codecId")
//        return runCatching {
//            multipDeviceDecoderVideoInfo = MultiDeviceDecoder(
//                avChannel?.camera?.uid ?: "",
//                MultiDeviceDecoder.COLOR_FORMAT_RGBA,
//                if (codecId == AVFrame.MEDIA_CODEC_VIDEO_H265) 1 else 0,
//                false
//            )
//            mVideoBuffer = ByteBuffer.allocateDirect(MAX_FRAMEBUF)
//            mYuvData = ByteArray(MAX_FRAMEBUF)
//            mArgbData = ByteArray(MAX_FRAMEBUF)
//            e("ensureDecoder created ok")
//            true
//        }.getOrElse {
//            e("ensureDecoder fail codec=$codecId err=${it.message}", it)
//            releaseDecoder()
//            false
//        }
//    }
//
//    private fun releaseDecoder() {
//        e("releaseDecoder")
//        runCatching { multipDeviceDecoderVideoInfo?.release() }.onFailure {
//            e("releaseDecoder error", it)
//        }
//        multipDeviceDecoderVideoInfo = null
//        mVideoBuffer?.clear()
//        mVideoBuffer = null
//        mYuvData = null
//        mArgbData = null
//    }
//
//    private fun cleanup() {
//        e("stop decode cleanup")
//        isRunning = false
//
//        releaseDecoder()
//
//        if (isMpeg4Init) {
//            runCatching { DecMpeg4.UninitDecoder() }
//            isMpeg4Init = false
//        }
//
//        avChannel?.VideoFrameQueue?.removeAll()
//
//        d("decode cleanup done")
//        Handler(Looper.getMainLooper()).post { dispatcher.release() }
//    }
//
//    fun stop() {
//        e("stop decode")
//        isRunning = false
//        scope?.cancel()
//        scope = null
//        runJob = null
//    }
//
//    fun setChangeVideoQuality(changeVideoQuality: Boolean) {
//        Liotc.d("AvChannel", "changeQualityStopDecoderVideo: decode $changeVideoQuality")
//        isChangeVideoQuality = changeVideoQuality
//    }
//
//    private fun d(msg: String) {
//        Liotc.d(TAG, "$msg uid[${avChannel?.uid}]")
//    }
//
//    private fun e(msg: String, t: Throwable? = null) {
//        Liotc.e(TAG, "$msg uid[${avChannel?.uid}] error=${t?.message}")
//    }
//}
//
//// ===========================================================================
//// 录像帮助类（单路录像）
//// ===========================================================================
//
//internal object LocalRecordHelper {
//
//    private val TAG = "LocalRecordHelper"
//    private val mLocalRecord: LocalRecording by lazy { LocalRecording() }
//
//    private var mContext: WeakReference<Context?>? = null
//    private var mAvChannel: WeakReference<AVChannel?>? = null
//
//    private var fileName: String? = null
//
//    @Volatile
//    internal var recording = false
//
//    @Volatile
//    private var startRecording = false
//
//    @Volatile
//    internal var canRecording = false
//
//    private var mRecordJob: Job? = null
//    private var runJob: Job? = null
//    private var mRecordTime = 0
//
//    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
//
//    @Volatile
//    private var isSetAudioEnvironment = false
//
//    internal fun isRecordingOwner(avChannel: AVChannel?): Boolean {
//        if (!recording || avChannel == null) return false
//        return mAvChannel?.get() === avChannel
//    }
//
//    @Synchronized
//    fun startRecord(
//        context: Context?,
//        name: String?,
//        width: Int,
//        height: Int,
//        avChannel: AVChannel?,
//        onResultCallback: OnResultCallback<RecordStatus>?
//    ) {
//        if (context == null) {
//            d(TAG, "don't record because context is null")
//            onResultCallback?.onResult(RecordStatus.CONTEXT_NULL)
//            return
//        }
//
//        if (name.isNullOrEmpty()) {
//            d(TAG, "don't record because file name is null [$name]")
//            onResultCallback?.onResult(RecordStatus.FILE_NAME_ILLEGAL)
//            return
//        }
//
//        if (avChannel == null || (avChannel.codeId != AVFrame.MEDIA_CODEC_VIDEO_H265
//                    && avChannel.codeId != AVFrame.MEDIA_CODEC_VIDEO_H264
//                    && avChannel.codeId != AVFrame.MEDIA_CODEC_VIDEO_MJPEG
//                    && avChannel.codeId != AVFrame.MEDIA_CODEC_VIDEO_MPEG4)
//        ) {
//            d(TAG, "don't record because avChannel codec null [${avChannel?.codeId}]")
//            onResultCallback?.onResult(RecordStatus.VIDEO_CODEC_NULL)
//            return
//        }
//
//        if (recording) {
//            d(TAG, "have a video recording, reject new one from uid[${avChannel.uid}]")
//            onResultCallback?.onResult(RecordStatus.HAD_RECORDING)
//            return
//        }
//
//        fileName = name
//        mContext = WeakReference(context)
//        mAvChannel = WeakReference(avChannel)
//
//        startRecordInternal(
//            if (width == 0) 1280 else width,
//            if (height == 0) 720 else height,
//            onResultCallback
//        )
//    }
//
//    private fun startRecordInternal(
//        width: Int,
//        height: Int,
//        onResultCallback: OnResultCallback<RecordStatus>?
//    ) {
//        if (recording) {
//            d(TAG, "have a video recording")
//            onResultCallback?.onResult(RecordStatus.HAD_RECORDING)
//            return
//        }
//
//        val codeId = when (mAvChannel?.get()?.codeId) {
//            AVFrame.MEDIA_CODEC_VIDEO_H264 -> AVFrame.MEDIA_CODEC_VIDEO_H264
//            AVFrame.MEDIA_CODEC_VIDEO_H265 -> AVFrame.MEDIA_CODEC_VIDEO_H265
//            AVFrame.MEDIA_CODEC_VIDEO_MJPEG -> AVFrame.MEDIA_CODEC_VIDEO_MJPEG
//            AVFrame.MEDIA_CODEC_VIDEO_MPEG4 -> AVFrame.MEDIA_CODEC_VIDEO_MPEG4
//            else -> null
//        }
//
//        if (codeId == null) {
//            onResultCallback?.onResult(RecordStatus.VIDEO_CODEC_NULL)
//            return
//        }
//
//        if (fileName.isNullOrEmpty()) {
//            onResultCallback?.onResult(RecordStatus.FILE_NAME_ILLEGAL)
//            return
//        }
//
//        isSetAudioEnvironment = false
//
//        mRecordJob = scope.launch {
//            try {
//                recording = true
//
//                mAvChannel?.get()?.let { avChannel ->
//                    avChannel.setAudioTrackStatus(mContext?.get(), avChannel.audioPlayStatus, true)
//                }
//
//                if (codeId == AVFrame.MEDIA_CODEC_VIDEO_H265) {
//                    var delayCount = 0
//                    while (!canRecording && delayCount < 700) {
//                        delay(5)
//                        delayCount++
//                    }
//                }
//
//                if (recording && isActive) {
//                    mLocalRecord.setRecorderVideoTrack(width, height)
//                    mLocalRecord.startRecording(codeId, fileName, true)
//                    startRecording = true
//                    mRecordTime = 0
//
//                    withContext(Dispatchers.Main) {
//                        onResultCallback?.onResult(RecordStatus.RECORDING)
//                        mAvChannel?.get()?.iavChannelStatus?.onAVChannelRecordStatus(
//                            RecordStatus.RECORD_START,
//                            fileName,
//                            0
//                        )
//                        startRecordTime()
//                    }
//                }
//            } catch (e: CancellationException) {
//                d(TAG, "record job cancelled")
//            } catch (e: Exception) {
//                e(TAG, "record job crashed ${e.message}")
//            }
//        }
//    }
//
//    private fun startRecordTime() {
//        if (runJob?.isActive == true) return
//        runJob?.cancel()
//        runJob = scope.launch {
//            while (recording && isActive) {
//                mAvChannel?.get()?.iavChannelStatus?.onAVChannelRecordStatus(
//                    RecordStatus.RECORDING,
//                    fileName,
//                    mRecordTime++
//                )
//                delay(1000L)
//            }
//        }
//    }
//
//    internal fun setParseBuffer(data: ByteArray?) {
//        if (!recording || data == null) return
//        mLocalRecord.setParserBuffer(data)
//    }
//
//    internal fun recordVideoFrame(data: ByteArray?, size: Int, isIFrame: Boolean) {
//        if (data == null || !recording) return
//        mLocalRecord.recordVideoFrame(data, size, isIFrame)
//    }
//
//    internal fun setAudioEnvironment(samplerate: Int, channel: Int, databits: Int) {
//        if (recording && !isSetAudioEnvironment) {
//            isSetAudioEnvironment = true
//            mLocalRecord.setAudioEnvironment(samplerate, channel, databits)
//        }
//    }
//
//    internal fun recodeAudioFrame(data: ByteArray?, size: Int, length: Int) {
//        if (data == null || !recording || data.size < size) return
//        mLocalRecord.recodeAudioFrame(data, size, length)
//    }
//
//    @Synchronized
//    internal fun stopRecord(avChannel: AVChannel? = null) {
//        if (!recording && !startRecording) {
//            d(TAG, "stopRecord ignored, not recording")
//            return
//        }
//
//        val owner = mAvChannel?.get()
//        if (avChannel != null && owner != null && avChannel !== owner) {
//            d(TAG, "stopRecord ignored, uid[${avChannel.uid}] is not owner uid[${owner.uid}]")
//            return
//        }
//
//        d(TAG, "stopRecord 111 uid[${owner?.uid}]")
//
//        canRecording = false
//
//        mRecordJob?.cancel()
//        mRecordJob = null
//
//        recording = false
//        startRecording = false
//        mLocalRecord.stopRecording()
//
//        runJob?.cancel()
//        runJob = null
//
//        owner?.let {
//            it.setAudioTrackStatus(mContext?.get(), it.audioPlayStatus, false)
//        }
//
//        owner?.iavChannelStatus?.onAVChannelRecordStatus(
//            RecordStatus.RECORD_STOP,
//            fileName,
//            mRecordTime
//        )
//
//        mRecordTime = 0
//        mContext?.clear()
//        mContext = null
//        mAvChannel?.clear()
//        mAvChannel = null
//        fileName = null
//        isSetAudioEnvironment = false
//
//        d(TAG, "stopRecord 222")
//    }
//
//    private fun d(tag: String, msg: String) = Liotc.d(tag, msg)
//    private fun e(tag: String, msg: String) = Liotc.e(tag, msg)
//}
//
//// ===========================================================================
//// 视频分辨率
//// ===========================================================================
//
//enum class VideoQuality(val value: Int) {
//    FHD(1), HD(2), SD(3), SSD(4), SMOOTH(5)
//}