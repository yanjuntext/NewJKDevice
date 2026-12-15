package com.tutk.IOTC.camera

import android.content.Context
import android.media.*
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import androidx.annotation.RequiresPermission
import com.tutk.IOTC.*
import com.tutk.IOTC.status.PlayMode
import com.tutk.IOTC.status.VoiceType
import kotlinx.coroutines.*
import java.lang.ref.WeakReference

private const val TAG_RECV = "RecvAudioJob"
private const val TAG_SEND = "SendAudioJob"

// ---------------------------------------------------------------------------
// 【临时诊断】定位"双向对讲开启后监听音量变小"：确认结论后整段删除即可
// 过滤方式：adb logcat -s AudioDiag
// ---------------------------------------------------------------------------
private const val AUDIO_DIAG = true
private const val TAG_DIAG = "AudioDiag"

internal object AudioDiag {

    /** 打印当前音频环境：模式、两路音量档、外放/蓝牙状态、输出设备列表 */
    fun env(where: String, ctx: Context?, extra: String = "") {
        if (!AUDIO_DIAG) return
        val am = ctx?.applicationContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (am == null) {
            Log.d(TAG_DIAG, "$where am=null $extra")
            return
        }
        val outs = runCatching {
            am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).joinToString(",") { it.type.toString() }
        }.getOrDefault("n/a")
        Log.d(
            TAG_DIAG,
            "$where mode=${am.mode}" +
                " music=${am.getStreamVolume(AudioManager.STREAM_MUSIC)}" +
                "/${am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)}" +
                " voice=${am.getStreamVolume(AudioManager.STREAM_VOICE_CALL)}" +
                "/${am.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)}" +
                " spk=${am.isSpeakerphoneOn} sco=${am.isBluetoothScoOn}" +
                " outs=[$outs] $extra"
        )
    }

    /** 打印播放 AudioTrack 的实际参数与当前音量 */
    fun track(where: String, track: AudioTrack?, rate: Int, chCfg: Int, fmt: Int, bufBytes: Int) {
        if (!AUDIO_DIAG) return
        Log.d(
            TAG_DIAG,
            "$where rate=$rate chCfg=$chCfg fmt=$fmt buf=$bufBytes" +
                " state=${track?.state} playState=${track?.playState}"
        )
    }

    fun note(where: String, extra: String) {
        if (!AUDIO_DIAG) return
        Log.d(TAG_DIAG, "$where $extra")
    }
}

/** PCM 20ms @ 8kHz/16bit/mono 的字节数 */
private const val PCM_FRAME_20MS_BYTES = 800
/** G711 20ms @ 8kHz 的字节数（320 samples * 1 byte） */
private const val G711_FRAME_20MS_BYTES = 320
/** 接收/解码输出缓冲上限 */
private const val DECODE_OUT_BUF_SIZE = 65535
/** 发送编码输出缓冲上限 */
private const val ENCODE_OUT_BUF_SIZE = 2048
/** 音量回调节流间隔（ms），避免每帧 post 到主线程 */
private const val VOLUME_THROTTLE_MS = 100L

// ---------------------------------------------------------------------------
// 回调分发器：把 IAVChannelListener 的回调统一收敛到主线程
// ---------------------------------------------------------------------------
/**
 * 设计要点：
 * - listener 用 WeakReference，避免 Handler 持有 Activity 导致泄漏。
 * - onAudioRecordVolume 高频（每帧 20~40ms），做节流：throttleMs 内只保留最后一次。
 * - 其余回调低频，直接 post。
 * - release() 清空队列，stop 后不再回调；调用方需保证最后一次业务回调
 *   （如 onTalkStatus(false)）在 release() 之前 post。
 */
internal class MainThreadListenerDispatcher(
    listener: IAVChannelListener?,
    private val throttleMs: Long = VOLUME_THROTTLE_MS
) {
    private val handler = Handler(Looper.getMainLooper())
    private val listenerRef = WeakReference(listener)

    private var lastVolumePostAt = 0L
    private var pendingVolume: Double? = null
    private var volumeScheduled = false

    private val volumeRunnable = Runnable {
        volumeScheduled = false
        pendingVolume?.let { v -> listenerRef.get()?.onAudioRecordVolume(v) }
        pendingVolume = null
    }

    fun onListenerStatus(status: Boolean) {
        handler.post { listenerRef.get()?.onListenerStatus(status) }
    }

    fun onTalkStatus(status: Boolean) {
        handler.post { listenerRef.get()?.onTalkStatus(status) }
    }

    fun onAudioRecordVolume(volume: Double) {
        pendingVolume = volume
        val now = SystemClock.uptimeMillis()
        if (!volumeScheduled && now - lastVolumePostAt >= throttleMs) {
            lastVolumePostAt = now
            volumeScheduled = true
            handler.post(volumeRunnable)
        }
    }

    fun onAVChannelReceiveExtraInfo(channel: Int, type: Int, value: Int, extra: Int) {
        handler.post {
            listenerRef.get()?.onAVChannelReceiveExtraInfo(channel, type, value, extra)
        }
    }

    /**
     * 清空未执行的回调。调用后 listener 不再收到任何回调。
     * 若需保证最后一次业务回调（如 onTalkStatus(false)）送达，
     * 请在调用 release 前先 post 该回调，并 delay 一小段时间再 release，
     * 或由调用方在 release 之前完成最后一次回调。
     */
    fun release() {
        handler.removeCallbacksAndMessages(null)
        pendingVolume = null
        volumeScheduled = false
    }
}

// ---------------------------------------------------------------------------
// 接收/播放/录像
// ---------------------------------------------------------------------------
class RecvAudioJob(
    val avChannel: AVChannel?,
    @Volatile var isRunning: Boolean = false,
    iavChannelStatus: IAVChannelListener?
) {
    private val TAG = TAG_RECV

    /** 对外回调统一走主线程，上层 UI 无需改 */
    private val dispatcher = MainThreadListenerDispatcher(iavChannelStatus)

    /** 本 job 私有的编解码门面与播放器，避免多路共享 */
    private val audioProcessHelper = AudioProcessHelper()
    private val audioTrackHelper = AudioTrackHelper()

    private var mPlayMode: Int = Camera.AUDIORECORD_LIVEMODE
    private var mContext: WeakReference<Context?>? = null
    private var mLastVoiceType: VoiceType? = null

    // 【临时诊断】按"监听/对讲"分组累计送入播放器的 PCM 幅度（16bit LE）
    private val diagLock = Any()
    private var diagSumSq = 0.0
    private var diagSamples = 0L
    private var diagPeak = 0
    private var diagSumSqTalk = 0.0
    private var diagSamplesTalk = 0L
    private var diagPeakTalk = 0

    private fun diagPcm(data: ByteArray, size: Int, talk: Boolean) {
        if (!AUDIO_DIAG || size < 2) return
        var i = 0
        var sum = 0.0
        var peak = 0
        val end = size - 1
        while (i < end) {
            val s = ((data[i].toInt() and 0xFF) or (data[i + 1].toInt() shl 8)).toShort().toInt()
            sum += s.toDouble() * s
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            i += 2
        }
        val n = size / 2
        synchronized(diagLock) {
            if (talk) {
                diagSumSqTalk += sum
                diagSamplesTalk += n
                if (peak > diagPeakTalk) diagPeakTalk = peak
            } else {
                diagSumSq += sum
                diagSamples += n
                if (peak > diagPeak) diagPeak = peak
            }
        }
    }

    /** 取出并清零累计值：监听/对讲两组的 RMS 与峰值可直接对比 */
    private fun diagTakePcmStats(): String = synchronized(diagLock) {
        val rmsL = if (diagSamples > 0) kotlin.math.sqrt(diagSumSq / diagSamples) else 0.0
        val rmsT = if (diagSamplesTalk > 0) kotlin.math.sqrt(diagSumSqTalk / diagSamplesTalk) else 0.0
        val s = "pcmListen[rms=${rmsL.toInt()} peak=$diagPeak n=$diagSamples]" +
            " pcmTalk[rms=${rmsT.toInt()} peak=$diagPeakTalk n=$diagSamplesTalk]"
        diagSumSq = 0.0
        diagSamples = 0
        diagPeak = 0
        diagSumSqTalk = 0.0
        diagSamplesTalk = 0
        diagPeakTalk = 0
        s
    }

    private var scope: CoroutineScope? = null
    private var runJob: Job? = null

    private fun isSupportAudio(codeId: Int): Boolean = when (codeId) {
        AVFrame.MEDIA_CODEC_AUDIO_MP3,
        AVFrame.MEDIA_CODEC_AUDIO_SPEEX,
        AVFrame.MEDIA_CODEC_AUDIO_ADPCM,
        AVFrame.MEDIA_CODEC_AUDIO_PCM,
        AVFrame.MEDIA_CODEC_AUDIO_G726,
        AVFrame.MEDIA_CODEC_AUDIO_G711A,
        AVFrame.MEDIA_CODEC_AUDIO_AAC_RAW,
        AVFrame.MEDIA_CODEC_AUDIO_AAC_LATM,
        AVFrame.MEDIA_CODEC_AUDIO_AAC_ADTS -> true
        else -> false
    }

    private fun isTwoWayVoiceType() = avChannel?.mVoiceType == VoiceType.TWO_WAY_VOICE

    private fun needReinitAudio(codecId: Int): Boolean {
        val ch = avChannel ?: return false
        if (mLastVoiceType != null && mLastVoiceType != ch.mVoiceType) return true
        if ((ch.mVoiceType == VoiceType.ONE_WAY_VOICE ||
                    (ch.mVoiceType == VoiceType.TWO_WAY_VOICE && codecId != AVFrame.MEDIA_CODEC_AUDIO_PCM))
            && audioTrackHelper.isEmpty() && ch.audioPlayStatus
        ) return true
        if (ch.mVoiceType == VoiceType.TWO_WAY_VOICE
            && codecId == AVFrame.MEDIA_CODEC_AUDIO_PCM
            && ch.audioPlayerIsEmpty()
            && ch.audioPlayStatus
        ) return true
        return false
    }

    fun start(
        context: Context?,
        playMode: Int = Camera.AUDIORECORD_LIVEMODE,
    ) {
        mContext = WeakReference(context)
        if (isRunning) {
            d("is Running, not rerun")
            return
        }
        mPlayMode = playMode
        isRunning = true

        audioTrackHelper.unInitAudioTrack()
        if (isTwoWayVoiceType() && avChannel?.mAudioCodec == AVFrame.MEDIA_CODEC_AUDIO_PCM) {
            // 君正方案：双向 PCM 复用 avChannel 的 AudioPlayer
        } else {
            avChannel?.unInitAudioPlayer()
            avChannel?.releaseAcousticEchoCanceler()
        }

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        runJob = newScope.launch {
            try {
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
        while (isRunning && currentCoroutineContext().isActive) {
            avChannel?.refreshSid()
            val sid = avChannel?.SID ?: -1
            val idx = avChannel?.mAvIndex ?: -1
            if (sid >= 0 && idx >= 0 && sid != IOTC_CONNECT_ING) break
            delay(100)
        }
        if (!currentCoroutineContext().isActive) return

        avChannel?.refreshSid()
        avChannel?.audioBPS = 0

        val recvBuf = ByteArray(MAX_AUDIO_BUF_SIZE)
        val bytAvFrame = ByteArray(AVFrame.FRAMEINFO_SIZE)
        val pFrmNo = IntArray(1)
        val decodeOutPutBuffer = ByteArray(DECODE_OUT_BUF_SIZE)

        var mFirst = true
        var mInitAudio = false
        var mSamplerate = 44100
        var mDatabits = 1
        var mChannel = 1
        var mCodecId = 0
        var mFPS = 0

        avChannel?.let { ch ->
            val sid = ch.SID
            val idx = ch.mAvIndex
            if (sid >= 0 && idx >= 0) {
                d("IOTYPE_USER_IPCAM_AUDIOSTART [$idx]")
                ch.IOCtrlQueue?.Enqueue(
                    idx,
                    AVIOCTRLDEFs.IOTYPE_USER_IPCAM_AUDIOSTART,
                    0.littleByteArray()
                )
            }
        }

        var cachePcmAudiBuffer = ByteArray(1280)
        var cachePcmAudiSize = 0
        var lastPcmTime = 0L
        var audioChannel = -1
        var audioDatabits = -1
        var lastListenerStatus: Boolean? = null
        // 【临时诊断】周期性打点的上次时间
        var lastDiagAt = 0L
        var lastAudioPlaybackTimeStamp = 0L
        var firstAudioTimestamp = 0L
        var firstAudioLocalTime = 0L

        while (isRunning && currentCoroutineContext().isActive
            && (avChannel?.isAudioPlaying() == true || LocalRecordHelper.recording)
        ) {
            avChannel?.refreshSid()
            val ch = avChannel ?: break
            val sid = ch.SID
            val idx = ch.mAvIndex
            if (sid < 0 || idx < 0) {
                delay(33L)
                continue
            }

            val playing = ch.audioPlayStatus
            if (lastListenerStatus != playing) {
                lastListenerStatus = playing
                dispatcher.onListenerStatus(playing)
            }

            // 【临时诊断】每 2s 打一次：窗口越短，监听/对讲切换瞬间的幅度跳变越容易看出来
            if (AUDIO_DIAG && SystemClock.uptimeMillis() - lastDiagAt >= 2000) {
                lastDiagAt = SystemClock.uptimeMillis()
                AudioDiag.env(
                    "recv-loop",
                    mContext?.get(),
                    "voiceType=${ch.mVoiceType} codec=$mCodecId talk=${ch.audioRecordStatus}" +
                        " play=${ch.audioPlayStatus} rate=$mSamplerate ch=$mChannel" +
                        " underrun=${audioTrackHelper.underrunCount()} " +
                        diagTakePcmStats()
                )
            }

            val nReadSize = AVAPIs.avRecvAudioData(
                idx,
                recvBuf,
                recvBuf.size,
                bytAvFrame,
                AVFrame.FRAMEINFO_SIZE,
                pFrmNo
            )
            if (nReadSize <= 0) {
                delay(if (mFPS == 0) 33L else (1000 / mFPS).toLong())
                continue
            }

            ch.audioBPS = (ch.audioBPS ?: 0) + nReadSize
            val frameData = ByteArray(nReadSize)
            System.arraycopy(recvBuf, 0, frameData, 0, nReadSize)
            val frame = AVFrame(
                pFrmNo[0].toLong(),
                AVFrame.FRM_STATE_COMPLETE,
                bytAvFrame,
                frameData,
                nReadSize,
                mPlayMode
            )
            mCodecId = frame.codec_id.toInt()
            d("playback audio time=${frame.timestamp} mode=$mPlayMode codec=$mCodecId size=$nReadSize")

            if (needReinitAudio(mCodecId)) {
                d("chang voiceType: release audio resources")
                mFirst = true
                mInitAudio = false
                ch.unInitAudioPlayer()
                audioTrackHelper.unInitAudioTrack()
                mLastVoiceType = ch.mVoiceType
            }
            if (mLastVoiceType == null) mLastVoiceType = ch.mVoiceType

            if (mFirst && !mInitAudio && isSupportAudio(mCodecId)) {
                mSamplerate = AVFrame.getSamplerate(frame.flags)
                mDatabits = if ((frame.flags.toInt() and 0x02) != 0) 1 else 0
                mChannel = frame.flags.toInt() and 0x01
                val mono = if (mChannel == AVFrame.AUDIO_CHANNEL_MONO) 1 else 2
                val databits = if (mDatabits == AVFrame.AUDIO_DATABITS_8) 8 else 16
                val bytesPerSec = mSamplerate * mono * databits / 8

                mFPS = when (mCodecId) {
                    AVFrame.MEDIA_CODEC_AUDIO_SPEEX -> bytesPerSec / 160
                    AVFrame.MEDIA_CODEC_AUDIO_ADPCM -> bytesPerSec / 640
                    AVFrame.MEDIA_CODEC_AUDIO_PCM -> bytesPerSec / frame.frmSize.coerceAtLeast(1)
                    AVFrame.MEDIA_CODEC_AUDIO_G711A -> bytesPerSec / G711_FRAME_20MS_BYTES
                    else -> 0
                }
                audioChannel = if (mChannel == 0) 1 else 2
                audioDatabits = if (mDatabits == 0) 8 else 16

                audioProcessHelper.initDecode(
                    if (isTwoWayVoiceType() && mPlayMode == Camera.AUDIORECORD_PLAYBACKMODE) 134 else mCodecId,
                    mSamplerate, mDatabits, mChannel
                )
                cachePcmAudiSize = 0

                val initAudioTrack = if (!isTwoWayVoiceType()) {
                    audioTrackHelper.initAudioTrack(mSamplerate, mChannel, mDatabits, mCodecId)
                } else {
                    if (mCodecId == AVFrame.MEDIA_CODEC_AUDIO_PCM) {
                        ch.initAudioPlayer(mContext?.get())
                    } else {
                        val aecOk = ch.initAcousticEchoCanceler()
                        val trackOk = audioTrackHelper.initAudioTrack(mSamplerate, mChannel, mDatabits, mCodecId)
                        aecOk && trackOk
                    }
                }
                d("initAudioTrack result=$initAudioTrack")
                // 【临时诊断】播放器初始化时刻的音频环境与解码参数
                AudioDiag.env(
                    "recv-init",
                    mContext?.get(),
                    "voiceType=${ch.mVoiceType} codec=$mCodecId playMode=$mPlayMode" +
                        " rate=$mSamplerate bits=$mDatabits ch=$mChannel trackOk=$initAudioTrack"
                )
                if (!initAudioTrack) break
                mInitAudio = true
                mFirst = false
            }

            // 录像音频环境由 LocalRecordHelper 内部去重：录像开始或格式变化时设置一次。
            // 这里不能再用"格式是否变化"过滤，否则先看画面再点录像时不会重新设置，
            // LocalRecording 拿不到音频环境，录出的文件就没有音轨。
            if (audioDatabits != -1 && audioChannel != -1) {
                LocalRecordHelper.setAudioEnvironment(mSamplerate, audioChannel, audioDatabits)
            }

            if (isTwoWayVoiceType() && mCodecId == AVFrame.MEDIA_CODEC_AUDIO_PCM) {
                if (ch.audioPlayStatus) {
                    if (ch.mAudioPlayer?.isSoundOn != true) ch.mAudioPlayer?.soundOn()
                } else {
                    if (ch.mAudioPlayer?.isSoundOn == true) ch.mAudioPlayer?.soundOff()
                }
            }

            if (ch.playMode == PlayMode.PLAY_BACK) {

                val now = System.currentTimeMillis()
                if (firstAudioTimestamp == 0L) {
                    // 首帧：记录基准，不 delay
                    firstAudioTimestamp = frame.timestamp.toLong()
                    firstAudioLocalTime = now
                } else {
                    val expectedLocalTime = firstAudioLocalTime +
                            (frame.timestamp.toLong() - firstAudioTimestamp)
                    val sleepTime = expectedLocalTime - now

                    if (sleepTime > 1000) {
                        firstAudioTimestamp = frame.timestamp.toLong()
                        firstAudioLocalTime = now
                    } else if (sleepTime > 0) {
                        delay(sleepTime)
                    } else if (sleepTime < -1000) {
                        firstAudioTimestamp = frame.timestamp.toLong()
                        firstAudioLocalTime = now
                    }
                }
                lastAudioPlaybackTimeStamp = frame.timestamp.toLong()

//                val offset = frame.timestamp - lastAudioPlaybackTimeStamp
//                if (lastAudioPlaybackTimeStamp > 0 && offset >= 100) {
//                    d("playback audio delay offset=$offset")
//                    delay((offset - 5).coerceAtLeast(0))
//                }
//                lastAudioPlaybackTimeStamp = frame.timestamp.toLong()
            }

            when (mCodecId) {
                AVFrame.MEDIA_CODEC_AUDIO_PCM -> {
                    val values = ByteArray(nReadSize)
                    System.arraycopy(recvBuf, 0, values, 0, nReadSize)
                    if (LocalRecordHelper.recording) {

                        val length = calcPcmRecordLength(nReadSize, mDatabits, mSamplerate,audioChannel)
                        LocalRecordHelper.recodeAudioFrame(values, nReadSize, length)
                    }
                    if (ch.audioPlayStatus) {
                        if (isTwoWayVoiceType()) {
                            if (ch.camera?.isPcmAudioRecvSize800 == true) {
                                val playTotalSize = nReadSize + cachePcmAudiSize
                                var start = 0
                                if (playTotalSize < PCM_FRAME_20MS_BYTES) {
                                    System.arraycopy(values, 0, cachePcmAudiBuffer, cachePcmAudiSize, nReadSize)
                                    cachePcmAudiSize += nReadSize
                                } else {
                                    var remaining = playTotalSize
                                    while (remaining >= PCM_FRAME_20MS_BYTES) {
                                        val pcmValue = ByteArray(PCM_FRAME_20MS_BYTES)
                                        var total = 0
                                        if (cachePcmAudiSize != 0) {
                                            System.arraycopy(cachePcmAudiBuffer, 0, pcmValue, 0, cachePcmAudiSize)
                                            total += cachePcmAudiSize
                                        }
                                        val need = PCM_FRAME_20MS_BYTES - cachePcmAudiSize
                                        val avail = nReadSize - start
                                        val copyLen = minOf(need, avail)
                                        System.arraycopy(values, start, pcmValue, cachePcmAudiSize, copyLen)
                                        start += copyLen
                                        total += copyLen
                                        cachePcmAudiSize = 0
                                        ch.putPlayData(pcmValue, total, frame.timestamp.toLong())
                                        remaining -= total
                                        if (remaining < PCM_FRAME_20MS_BYTES) {
                                            lastPcmTime = frame.timestamp.toLong()
                                            System.arraycopy(values, start, cachePcmAudiBuffer, 0, remaining)
                                            cachePcmAudiSize = remaining
                                        }
                                    }
                                }
                            } else {
                                ch.putPlayData(values, nReadSize, frame.timestamp.toLong())
                            }
                        } else {
                            diagPcm(values, nReadSize, ch.audioRecordStatus)
                            audioTrackHelper.playAudio(values, 0, nReadSize)
                        }
                    }

                }

                AVFrame.MEDIA_CODEC_AUDIO_G711A -> {
                    val decode = audioProcessHelper.decode(recvBuf, nReadSize, decodeOutPutBuffer)
                    if (decode != null && decode > 0) {
                        if (LocalRecordHelper.recording) {
                            val length = calcPcmRecordLength(decode, mDatabits, mSamplerate,audioChannel)
                            LocalRecordHelper.recodeAudioFrame(decodeOutPutBuffer, decode, length)
                        }
                        if (ch.audioPlayStatus) {
                            if (isTwoWayVoiceType()) {
                                ch.captureAcousticEchoCanceler(decodeOutPutBuffer, decode)
                            }
                            diagPcm(decodeOutPutBuffer, decode, ch.audioRecordStatus)
                            audioTrackHelper.playAudio(decodeOutPutBuffer, 0, decode)
                        }
                    }
                }

                AVFrame.MEDIA_CODEC_AUDIO_AAC_ADTS,
                AVFrame.MEDIA_CODEC_AUDIO_AAC_LATM,
                AVFrame.MEDIA_CODEC_AUDIO_AAC_RAW -> {
                    val decode = audioProcessHelper.decode(recvBuf, nReadSize, decodeOutPutBuffer)
                    if (decode != null && decode > 0) {
                        if (LocalRecordHelper.recording) {
                            val length = calcPcmRecordLength(decode, mDatabits, mSamplerate,audioChannel)
                            LocalRecordHelper.recodeAudioFrame(decodeOutPutBuffer, decode, length)
                        }
                        if (ch.audioPlayStatus) {
                            if (isTwoWayVoiceType()) {
                                ch.captureAcousticEchoCanceler(decodeOutPutBuffer, decode)
                            }
                            diagPcm(decodeOutPutBuffer, decode, ch.audioRecordStatus)
                            audioTrackHelper.playAudio(decodeOutPutBuffer, 0, decode)
                        }
                    }
                }
                else -> {
                    // 其他 codec 暂不处理
                }
            }
        }

        avChannel?.mAudioPlayer?.soundOff()
    }

    private fun calcPcmRecordLength(bytes: Int, databitsFlag: Int, sampleRate: Int, channels: Int = 1): Int {
        if (bytes <= 0 || sampleRate <= 0 || channels <= 0) return 0
        val bits = if (databitsFlag == 0) 8 else 16
        val bytesPerSample = bits / 8
        val samplesPerChannel = bytes / bytesPerSample / channels
        return (samplesPerChannel * 1000L / sampleRate).toInt()
    }

    private fun cleanup() {
        d("stop: cleanup")
        isRunning = false
        val ch = avChannel
        ch?.mAvIndex?.let { index ->
            d("avClientCleanAudioBuf [$index]")
            AVAPIs.avClientCleanAudioBuf(index)
            ch.IOCtrlQueue?.Enqueue(
                index,
                AVIOCTRLDEFs.IOTYPE_USER_IPCAM_AUDIOSTOP,
                0.littleByteArray()
            )
        }
        dispatcher.onListenerStatus(false)
        ch?.mAudioPlayer?.soundOff()
        if (isTwoWayVoiceType() && ch?.audioRecordStatus != true) {
            ch?.unInitAudioPlayer()
        }
        audioTrackHelper.unInitAudioTrack()
        audioProcessHelper.unDecode()
        d("stop: cleanup done")

        // 保证上面最后一次 onListenerStatus(false) 能执行，再释放 dispatcher。
        // Handler 是 FIFO，用 post 把自己排到最后即可。
        Handler(Looper.getMainLooper()).post { dispatcher.release() }
    }

    fun stop() {
        isRunning = false
        scope?.cancel()
        scope = null
        runJob = null
    }

    private fun d(msg: String) = Liotc.d(TAG, "$msg uid[${avChannel?.uid}]")
    private fun e(msg: String, t: Throwable? = null) = Liotc.e(TAG, "$msg uid[${avChannel?.uid}] error=${t?.message}")
}

// ---------------------------------------------------------------------------
// 发送/对讲
// ---------------------------------------------------------------------------
internal data class SendAudioEmitInfo(val type: Int? = null, var volume: Double = 0.0)

class SendAudioJob(
    val avChannel: AVChannel?,
    @Volatile var isRunning: Boolean = false,
    iavChannelStatus: IAVChannelListener?
) {
    private val TAG = TAG_SEND

    /** 对外回调统一走主线程，上层 UI 无需改 */
    private val dispatcher = MainThreadListenerDispatcher(iavChannelStatus)

    private val audioProcessHelper = AudioProcessHelper()
    private val audioTrackHelper = AudioTrackHelper()

    private var mContext: WeakReference<Context?>? = null
    private var mLastVoiceType: VoiceType? = null
    private var mAudioPlayerInited = false

    /** 【临时诊断】对讲开启/关闭边沿标记，避免每帧刷日志 */
    private var talkDiagOn = false

    private var mSendAudioSessionIndex = -1
    private var mSendAudioChannelIndex = -1

    private var scope: CoroutineScope? = null
    private var runJob: Job? = null

    private fun isTwoWayVoiceType() = avChannel?.mVoiceType == VoiceType.TWO_WAY_VOICE

    private fun getAudioInfo(
        codecId: Short,
        flags: Byte,
        camIndex: Byte = 0,
        onlineNum: Byte = 0,
        timestamp: Int = (System.currentTimeMillis() and 0xFFFFFFFFL).toInt()
    ): ByteArray {
        val result = ByteArray(16)
        System.arraycopy(Packet.shortToByteArray_little(codecId), 0, result, 0, 2)
        result[2] = flags
        result[3] = camIndex
        result[4] = onlineNum
        System.arraycopy(Packet.intToByteArray_Little(timestamp), 0, result, 12, 4)
        return result
    }

    private fun startAudioInfo(index: Int): ByteArray {
        val data = ByteArray(8)
        System.arraycopy(index.littleByteArray(), 0, data, 0, 4)
        return data
    }

    private fun avServStart2(): Int {
        d("avServStart2 SID[${avChannel?.SID}], session[$mSendAudioSessionIndex]")
        mSendAudioChannelIndex = AVAPIs.avServStart2(
            avChannel?.SID ?: -1, null, null, 60, 65535, mSendAudioSessionIndex
        )
        d("avServStart2 [$mSendAudioChannelIndex]")
        return mSendAudioChannelIndex
    }

    @RequiresPermission(android.Manifest.permission.RECORD_AUDIO)
    fun start(context: Context?) {
        mContext = WeakReference(context)
        if (isRunning) {
            d("is Running, not rerun")
            return
        }
        stopInternal()
        isRunning = true

        if (isTwoWayVoiceType() && avChannel?.mAudioCodec == AVFrame.MEDIA_CODEC_AUDIO_PCM) {
            // 君正方案复用 avChannel 的 AudioPlayer
        } else {
            avChannel?.unInitAudioPlayer()
            avChannel?.releaseAcousticEchoCanceler()
        }
        if ((avChannel?.SID ?: -1) < 0) {
            isRunning = false
            return
        }

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        runJob = newScope.launch {
            try {
                sendLoop()
            } catch (e: CancellationException) {
                d("send cancelled")
            } catch (e: Exception) {
                e("send loop crashed", e)
            } finally {
                cleanupSend()
            }
        }
    }

    private suspend fun sendLoop() {
        while (isRunning && currentCoroutineContext().isActive) {
            avChannel?.refreshSid()
            val sid = avChannel?.SID ?: -1
            val idx = avChannel?.mAvIndex ?: -1
            if (sid >= 0 && idx >= 0 && sid != IOTC_CONNECT_ING) break
            delay(100)
        }
        if (!currentCoroutineContext().isActive || !isRunning) return

        while (isRunning && currentCoroutineContext().isActive) {
            avChannel?.refreshSid()
            mSendAudioSessionIndex = IOTCAPIs.IOTC_Session_Get_Free_Channel(avChannel?.SID ?: -1)
            if (mSendAudioSessionIndex < 0) {
                d("send audio session error[$mSendAudioSessionIndex]")
                delay(200)
            } else break
        }
        if (!currentCoroutineContext().isActive || !isRunning) return

        avChannel?.IOCtrlQueue?.Enqueue(
            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_SPEAKERSTART,
            startAudioInfo(mSendAudioSessionIndex)
        )

        var retry = 0
        while (isRunning && currentCoroutineContext().isActive) {
            if (avServStart2() >= 0) break
            d("avServStart2 failed [$mSendAudioChannelIndex] retry=$retry")
            avChannel?.IOCtrlQueue?.Enqueue(
                AVIOCTRLDEFs.IOTYPE_USER_IPCAM_SPEAKERSTOP,
                startAudioInfo(mSendAudioSessionIndex)
            )
            val sid = avChannel?.SID ?: -1
            if (sid >= 0 && mSendAudioSessionIndex >= 0) {
                AVAPIs.avServExit(sid, mSendAudioSessionIndex)
            }
            if (++retry > 10) {
                e("avServStart2 retry exhausted")
                return
            }
            delay(200)
            while (isRunning && currentCoroutineContext().isActive) {
                mSendAudioSessionIndex = IOTCAPIs.IOTC_Session_Get_Free_Channel(avChannel?.SID ?: -1)
                if (mSendAudioSessionIndex >= 0) break
                delay(200)
            }
            avChannel?.IOCtrlQueue?.Enqueue(
                AVIOCTRLDEFs.IOTYPE_USER_IPCAM_SPEAKERSTART,
                startAudioInfo(mSendAudioSessionIndex)
            )
        }
        if (!isRunning || !currentCoroutineContext().isActive) return

        dispatcher.onAVChannelReceiveExtraInfo(
            avChannel?.mChannel ?: -1,
            AVIOCTRLDEFs.IOTYPE_USER_GET_ERROR_CODE_SHENDAUDIO_START_TIME,
            AVIOCTRLDEFs.startSOUND_END,
            0
        )

        avChannel?.mAudioCodec?.let { codeId ->
            val ok = audioProcessHelper.initEncode(codeId, 8000, 1, 0)
            if (!ok) {
                e("initEncode failed codec=$codeId")
                return
            }
        }

        val pcmBuf = ByteArray(PCM_FRAME_20MS_BYTES)
        val inG711BufByte = ByteArray(640)
        val outG711Buf = ByteArray(ENCODE_OUT_BUF_SIZE)

        val flag = (AVFrame.AUDIO_SAMPLE_8K shl 2) or
                (AVFrame.AUDIO_DATABITS_16 shl 1) or AVFrame.AUDIO_CHANNEL_MONO
        var lastEmptyTime = 0L

        while (isRunning && currentCoroutineContext().isActive && mSendAudioChannelIndex >= 0) {
            while (avChannel?.audioRecordStatus == true && isRunning && currentCoroutineContext().isActive) {
                val ch = avChannel ?: break
                // 【临时诊断】对讲开启边沿：确认此时 mode / 音量档是否被系统改动
                if (AUDIO_DIAG && !talkDiagOn) {
                    talkDiagOn = true
                    AudioDiag.env(
                        "talk-start",
                        mContext?.get(),
                        "voiceType=${ch.mVoiceType} codec=${ch.mAudioCodec}" +
                            " recordStatus=${ch.audioRecordStatus}"
                    )
                }
                if (mLastVoiceType != null && mLastVoiceType != ch.mVoiceType) {
                    d("voiceType changed: release audio resources")
                    ch.unInitAudioPlayer()
                    audioTrackHelper.unInitAudioTrack()
                    audioTrackHelper.unInitAudioRecord()
                    mLastVoiceType = ch.mVoiceType
                    mAudioPlayerInited = false
                }
                if (mLastVoiceType == null) mLastVoiceType = ch.mVoiceType

                if (ch.mVoiceType == VoiceType.TWO_WAY_VOICE
                    && ch.mAudioCodec == AVFrame.MEDIA_CODEC_AUDIO_PCM
                ) {
                    if (!mAudioPlayerInited) {
                        ch.initAudioPlayer(mContext?.get())
                        mAudioPlayerInited = true
                    }
                    if (ch.audioRecordStatus && ch.mAudioPlayer?.isAudioRecord != true) {
                        ch.mAudioPlayer?.resumeAudioRecord()
                    }

                    if (!ch.audioRecordStatus) {
                        val frameInfo = getAudioInfo(
                            AVFrame.MEDIA_CODEC_AUDIO_PCM.toShort(), flag.toByte()
                        )
                        AVAPIs.avSendAudioData(
                            mSendAudioChannelIndex, ByteArray(PCM_FRAME_20MS_BYTES),
                            PCM_FRAME_20MS_BYTES, frameInfo, 16
                        )
                    } else {
                        val filterData = ch.mAudioPlayer?.filterData
                        dispatcher.onAudioRecordVolume(ch.audioRecordVolume)
                        filterData?.let { takeAll ->
                            when (ch.mAudioCodec) {
                                AVFrame.MEDIA_CODEC_AUDIO_G711A -> {
                                    val length = audioProcessHelper.encode(takeAll, outG711Buf)
                                    if (length > 0) {
                                        val frameInfo = getAudioInfo(
                                            AVFrame.MEDIA_CODEC_AUDIO_G711A.toShort(), flag.toByte()
                                        )
                                        AVAPIs.avSendAudioData(
                                            mSendAudioChannelIndex, outG711Buf, length, frameInfo, 16
                                        )
                                    }
                                }
                                else -> {
                                    val frameInfo = getAudioInfo(
                                        AVFrame.MEDIA_CODEC_AUDIO_PCM.toShort(), flag.toByte()
                                    )
                                    val r = AVAPIs.avSendAudioData(
                                        mSendAudioChannelIndex, takeAll, takeAll.size, frameInfo, 16
                                    )
                                    d("send PCM data=${takeAll.size} result=$r")
                                }
                            }
                        }
                    }
                } else if (ch.mVoiceType == VoiceType.ONE_WAY_VOICE
                    || (ch.mVoiceType == VoiceType.TWO_WAY_VOICE
                            && ch.mAudioCodec != AVFrame.MEDIA_CODEC_AUDIO_PCM)
                ) {
                    if (ch.mVoiceType == VoiceType.TWO_WAY_VOICE) {
                        ch.initAcousticEchoCanceler()
                    }
                    audioTrackHelper.initAudioRecord()
                    audioTrackHelper.resumeAudioRecord()

                    if (ch.audioRecordStatus) dispatcher.onTalkStatus(true)

                    when (ch.mAudioCodec) {
                        AVFrame.MEDIA_CODEC_AUDIO_G711A -> {
                            var size = audioTrackHelper.readAudioRecord(inG711BufByte)
                            if (isTwoWayVoiceType()) {
                                ch.playAcousticEchoCanceler(inG711BufByte, size)
                            }
                            if (size > 0) {
                                size = audioProcessHelper.encode(inG711BufByte, size, outG711Buf)
                                if (size > 0) {
                                    val frameInfo = getAudioInfo(
                                        AVFrame.MEDIA_CODEC_AUDIO_G711A.toShort(), flag.toByte()
                                    )
                                    AVAPIs.avSendAudioData(
                                        mSendAudioChannelIndex, outG711Buf, size, frameInfo, 16
                                    )
                                }
                            }
                        }
                        else -> {
                            val size = audioTrackHelper.readAudioRecord(pcmBuf)
                            if (isTwoWayVoiceType()) {
                                ch.playAcousticEchoCanceler(pcmBuf, size)
                            }
                            if (size > 0) {
                                val frameInfo = getAudioInfo(
                                    AVFrame.MEDIA_CODEC_AUDIO_PCM.toShort(), flag.toByte()
                                )
                                AVAPIs.avSendAudioData(
                                    mSendAudioChannelIndex, pcmBuf, size, frameInfo, 16
                                )
                            }
                        }
                    }
                } else {
                    break
                }
            }

            // 【临时诊断】对讲关闭边沿：确认 mode / 音量档是否恢复
            if (AUDIO_DIAG && talkDiagOn) {
                talkDiagOn = false
                AudioDiag.env(
                    "talk-stop",
                    mContext?.get(),
                    "voiceType=${avChannel?.mVoiceType} recordStatus=${avChannel?.audioRecordStatus}"
                )
            }

            if (avChannel?.mVoiceType == VoiceType.TWO_WAY_VOICE
                && avChannel.mAudioCodec == AVFrame.MEDIA_CODEC_AUDIO_PCM
            ) {
                if (avChannel.mAudioPlayer?.isAudioRecord == true) {
                    avChannel.mAudioPlayer?.pauseAudioRecord()
                }
                if (System.currentTimeMillis() - lastEmptyTime >= 2000) {
                    lastEmptyTime = System.currentTimeMillis()
                    val frameInfo = getAudioInfo(
                        AVFrame.MEDIA_CODEC_AUDIO_PCM.toShort(), flag.toByte()
                    )
                    AVAPIs.avSendAudioData(
                        mSendAudioChannelIndex, ByteArray(PCM_FRAME_20MS_BYTES),
                        PCM_FRAME_20MS_BYTES, frameInfo, 16
                    )
                }
            } else {
                isRunning = false
            }

            // 监听态下内层录音循环被跳过，主动让出 CPU，避免外层 while 忙等空转
            if (avChannel?.audioRecordStatus != true) {
                delay(20L)
            }
        }
    }

    private fun cleanupSend() {
        d("send cleanup")
        try {
            audioProcessHelper.unEncode()
        } catch (e: Exception) {
            e("unEncode failed", e)
        }
        dispatcher.onTalkStatus(false)
        audioTrackHelper.unInitAudioRecord()

        val sid = avChannel?.SID ?: -1
        if (sid >= 0 && mSendAudioChannelIndex >= 0) {
            AVAPIs.avServExit(sid, mSendAudioChannelIndex)
            avChannel?.IOCtrlQueue?.Enqueue(
                AVIOCTRLDEFs.IOTYPE_USER_IPCAM_SPEAKERSTOP,
                startAudioInfo(mSendAudioChannelIndex)
            )
        }
        avChannel?.mAudioPlayer?.pauseAudioRecord()

        // ONE_WAY / TWO_WAY 都必须停止设备端对讲 av 服务并关闭会话通道。
        // 之前 TWO_WAY 分支只调 avServExit、漏掉了 avServStop + Channel_OFF，
        // 导致设备端对讲 av 服务残留，退出直播后回放 PLAYCONTROL START 被设备直接回 END。
        if (mSendAudioChannelIndex >= 0) {
            AVAPIs.avServStop(mSendAudioChannelIndex)
        }
        if (mSendAudioSessionIndex >= 0 && sid >= 0) {
            IOTCAPIs.IOTC_Session_Channel_OFF(sid, mSendAudioSessionIndex)
        }

        mSendAudioChannelIndex = -1
        mSendAudioSessionIndex = -1
        mAudioPlayerInited = false
        d("send cleanup done")

        // 保证最后一次 onTalkStatus(false) 能执行，再释放 dispatcher。
        Handler(Looper.getMainLooper()).post { dispatcher.release() }
    }

    private fun stopInternal() {
        scope?.cancel()
        scope = null
        runJob = null
    }

    fun stop() {
        isRunning = false
        stopInternal()
    }

    private fun d(msg: String) = Liotc.d(TAG, "$msg uid[${avChannel?.uid}]")
    private fun e(msg: String, t: Throwable? = null) = Liotc.e(TAG, "$msg uid[${avChannel?.uid}] error=${t?.message}" )
}

// ---------------------------------------------------------------------------
// 编解码门面：每路 channel 独立实例
// ---------------------------------------------------------------------------
internal class AudioProcessHelper {
    private val mAudioProcess: AudioProcess = AudioProcess()
    @Volatile private var initDecode = false
    @Volatile private var initEncode = false

    fun initDecode(codeId: Int, samplerate: Int, databits: Int, channel: Int) {
        mAudioProcess.mDecode.init(codeId, samplerate, databits, channel)
        initDecode = true
    }

    fun decode(data: ByteArray?, size: Int, outData: ByteArray?): Int? {
        if (data == null || outData == null || size <= 0 || data.size < size) {
            Liotc.d(
                "AudioProcessHelper",
                "decode invalid: dataNull=${data == null} outNull=${outData == null} dataSize=${data?.size} size=$size"
            )
            return null
        }
        return mAudioProcess.mDecode.decode(data, size, outData)
    }

    fun unDecode() {
        if (initDecode) {
            mAudioProcess.mDecode.unInit()
            initDecode = false
        }
    }

    fun initEncode(codeId: Int, samplerate: Int, databits: Int, channel: Int): Boolean {
        val ok = mAudioProcess.mEncode.init(codeId, samplerate, databits, channel)
        initEncode = ok
        return ok
    }

    fun encode(data: ByteArray?, outData: ByteArray): Int {
        if (data == null || data.isEmpty()) return 0
        return encode(data, data.size, outData)
    }

    fun encode(data: ByteArray?, size: Int, outData: ByteArray): Int {
        if (data == null || size <= 0 || data.size < size) return 0
        return mAudioProcess.mEncode.encode(data, size, outData)
    }

    fun unEncode() {
        if (initEncode) {
            mAudioProcess.mEncode.unInit()
            initEncode = false
        }
    }
}

// ---------------------------------------------------------------------------
// 播放/录制封装：每路 channel 独立实例
// ---------------------------------------------------------------------------
internal class AudioTrackHelper {
    private var mAudioTrack: AudioTrack? = null
    private var mAudioRecord: AudioRecord? = null
    private val lock = Any()

    /** 【临时诊断】首帧写入结果只打一次，用于判断是否 underrun 丢数据 */
    private var firstWriteDiag = true

    fun initAudioTrack(
        sampleRateHz: Int,
        channel: Int,
        databits: Int,
        @Suppress("UNUSED_PARAMETER") codecId: Int
    ): Boolean {
        synchronized(lock) {
            Liotc.d(TAG_RECV, "initAudioTrack rate=$sampleRateHz ch=$channel bits=$databits")
            mAudioTrack?.runCatching { stop() }
            mAudioTrack?.runCatching { release() }
            mAudioTrack = null

            val channelConfig =
                if (channel == AVFrame.AUDIO_CHANNEL_STERO) AudioFormat.CHANNEL_OUT_STEREO
                else AudioFormat.CHANNEL_OUT_MONO

            val audioFormat =
                if (databits == AVFrame.AUDIO_DATABITS_16) AudioFormat.ENCODING_PCM_16BIT
                else AudioFormat.ENCODING_PCM_8BIT

            val minBuf = AudioTrack.getMinBufferSize(sampleRateHz, channelConfig, audioFormat)
            if (minBuf == AudioTrack.ERROR_BAD_VALUE || minBuf == AudioTrack.ERROR) {
                return false
            }

            return try {
                val track = AudioTrack(
                    AudioManager.STREAM_MUSIC,
                    sampleRateHz,
                    channelConfig,
                    audioFormat,
                    minBuf * 2,
                    AudioTrack.MODE_STREAM
                )
                if (track.state != AudioTrack.STATE_INITIALIZED) {
                    track.release()
                    return false
                }
                track.setVolume(1f)
                track.play()
                mAudioTrack = track
                firstWriteDiag = true
                // 【临时诊断】新建 Track 的真实参数与音量
                AudioDiag.track("recv-track-init", track, sampleRateHz, channelConfig, audioFormat, minBuf * 2)
                true
            } catch (e: Exception) {
                Liotc.e(TAG_RECV, "initAudioTrack failed error=${e.message}")
                AudioDiag.note("recv-track-init", "failed rate=$sampleRateHz ch=$channel bits=$databits err=${e.message}")
                mAudioTrack = null
                false
            }
        }
    }

    fun playAudio(data: ByteArray, offset: Int, size: Int) {
        if (size <= 0 || offset < 0 || offset + size > data.size) return
        synchronized(lock) {
            val track = mAudioTrack ?: return
            val r = track.write(data, offset, size)   // 单次，不循环
            if (r < 0) Liotc.e(TAG_RECV, "playAudio write fail r=$r")
            // 【临时诊断】首帧写入量：r < size 说明单次写丢数据，会表现为声音变小/断续
            if (AUDIO_DIAG && firstWriteDiag) {
                firstWriteDiag = false
                AudioDiag.note(
                    "recv-track-write",
                    "first size=$size r=$r playState=${track.playState}"
                )
            }
        }
//        if (size <= 0 || offset < 0 || offset + size > data.size) return
//        synchronized(lock) {
//            val track = mAudioTrack ?: return
//            var written = 0
//            while (written < size) {
//                val r = track.write(data, offset + written, size - written)
//                if (r <= 0) {
//                    Liotc.e(TAG_RECV, "playAudio write fail r=$r")
//                    break
//                }
//                written += r
//            }
//        }
    }

    fun unInitAudioTrack() {
        synchronized(lock) {
            Liotc.d(TAG_RECV, "unInitAudioTrack")
            AudioDiag.note("recv-track-release", "track=${mAudioTrack != null}")
            mAudioTrack?.runCatching { flush() }
            mAudioTrack?.runCatching { stop() }
            mAudioTrack?.runCatching { release() }
            mAudioTrack = null
        }
    }

    fun isEmpty() = synchronized(lock) { mAudioTrack == null }

    /** 【临时诊断】欠载次数：持续增长说明 buffer 太小、写入跟不上，听感会发闷/断续 */
    fun underrunCount(): Int = runCatching { mAudioTrack?.underrunCount ?: -1 }.getOrDefault(-1)

    //    @RequiresPermission(android.Manifest.permission.RECORD_AUDIO)
    fun initAudioRecord() {
        synchronized(lock) {
            if (mAudioRecord != null) return
            val minBuf = AudioRecord.getMinBufferSize(
                8000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            if (minBuf <= 0) return
            val record = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                8000,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minBuf * 2
            )
            if (record.state != AudioRecord.STATE_INITIALIZED) {
                record.release()
                AudioDiag.note("send-record-init", "failed state=${record.state} minBuf=$minBuf")
                return
            }
            mAudioRecord = record
            // 【临时诊断】录音开启时刻：部分 ROM 会因 input 打开而切换输出通路
            AudioDiag.note(
                "send-record-init",
                "src=${runCatching { record.audioSource }.getOrDefault(-1)}" +
                    " rate=8000 chCfg=${AudioFormat.CHANNEL_IN_MONO}" +
                    " fmt=${AudioFormat.ENCODING_PCM_16BIT} buf=${minBuf * 2}" +
                    " state=${record.state} recState=${record.recordingState}"
            )
        }
    }

    fun resumeAudioRecord() {
        synchronized(lock) {
            val r = mAudioRecord ?: return
            if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING && r.state == AudioRecord.STATE_INITIALIZED) {
                r.startRecording()
                AudioDiag.note("send-record-start", "recState=${r.recordingState}")
            }
        }
    }

    fun readAudioRecord(data: ByteArray): Int = synchronized(lock) {
        val r = mAudioRecord ?: return 0
        if (r.recordingState != AudioRecord.RECORDSTATE_RECORDING) return 0
        r.read(data, 0, data.size)
    }

    fun unInitAudioRecord() {
        synchronized(lock) {
            AudioDiag.note("send-record-release", "record=${mAudioRecord != null}")
            mAudioRecord?.runCatching { stop() }
            mAudioRecord?.runCatching { release() }
            mAudioRecord = null
        }
    }
}


