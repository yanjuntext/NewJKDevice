package com.tutk.IOTC.camera

import com.tutk.IOTC.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import java.util.concurrent.atomic.AtomicBoolean

/**
 * @Author: wangyj
 * @CreateDate: 2021/11/20
 * @Description: IO 命令
 */

class RecvInfo(val type: Int, val data: ByteArray)

// ---------------------------------------------------------------------------
// 内部常量与结果类型
// ---------------------------------------------------------------------------

private object IoConst {
    const val CONNECT_RETRY_DELAY_MS = 500L
    const val CONNECT_LOOP_DELAY_MS = 1000L
    const val CONNECTING_MAX_COUNT = 50
    const val OFFLINE_MAX_COUNT = 20
    const val AV_START_TIMEOUT_SEC = 20
    const val AV_START_RESEND = 1

    const val IO_RECV_BUF_SIZE = 4096
    const val IO_RECV_TIMEOUT_MS = 500
    const val IO_IDLE_DELAY_MS = 100L
    const val SEND_IDLE_DELAY_MS = 20L

    const val SERV_BIT_18 = 1L shl 18
    const val SERV_BIT_20 = 1L shl 20
    const val SERV_BIT_21 = 1L shl 21
    const val SERV_BIT_22 = 1L shl 22

    fun isSupport(servType: Long, value: Long) = servType and value == value
}

private sealed class StartResult {
    object Connected : StartResult()
    object Timeout : StartResult()
    object WrongPassword : StartResult()
    object ChannelInUse : StartResult()
    object NotInitialized : StartResult()
    object Unsupported : StartResult()
    object ShouldBreak : StartResult()
    data class Retry(val code: Int) : StartResult()
}

// ---------------------------------------------------------------------------
// 连接设备
// ---------------------------------------------------------------------------

/**
 * 连接设备 Job。
 *
 * 语义（恢复旧代码）：
 * - [StartJob] 只负责 avClientStartEx 建立 AV channel。
 * - 连上后 [StartResult.Connected] → isRunning=false; return，不再循环保持。
 *   避免对同一 mSID + mChannel 第二次 avClientStartEx 返回 -20027
 *   (AV_ER_IOTC_CHANNEL_IN_USED) 导致 emit(RECONENCT) → 上层 reconnect() 死循环。
 */
class StartJob(
    val avChannel: AVChannel?,
    @Volatile var isRunning: Boolean = false,
    var iavChannelStatus: IAVChannelListener?,
    var delayTime: Long = IoConst.CONNECT_RETRY_DELAY_MS
) {
    private val TAG = "StartJob"
    private var runJob: Job? = null

    @Volatile
    private var mSID = -1

    private val released = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun setSid(sid: Int) {
        mSID = sid
    }

    fun start() {
        if (runJob?.isActive == true) {
            d(TAG, "StartJob is Running,not rerun")
            return
        }
        released.set(false)
        isRunning = true
        runJob?.cancel()
        runJob = scope.launch {
            flow {
                while (isActive) {
                    delay(delayTime)
                    ensureActive()
                    runConnectLoop { emit(it) }
                    if (!isRunning) break
                }
            }.flowOn(Dispatchers.IO)
                .catch { e ->
                    if (e is CancellationException) throw e
                    e(TAG, "StartJob flow error=${e.message}")
                }
                .collect {
                    iavChannelStatus?.onAVChannelStatus(avChannel?.mChannel ?: 0, it)
                }
        }
    }

    private suspend fun runConnectLoop(emit: suspend (Int) -> Unit) {
        var connectingIndex = 0
        var offlineIndex = 0
        try {
            while (isRunning && currentCoroutineContext().isActive) {
                avChannel?.refreshSid()

                if (mSID == IOTC_CONNECT_ING || mSID < 0) {
                    connectingIndex++
                    d(TAG, "mSID[$mSID],connectingIndex=[$connectingIndex]")
                    if (connectingIndex > IoConst.CONNECTING_MAX_COUNT) {
                        emit(Camera.CONNECTION_STATE_CONNECT_FAILED)
                        connectingIndex = 0
                    }
                    delay(IoConst.CONNECT_LOOP_DELAY_MS)
                    continue
                }

                if (isAvClientReady()) {
                    d(TAG, "already connected, exit loop mSID=$mSID avIndex=${avChannel?.mAvIndex}")
                    isRunning = false
                    return
                }

                currentCoroutineContext().ensureActive()
                val result = tryStartAvClient(emit)
                currentCoroutineContext().ensureActive()

                when (result) {
                    StartResult.Connected -> {
                        connectingIndex = 0
                        offlineIndex = 0
                        d(TAG, "connected, exit loop mSID=$mSID avIndex=${avChannel?.mAvIndex}")
                        isRunning = false
                        return
                    }
                    StartResult.Timeout -> {
                        emit(Camera.CONNECTION_STATE_TIMEOUT)
                        delay(IoConst.CONNECT_LOOP_DELAY_MS)
                    }
                    StartResult.WrongPassword -> {
                        emit(Camera.CONNECTION_STATE_WRONG_PASSWORD)
                        isRunning = false
                        releaseAvClient()
                        return
                    }
                    StartResult.ChannelInUse -> {
                        d(TAG, "channel in use, retry later")
                        delay(IoConst.CONNECT_LOOP_DELAY_MS)
                    }
                    StartResult.NotInitialized -> {
                        d(TAG, "AV module has not been initialized")
                        isRunning = false
                        releaseAvClient()
                        return
                    }
                    StartResult.Unsupported -> {
                        emit(Camera.CONNECTION_STATE_CLIENT_NOSUPPORT)
                        isRunning = false
                        releaseAvClient()
                        return
                    }
                    StartResult.ShouldBreak -> {
                        isRunning = false
                        releaseAvClient()
                        return
                    }
                    is StartResult.Retry -> {
                        offlineIndex++
                        d(TAG, "mSID[$mSID],offlineIndex=[$offlineIndex],ret=${result.code}")
                        if (offlineIndex > IoConst.OFFLINE_MAX_COUNT) {
                            emit(Camera.CONNECTION_STATE_CONNECT_FAILED)
                            offlineIndex = 0
                        }
                        delay(IoConst.CONNECT_LOOP_DELAY_MS)
                    }
                }
            }
        } finally {
            isRunning = false
        }
    }

    private fun isAvClientReady(): Boolean {
        val channel = avChannel ?: return false
        return mSID >= 0 && mSID != IOTC_CONNECT_ING && channel.mAvIndex >= 0
    }

    private suspend fun tryStartAvClient(emit: suspend (Int) -> Unit): StartResult {
        val channel = avChannel ?: return StartResult.ShouldBreak

        if (isAvClientReady()) return StartResult.Connected

        val inConfig = St_AVClientStartInConfig().apply {
            iotc_session_id = mSID
            iotc_channel_id = channel.mChannel
            account_or_identity = channel.mViewAcc
            password_or_token = channel.mViewPwd
            security_mode = 0
            timeout_sec = IoConst.AV_START_TIMEOUT_SEC
            resend = IoConst.AV_START_RESEND
        }
        val outConfig = St_AVClientStartOutConfig()

        val avIndex = AVAPIs.avClientStartEx(inConfig, outConfig)
        val servType = outConfig.server_type.toLong()
        d(TAG, "avIndex=[$avIndex],servType=[$servType],outConfig=$outConfig")

        return when {
            avIndex == AVAPIs.AV_ER_NOT_INITIALIZED -> StartResult.NotInitialized
            avIndex >= 0 -> {
                channel.mAvIndex = avIndex
                channel.mServiceType = servType
                emit(Camera.CONNECTION_STATE_CONNECTED)
                val allSupported =
                    IoConst.isSupport(servType, IoConst.SERV_BIT_18) &&
                            IoConst.isSupport(servType, IoConst.SERV_BIT_20) &&
                            IoConst.isSupport(servType, IoConst.SERV_BIT_21) &&
                            IoConst.isSupport(servType, IoConst.SERV_BIT_22)
                if (!allSupported && Camera.IS_CHECK) StartResult.Unsupported
                else StartResult.Connected
            }
            avIndex == AVAPIs.AV_ER_IOTC_CHANNEL_IN_USED -> {
                d(TAG, "avClientStartEx channel in use (-20027), will retry")
                StartResult.ChannelInUse
            }
            avIndex == AVAPIs.AV_ER_REMOTE_TIMEOUT_DISCONNECT ||
                    avIndex == AVAPIs.AV_ER_TIMEOUT -> StartResult.Timeout
            avIndex == AVAPIs.AV_ER_WRONG_VIEWACCorPWD -> {
                d(TAG, "password error acc=${channel.mViewAcc} pwd=${channel.mViewPwd}")
                StartResult.WrongPassword
            }
            else -> StartResult.Retry(avIndex)
        }
    }

    private fun releaseAvClient() {
        if (!released.compareAndSet(false, true)) return
        val channel = avChannel ?: return
        if (mSID >= 0) {
            d(TAG, "avClientExit mSID=[$mSID],channel[${channel.mChannel}]")
            AVAPIs.avClientExit(mSID, channel.mChannel)
        }
    }

    fun stop() {
        isRunning = false
        runJob?.cancel()
        runJob = null
        d(TAG, "stop---------")
        releaseAvClient()
    }

    private fun d(tag: String, msg: String) = Liotc.d(tag, "$msg   uid[${avChannel?.uid}]")
    private fun i(tag: String, msg: String) = Liotc.i(tag, "$msg   uid[${avChannel?.uid}]")
    private fun e(tag: String, msg: String) = Liotc.e(tag, "$msg   uid[${avChannel?.uid}]")
}

// ---------------------------------------------------------------------------
// 接收数据线程
// ---------------------------------------------------------------------------

class RecvIOJob(
    val avChannel: AVChannel?,
    @Volatile var isRunning: Boolean = false,
    var iavChannelStatus: IAVChannelListener?
) {
    private val TAG = "RecvJob"
    private var runJob: Job? = null

    @Volatile
    private var mSID = -1

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private val ioCtrlTypeBuf = IntArray(1)
    private val ioCtrlBuf = ByteArray(IoConst.IO_RECV_BUF_SIZE)

    fun setSid(sid: Int) {
        mSID = sid
    }

    private fun isJobActive() = runJob?.isActive == true

    fun start() {
        if (runJob?.isActive == true) {
            e(TAG, "runJob is Running ")
            return
        }
        stop()

        runJob = scope.launch {
            flow {
                isRunning = true
                avChannel?.refreshSid()

                while (isRunning && isJobActive() && isNotReady()) {
                    ensureActive()
                    avChannel?.refreshSid()
                    delay(IoConst.CONNECT_LOOP_DELAY_MS)
                }

                while (isRunning && isJobActive()) {
                    ensureActive()
                    avChannel?.refreshSid()
                    val channel = avChannel ?: break
                    if (mSID < 0 || channel.mAvIndex < 0) {
                        delay(IoConst.CONNECT_LOOP_DELAY_MS)
                        continue
                    }

                    val nRet = AVAPIs.avRecvIOCtrl(
                        channel.mAvIndex,
                        ioCtrlTypeBuf,
                        ioCtrlBuf,
                        ioCtrlBuf.size,
                        IoConst.IO_RECV_TIMEOUT_MS
                    )
                    ensureActive()

                    d(TAG, "avRecvIOCtrl avIndex[${channel.mAvIndex}] nRet=[$nRet] mChannel[${channel.mChannel}]")

                    if (nRet >= 0) {
                        val type = ioCtrlTypeBuf[0]
                        val data = ioCtrlBuf.copyOf(nRet)

                        // ★ 补回旧日志：avio recv 原始信息
                        d(
                            TAG,
                            "tutkio AVAPIs.avRecvIOCtrl  avio recv size=[$nRet]," +
                                    "onAVChannelRecv emit -----avRecvIOCtrl(" +
                                    "${channel.mAvIndex},0x${type.toHexString()},${data.getHex()})"
                        )

                        handleIOCtrl(channel, type, data)
                        emit(RecvInfo(type, data))
                    } else {
                        delay(IoConst.IO_IDLE_DELAY_MS)
                    }
                }
            }.flowOn(Dispatchers.IO)
                .catch { e ->
                    if (e is CancellationException) throw e
                    isRunning = false
                    e(TAG, "RecvIOJob flow error=${e.message}")
                }
                .collect { info ->
                    iavChannelStatus?.onAVChannelRecv(
                        avChannel?.mChannel ?: -1,
                        info.type,
                        info.data
                    )
                }
        }
    }

    private fun isNotReady(): Boolean {
        val ch = avChannel ?: return true
        return ch.SID < 0 || ch.mAvIndex < 0 || ch.SID == IOTC_CONNECT_ING
    }

    private fun handleIOCtrl(channel: AVChannel, type: Int, data: ByteArray) {
        if (type == AVIOCTRLDEFs.IOTYPE_USER_IPCAM_GETAUDIOOUTFORMAT_RESP) {
            val ch = Packet.byteArrayToInt_Little(data, 0)
            val format = Packet.byteArrayToInt_Little(data, 4)
            d(TAG, "channel[$ch],audioCodec[$format]")
            if (channel.mChannel == ch) channel.mAudioCodec = format
        } else if (type == AVIOCTRLDEFs.IOTYPE_USER_IPCAM_GETSTREAMCTRL_RESP) {
            d(TAG, "IOTYPE_USER_IPCAM_GETSTREAMCTRL_RESP")
        }
    }

    fun stop() {
        isRunning = false
        runJob?.cancel()
        runJob = null
        d(TAG, "stop---------")
    }

    private fun d(tag: String, msg: String) = Liotc.d(tag, "$msg   uid[${avChannel?.uid}]")
    private fun i(tag: String, msg: String) = Liotc.i(tag, "$msg   uid[${avChannel?.uid}]")
    private fun e(tag: String, msg: String) = Liotc.e(tag, "$msg   uid[${avChannel?.uid}]")
}

// ---------------------------------------------------------------------------
// 发送数据线程
// ---------------------------------------------------------------------------

class SendIOJob(
    val avChannel: AVChannel?,
    @Volatile var isRunning: Boolean = false,
    var iavChannelStatus: IAVChannelListener?
) {
    private val TAG = "SendIOJob"
    private var runJob: Job? = null

    @Volatile
    private var mSID = -1

    private val released = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun setSid(sid: Int) {
        mSID = sid
    }

    fun start() {
        if (runJob?.isActive == true) {
            d(TAG, "SendIOJob is Running,not rerun")
            return
        }
        released.set(false)
        isRunning = true
        runJob?.cancel()
        runJob = scope.launch {
            while (isActive) {
                ensureActive()
                avChannel?.refreshSid()

                while (isRunning && isActive
                    && (mSID < 0 || (avChannel?.mAvIndex ?: -1) < 0)
                ) {
                    ensureActive()
                    avChannel?.refreshSid()
                    delay(IoConst.CONNECT_LOOP_DELAY_MS)
                }
                if (!isRunning || !isActive) break

                val channel = avChannel ?: break
                val avIndex = channel.mAvIndex
                if (avIndex < 0) continue

                // ★ 补回旧日志：首包延迟命令
                d(TAG, "avSendIOCtrl avIndex[$avIndex]")
                AVAPIs.avSendIOCtrl(
                    avIndex,
                    AVAPIs.IOTYPE_INNER_SND_DATA_DELAY,
                    Packet.intToByteArray_Little(0),
                    4
                )

                while (isRunning && isActive) {
                    ensureActive()
                    avChannel?.refreshSid()
                    val idx = avChannel?.mAvIndex ?: -1
                    if (mSID < 0 || idx < 0) {
                        delay(IoConst.CONNECT_LOOP_DELAY_MS)
                        continue
                    }
                    if (!sendOne(channel, idx)) {
                        delay(IoConst.SEND_IDLE_DELAY_MS)
                    }
                }
                if (!isRunning) break
            }
            releaseSender()
        }
    }

    private fun sendOne(channel: AVChannel, avIndex: Int): Boolean {
        // ---- common 队列 ----
        channel.IOCtrlQueue?.poll()?.let { data ->
            val ret = AVAPIs.avSendIOCtrl(
                avIndex,
                data.IOCtrlType,
                data.IOCtrlBuf,
                data.IOCtrlBuf?.size ?: 0
            )
            if (ret >= 0) {
                // ★ 补回旧日志
                d(
                    TAG,
                    "tutkio avSendIOCtrl avio send size=${data.IOCtrlBuf?.size ?: 0} " +
                            "($avIndex,0x${data.IOCtrlType.toHexString()},${data.IOCtrlBuf?.getHex()})"
                )
            } else {
                d(
                    TAG,
                    "tutkio avSendIOCtrl failed : [$ret],0x${data.IOCtrlType.toHexString()}"
                )
            }
            return true
        }

        // ---- fast 队列 ----
        channel.IOCtrlFastQueue?.poll()?.let { data ->
            val ret = AVAPIs.avSendIOCtrl(
                avIndex,
                data.IOCtrlType,
                data.IOCtrlBuf,
                data.IOCtrlBuf?.size ?: 0
            )
            if (ret >= 0) {
                d(
                    TAG,
                    "tutkio avSendIOCtrl fastIO  avio send " +
                            "($avIndex,0x${data.IOCtrlType.toHexString()},${data.IOCtrlBuf?.getHex()})"
                )
            } else {
                d(
                    TAG,
                    "tutkio avSendIOCtrl fastIO failed : [$ret],0x${data.IOCtrlType.toHexString()}"
                )
            }
            return true
        }

        // ---- json 队列 ----
        channel.IOCtrlJsonQueue?.poll()?.let { data ->
            val ret = AVAPIs.avSendJSONCtrlRequest(
                avIndex,
                data.requestJson,
                data.responseJson,
                data.timeOut
            )
            if (ret >= 0) {
                d(
                    TAG,
                    "tutkio avSendIOCtrl jsonIO  avio send (${avIndex},request=${data.requestJson}})"
                )
                data.responseJson.forEach {
                    d(
                        TAG,
                        "tutkio avSendIOCtrl jsonIO  avio send (${avIndex},response=${it}})"
                    )
                }
            } else {
                d(
                    TAG,
                    "tutkio avSendIOCtrl jsonIO failed : [$ret],request=${data.requestJson}"
                )
                data.responseJson.forEach {
                    d(
                        TAG,
                        "tutkio avSendIOCtrl jsonIO failed : [$ret],response=${it}"
                    )
                }
            }
            return true
        }
        return false
    }

    private fun releaseSender() {
        if (!released.compareAndSet(false, true)) return
        val channel = avChannel ?: return
        d(TAG, "avSendIOCtrlExit avIndex[${channel.mAvIndex}]")
        if (channel.mAvIndex >= 0) {
            AVAPIs.avSendIOCtrlExit(channel.mAvIndex)
        }
    }

    fun stop() {
        isRunning = false
        runJob?.cancel()
        runJob = null
        d(TAG, "stop---------")
        releaseSender()
    }

    private fun d(tag: String, msg: String) = Liotc.d(tag, "$msg   uid[${avChannel?.uid}]")
    private fun i(tag: String, msg: String) = Liotc.i(tag, "$msg   uid[${avChannel?.uid}]")
    private fun e(tag: String, msg: String) = Liotc.e(tag, "$msg   uid[${avChannel?.uid}]")
}