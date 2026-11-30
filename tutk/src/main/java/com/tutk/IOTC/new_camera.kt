//package com.tutk.IOTC
//
//import android.content.Context
//import android.graphics.Bitmap
//import android.net.Uri
//import android.os.Handler
//import android.os.Looper
//import android.os.Message
//import com.tutk.IOTC.camera.*
//import com.tutk.IOTC.listener.*
//import com.tutk.IOTC.status.PlayMode
//import com.tutk.IOTC.status.RecordStatus
//import com.tutk.IOTC.status.VoiceType
//import com.tutk.bean.TSupportStream
//import com.tutk.bean.TTimeZone
//import com.tutk.io.*
//import kotlinx.coroutines.*
//import kotlinx.coroutines.flow.catch
//import kotlinx.coroutines.flow.flow
//import kotlinx.coroutines.flow.flowOn
//import java.lang.ref.WeakReference
//import java.util.concurrent.CopyOnWriteArrayList
//import java.util.concurrent.atomic.AtomicInteger
//import java.util.concurrent.locks.ReentrantLock
//import kotlin.random.Random
//
///**
// * @Author: wangyj
// * @CreateDate: 2021/9/8
// * @Description: Camera 门面：管理 Session 连接、AVChannel 生命周期、回调分发
// */
//const val IOTC_CONNECT_ING = 9999
//
//open class Camera(
//    val uid: String,
//    var psw: String,
//    var viewAccount: String = "admin",
//    var newDevice: Boolean = false,
//    //音频PCM格式的大小是否固定在800
//    var isPcmAudioRecvSize800: Boolean = false
//) : IAVChannelListener {
//
//    private val TAG = "IOTCamera"
//
//    companion object {
//        private var LICENSE_KEY =
//            "AQAAAJcKNzG79jf0NVVLoZosyh0i7HZI145TDmu1i1i3wPJpFTzRiwx9TjiFmZqrFKW2X3brFrwHlnlFfxMJUdsAN5icYfMtNTRIGWOCHbf4E8src24NXxEz2r4Ti6tL4Kp2T4fzfWc5uLuqr0UG6ufEDWchSHBJMA+viECzPXMzAzH/al2k4sCDEVbd7wKHOF/3tQIXPuQA6ac6ZA=="
//
//        const val AUDIORECORD_PLAYBACKMODE = 1
//        const val AUDIORECORD_LIVEMODE = 2
//
//        var PORTRAIT_ORIENTATION = 1
//        var LANDS_ORIENTATION = 2
//
//        private var mAtoCameraCount = AtomicInteger(0)
//        private var mDefaultMaxCameraLimit = 8
//
//        const val DEFAULT_AV_CHANNEL = 0
//        const val DEFAULT_FRAMECOUNT = 30
//        const val CONNECTION_STATE_NONE = 0
//        const val CONNECTION_STATE_CONNECTING = 1
//        const val CONNECTION_STATE_CONNECTED = 2
//        const val CONNECTION_STATE_DISCONNECTED = 3
//        const val CONNECTION_STATE_UNKNOWN_DEVICE = 4
//        const val CONNECTION_STATE_WRONG_PASSWORD = 5
//        const val CONNECTION_STATE_TIMEOUT = 6
//        const val CONNECTION_STATE_UNSUPPORTED = 7
//        const val CONNECTION_STATE_CONNECT_FAILED = 8
//        const val CONNECTION_STATE_CLIENT_NOSUPPORT = 9
//        const val CONNECTION_STATE_DEV_SLEEP = 10
//        // 兼容旧拼写（CONNECTION_STATE_RECONNECT 为正确拼写）
//        const val CONNECTION_STATE_RECONENCT = 20
//
//        const val EXTRA_EVENT_FRAME_INFO = 11
//        const val EXTRA_EVENT_AUDIO_SUPPORT = 13
//        const val EXTRA_EVENT_RDSENDER = 14
//        const val EXTRA_EVENT_LOCAL_RECORD = 15
//        const val EXTRA_EVENT_HAD_CLEAN_VIDEOBUF = 16
//        const val EXTRA_EVENT_LOCAL_START_RECORD = 17
//        const val EXTRA_EVENT_LOCAL_STOP_RECORD = 18
//        const val EXTRA_EVENT_LOCAL_RECORD_READY = 1
//
//        const val CONNECTION_STATE_CLIENT_S_DEV_ISSLEEP = 0x9500
//        const val CONNECTION_STATE_CLIENT_S_ROUSEING = 0x9501
//        const val CONNECTION_STATE_CLIENT_S_WAKEUP_RUNNING = 0x9502
//        const val CONNECTION_STATE_CLIENT_S_DEV_ISWILLSLEEP_CANOT_ROUSE = 0x9503
//        const val CONNECTION_STATE_CLIENT_S_DEV_ISSLEEP_CANOT_ROUSE = 0x9504
//        const val CONNECTION_STATE_CLIENT_S_DEV_OTHER_STATUS = 0x9505
//        const val CONNECTION_STATE_CLIENT_S_DEV_OFFLINE = 0x9506
//
//        const val WAKEUP_RESULT_CLIENT_S_DEV_ISSLEEP = 0x9600
//        const val WAKEUP_RESULT_CLIENT_S_ROUSEING = 0x9601
//        const val WAKEUP_RESULT_CLIENT_S_WAKEUP_RUNNING = 0x9602
//        const val WAKEUP_RESULT_CLIENT_S_DEV_ISWILLSLEEP_CANOT_ROUSE = 0x9603
//        const val WAKEUP_RESULT_CLIENT_S_DEV_ISSLEEP_CANOT_ROUSE = 0x9604
//        const val WAKEUP_RESULT_CLIENT_S_DEV_OTHER_STATUS = 0x9605
//        const val WAKEUP_RESULT_CLIENT_S_DEV_OFFLINE = 0x9606
//        const val WAKEUP_RESULT_CLIENT_S_WAKEUP_EXIT = 0x9607
//        const val WAKEUP_RESULT_CLIENT_S_WAKEUP_20TIMES_UPDATESTATUS = 0x9608
//        var WAKEUP_CONNECT_MODE = 3
//
//        internal var IS_CHECK = true
//        internal var checkYCount = 100
//
//        fun setTutkKey(key: String) {
//            LICENSE_KEY = key
//        }
//
//        @Synchronized
//        fun init(): Int {
//            var ret = 0
//            val isInited = mAtoCameraCount.get()
//            Liotc.i("Camera", "init isInited=[$isInited]")
//            if (isInited == 0) {
//                val port: Int = (10000 + System.currentTimeMillis() % 10000).toInt()
//                val ley_ret = TUTKGlobalAPIs.TUTK_SDK_Set_License_Key(LICENSE_KEY)
//                Liotc.i("Camera", "init ley_ret=[$ley_ret]")
//
//                IOTCAPIs.IOTC_Setup_Session_Alive_Timeout(10)
//                ret = IOTCAPIs.IOTC_Initialize2(port)
//                IOTCAPIs.IOTC_WakeUp_Setup_Auto_WakeUp(1)
//                Liotc.i("Camera", "init IOTC_Initialize2() returns=[$ret]")
//                if (ret < 0) return ret
//
//                ret = RDTAPIs.RDT_Initialize()
//                Liotc.i("Camera", "init RDT_Initialize() returns=[$ret]")
//
//                ret = AVAPIs.avInitialize(mDefaultMaxCameraLimit * 16)
//                if (ret < 0) return ret
//                mAtoCameraCount.set(1)
//            }
//            return ret
//        }
//
//        @Synchronized
//        fun uninit(): Int {
//            var ret = 0
//            val isInit = mAtoCameraCount.get()
//            Liotc.i("Camera", "uninit isInit=[$isInit]")
//            if (isInit == 1) {
//                RDTAPIs.RDT_DeInitialize()
//                ret = AVAPIs.avDeInitialize()
//                Liotc.i("Camera", "uninit AVAPIs.avDeInitialize() resule=[$ret]")
//                ret = IOTCAPIs.IOTC_DeInitialize()
//                Liotc.i("Camera", "uninit IOTCAPIs.IOTC_DeInitialize() resule=[$ret]")
//                mAtoCameraCount.set(0)
//            }
//            return ret
//        }
//
//        private val mLanSearchLock = ReentrantLock()
//
//        fun SearchLAN(time: Int = 2500): Array<st_LanSearchInfo?>? {
//            if (mAtoCameraCount.get() == 0) {
//                throw RuntimeException("Camera no init,please init camera")
//            }
//            mLanSearchLock.lock()
//            return try {
//                val num = IntArray(1)
//                IOTCAPIs.IOTC_Lan_Search(num, time)
//            } finally {
//                mLanSearchLock.unlock()
//            }
//        }
//
//        fun setMaxCameraLimit(limit: Int) {
//            mDefaultMaxCameraLimit = limit
//        }
//
//        fun setCheck(check: Boolean) {
//            IS_CHECK = check
//        }
//
//        fun setCheckYCount(count: Int) {
//            checkYCount = count
//        }
//    }
//
//    // ---------------------------------------------------------------------
//    // 线程安全容器：所有跨线程访问的集合统一 CopyOnWriteArrayList
//    // ---------------------------------------------------------------------
//    private val mAVChannels = CopyOnWriteArrayList<AVChannel>()
//
//    private val mOnSessionChannelCallbacks = CopyOnWriteArrayList<OnSessionChannelCallback>()
//    private val mOnIOCallbacks = CopyOnWriteArrayList<OnIOCallback>()
//    private val mOnFrameCallbacks = CopyOnWriteArrayList<OnFrameCallback>()
//    private val mOnExtraCallbacks = CopyOnWriteArrayList<OnExtraCallback>()
//    private val mIAVChannelRecordStatus = CopyOnWriteArrayList<IAVChannelRecordStatus>()
//    private val mSendFileStatusCallbacks = CopyOnWriteArrayList<IVSendFileCallback>()
//    private val mDownloadFileStatusCallbacks = CopyOnWriteArrayList<IVDownloadFileCallback>()
//
//    private var mIVOTCListener: IVRegisterIOTCListener? = null
//
//    // ---- Session 状态（跨线程读写，全部 @Volatile）----
//    @Volatile
//    private var nGSID = -1
//
//    @Volatile
//    private var mSID = -1
//
//    @Volatile
//    private var mSessionMode = -1
//
//    @Volatile
//    private var connecting = false
//
//    // ---- 文件传输状态（同一 Camera 同时只允许一个 sendFile / downFile）----
//    @Volatile
//    private var mSendFileContext: WeakReference<Context?>? = null
//
//    @Volatile
//    private var mSendFile: String? = null
//
//    @Volatile
//    private var mSendFileUri: Uri? = null
//
//    @Volatile
//    private var mAvSendFileChannel: Int? = null
//
//    @Volatile
//    private var mDownloadFileContext: WeakReference<Context?>? = null
//
//    @Volatile
//    private var mDownloadDstFile: String? = null
//
//    @Volatile
//    private var mDownloadDstUri: Uri? = null
//
//    @Volatile
//    private var mDownloadSrcFile: String? = null
//
//    @Volatile
//    private var mAvDownloadFileChannel: Int? = null
//
//    private val mSupportStreamList = mutableListOf<TSupportStream>()
//
//    @Volatile
//    private var mTTimeZone: TTimeZone? = null
//
//    var onAudioListener: OnAudioListener? = null
//
//    /** 重连间隔 ms；0 表示不自动重连 */
//    @Volatile
//    private var mReconnectTime = 0L
//
//    fun setReconnectTime(reconnectTime: Long) {
//        mReconnectTime = reconnectTime
//    }
//
//    // ---------------------------------------------------------------------
//    // 主线程 Handler：固定 Looper.getMainLooper()，避免构造线程无 Looper NPE
//    // 只保留 OPT_RECONNECT（AVChannelRecv 已由 RecvIOJob 的 Main collect 保证主线程）
//    // ---------------------------------------------------------------------
//    private val OPT_RECONNECT = 1024
//
//    private val handler = object : Handler(Looper.getMainLooper()) {
//        override fun handleMessage(msg: Message) {
//            super.handleMessage(msg)
//            if (msg.what == OPT_RECONNECT) {
//                val obj = msg.obj
//                if (obj is Long) {
//                    connect(DEFAULT_AV_CHANNEL, "admin", obj)
//                }
//            }
//        }
//    }
//
//    /*----------------------------------注册/反注册------------------------------------------*/
//
//    fun registerSessionChannelCallback(callback: OnSessionChannelCallback?) {
//        callback ?: return
//        mOnSessionChannelCallbacks.addIfAbsent(callback)
//    }
//
//    fun unregisterSessionChannelCallback(callback: OnSessionChannelCallback?) {
//        callback ?: return
//        mOnSessionChannelCallbacks.remove(callback)
//    }
//
//    fun clearSessionChannelCallback() {
//        mOnSessionChannelCallbacks.clear()
//    }
//
//    fun registerIOCallback(callback: OnIOCallback?) {
//        callback ?: return
//        mOnIOCallbacks.addIfAbsent(callback)
//    }
//
//    fun unregisterIOCallback(callback: OnIOCallback?) {
//        callback ?: return
//        mOnIOCallbacks.remove(callback)
//    }
//
//    fun clearIOCallback() {
//        mOnIOCallbacks.clear()
//    }
//
//    fun registerFrameCallback(callback: OnFrameCallback?) {
//        callback ?: return
//        mOnFrameCallbacks.addIfAbsent(callback)
//    }
//
//    fun unregisterFrameCallback(callback: OnFrameCallback?) {
//        callback ?: return
//        mOnFrameCallbacks.remove(callback)
//    }
//
//    fun clearFrameCallback() {
//        mOnFrameCallbacks.clear()
//    }
//
//    fun registerExtraCallback(callback: OnExtraCallback?) {
//        callback ?: return
//        mOnExtraCallbacks.addIfAbsent(callback)
//    }
//
//    fun unregisterExtraCallback(callback: OnExtraCallback?) {
//        callback ?: return
//        mOnExtraCallbacks.remove(callback)
//    }
//
//    fun clearExtraCallback() {
//        mOnExtraCallbacks.clear()
//    }
//
//    fun registerIVOTCListener(listener: IVRegisterIOTCListener?) {
//        mIVOTCListener = listener
//    }
//
//    fun registerAVChannelRecordStatus(listener: IAVChannelRecordStatus?) {
//        listener ?: return
//        mIAVChannelRecordStatus.addIfAbsent(listener)
//    }
//
//    fun unRegisterAVChannelRecordStatus(listener: IAVChannelRecordStatus?) {
//        listener ?: return
//        mIAVChannelRecordStatus.remove(listener)
//    }
//
//    fun registerIVSendFileCallback(callback: IVSendFileCallback?) {
//        callback ?: return
//        mSendFileStatusCallbacks.addIfAbsent(callback)
//    }
//
//    fun unRegisterIVSendFileCallback(callback: IVSendFileCallback?) {
//        callback ?: return
//        mSendFileStatusCallbacks.remove(callback)
//    }
//
//    fun registerIVDownloadFileCallback(callback: IVDownloadFileCallback?) {
//        callback ?: return
//        mDownloadFileStatusCallbacks.addIfAbsent(callback)
//    }
//
//    fun unRegisterIVDownloadFileCallback(callback: IVDownloadFileCallback?) {
//        callback ?: return
//        mDownloadFileStatusCallbacks.remove(callback)
//    }
//
//    fun getSessionMode(): Int = mSessionMode
//
//    fun isNewApiDevice() = newDevice || uid.endsWith("111B")
//
//    fun getDeviceUid(): String {
//        return if (uid.endsWith("111B")) {
//            "${uid.substring(0, uid.length - 4)}111A"
//        } else uid
//    }
//
//    fun isSessionConnected(): Boolean = mSID >= 0
//
//    fun isChannelConnected(avChannel: Int): Boolean {
//        val ch = mAVChannels.firstOrNull { it.mChannel == avChannel } ?: return false
//        return mSID >= 0 && ch.mAvIndex >= 0
//    }
//
//    /*----------------------------------发送 IO------------------------------------------*/
//
//    fun sendIOCtrl(avChannel: Int, type: Int, data: ByteArray?) {
//        data ?: return
//        val avChannel =  mAVChannels.firstOrNull {
//
//            it.mChannel == avChannel
//        }
//        Liotc.d(TAG,"sendIOCtrl avChannel=${avChannel?.SID}  ${avChannel == null}")
//        avChannel?.IOCtrlQueue?.Enqueue(type, data)
//    }
//
//    /**
//     * 高频控制命令：队列内部 isAutoRemoveBuf 已负责上限，无需外部再判 getQueueSize。
//     */
//    fun sendFastIOCtrl(avChannel: Int, type: Int, data: ByteArray?) {
//        data ?: return
//        mAVChannels.firstOrNull { it.mChannel == avChannel }
//            ?.IOCtrlFastQueue?.Enqueue(type, data)
//    }
//
//    fun sendJsonCtrl(
//        avChannel: Int,
//        requestJson: String,
//        responseJson: Array<String>,
//        timeOut: Int = 5
//    ) {
//        if (requestJson.isEmpty()) return
//        mAVChannels.firstOrNull { it.mChannel == avChannel }
//            ?.IOCtrlJsonQueue?.Enqueue(requestJson, responseJson, timeOut)
//    }
//
//    /**
//     * 直接同步发送 JSON 请求。注意：会阻塞调用线程，必须在 IO 线程调用；
//     * 内部已切到 Dispatchers.IO，避免主线程 ANR。
//     * 与 SendIOJob 的 JSON 队列共享 mAvIndex，需调用方保证串行（或改用 sendJsonCtrl 走队列）。
//     */
//    suspend fun sendJsonCtrlWithResponse(
//        avChannel: Int,
//        requestJson: String,
//        responseJson: Array<String>,
//        timeOut: Int = 5
//    ): Int = withContext(Dispatchers.IO) {
//        if (requestJson.isEmpty()) return@withContext -1
//        val ch = mAVChannels.firstOrNull { it.mChannel == avChannel } ?: return@withContext -1
//        val mAvIndex = ch.mAvIndex
//        if (mAvIndex < 0) return@withContext mAvIndex
//        AVAPIs.avSendJSONCtrlRequest(mAvIndex, requestJson, responseJson, timeOut)
//    }
//
//    fun clearFastIoQueue(avChannel: Int) {
//        mAVChannels.firstOrNull { it.mChannel == avChannel }?.IOCtrlFastQueue?.removeAll()
//    }
//
//    fun clearJsonIoQueue(avChannel: Int) {
//        mAVChannels.firstOrNull { it.mChannel == avChannel }?.IOCtrlJsonQueue?.removeAll()
//    }
//
//    /*----------------------------------连接管理------------------------------------------*/
//
//    private fun _connect(delayTime: Long = 2000L) {
//        startConnectJob(delayTime)
//    }
//
//    fun disconnect() {
//        Liotc.d("disconnect", "disconnect size[${mAVChannels.size}] uid[$uid]")
//        handler.removeMessages(OPT_RECONNECT)
//
//        // 先停连接协程并等待其退出，避免协程把已关闭的 SID 写回
//        stopConnectJob()
//
//        // 快照遍历，避免 AVChannel.stop() 回调重入修改 mAVChannels
//        mAVChannels.toList().forEach { ch ->
//            ch.stop()
//            if (ch.mAvIndex >= 0) {
//                AVAPIs.avClientStop(ch.mAvIndex)
//            }
//        }
//        mAVChannels.clear()
//
//        mSendFileUri = null
//        mSendFile = null
//        mAvSendFileChannel = null
//        mSendFileContext = null
//
//        mSupportStreamList.clear()
//
//        if (nGSID >= 0) {
//            Liotc.d("disconnect", "IOTC_Connect_Stop_BySID")
//            IOTCAPIs.IOTC_Connect_Stop_BySID(nGSID)
//        }
//        nGSID = -1
//        if (mSID >= 0) {
//            Liotc.d("disconnect", "IOTC_Session_Close")
//            IOTCAPIs.IOTC_Session_Close(mSID)
//        }
//        mSID = -1
//    }
//
//    fun connect(
//        channel: Int = DEFAULT_AV_CHANNEL,
//        account: String = "admin",
//        delayTime: Long = 2000L,
//        setTime: Boolean = true
//    ) {
//        _connect(delayTime)
//        start(channel, account, psw, delayTime)
//        if (mTTimeZone == null) {
//            getTimeZone(channel, must = true)
//        }
//        if (setTime) {
//            setTime(channel, must = true)
//        }
//    }
//
//    fun reconnect(
//        channel: Int = DEFAULT_AV_CHANNEL,
//        account: String = "admin",
//        delayTime: Long = 2000L,
//        setTime: Boolean = true
//    ) {
//        Liotc.d("startConnectJob", "reconnect uid[$uid] channel=$channel")
//        disconnect()
//        connect(channel, account, delayTime, setTime)
//    }
//
//    /**
//     * 完整释放：disconnect + 清空所有回调 + 文件/下载状态。
//     * 调用方在 onDestroy 调，之后此 Camera 不可再用。
//     */
//    fun release() {
//        disconnect()
//        clearSessionChannelCallback()
//        clearIOCallback()
//        clearFrameCallback()
//        clearExtraCallback()
//        mIAVChannelRecordStatus.clear()
//        mSendFileStatusCallbacks.clear()
//        mDownloadFileStatusCallbacks.clear()
//        mIVOTCListener = null
//        onAudioListener = null
//        mTTimeZone = null
//        mSupportStreamList.clear()
//        mDownloadFileContext = null
//        mDownloadSrcFile = null
//        mDownloadDstUri = null
//        mDownloadDstFile = null
//        mAvDownloadFileChannel = null
//        handler.removeCallbacksAndMessages(null)
//    }
//
//    /*----------------------------------连接状态机------------------------------------------*/
//
//    private var connectJob: Job? = null
//    private val connectScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
//
//    /**
//     * 连接状态机重写：
//     * - 用单一 while 循环表达"连接 → 保持 → 断开 → 重试"
//     * - 不再 emit(IOTC_CONNECT_ING) 再 reconnect()（避免递归重建）
//     * - 所有阻塞 native 调用在 IO 线程，结果通过 emit 回到 Main
//     */
//    private fun startConnectJob(delayTime: Long = 500L) {
//        if (connectJob?.isActive == true) {
//            d("startConnectJob", "connectJob isActive")
//            return
//        }
//        connecting = true
//        connectJob?.cancel()
//        connectJob = null
//        connectJob = connectScope.launch {
//            flow {
//                delay(delayTime)
//                ensureActive()
//                runConnectLoop { emit(it) }
//            }.flowOn(Dispatchers.IO)
//                .catch { e ->
//                    if (e is CancellationException) throw e
//                    e("startConnectJob", "flow error=${e.message}")
//                }
//                .collect { event ->
//                    when (event) {
//                        ConnectEvent.Disconnected -> d("startConnectJob", "disconnected uid[$uid]")
//                        ConnectEvent.Reconnect -> reconnect(DEFAULT_AV_CHANNEL)
//                        is ConnectEvent.Status -> broadCameraSessionStatus(event.code)
//                    }
//                }
//        }
//    }
//
//    private sealed class ConnectEvent {
//        data class Status(val code: Int) : ConnectEvent()
//        object Disconnected : ConnectEvent()
//        object Reconnect : ConnectEvent()
//    }
//
//    private suspend fun runConnectLoop(emit: suspend (ConnectEvent) -> Unit) {
//        var firstConnect = true
//        var retryCount = 0
//        while (connecting && currentCoroutineContext().isActive) {
//            currentCoroutineContext().ensureActive()
//
//            // ---- 阶段 1：连接 ----
//            if (firstConnect || mSID < 0 || mSID == IOTC_CONNECT_ING) {
//                if (firstConnect) {
//                    emit(ConnectEvent.Status(CONNECTION_STATE_CONNECTING))
//                }
//                firstConnect = false
//
//                mSID = IOTC_CONNECT_ING
//                setAvChannelSid(IOTC_CONNECT_ING)
//
//                nGSID = IOTCAPIs.IOTC_Get_SessionID()
//                currentCoroutineContext().ensureActive()
//
//                if (nGSID >= 0) {
//                    mSID = if (isNewApiDevice()) {
//                        val input = St_IOTCConnectInput().apply {
//                            authenticationType = 0
//                            authKey = "00000000"
//                            timeout = 20
//                        }
//                        IOTCAPIs.IOTC_Connect_ByUIDEx(getDeviceUid(), nGSID, input)
//                    } else {
//                        IOTCAPIs.IOTC_Connect_ByUID_Parallel(getDeviceUid(), nGSID)
//                    }
//                    setAvChannelSid(mSID)
//                }
//                currentCoroutineContext().ensureActive()
//
//                when {
//                    mSID >= 0 -> {
//                        retryCount = 0
//                        emit(ConnectEvent.Status(CONNECTION_STATE_CONNECTED))
//                    }
//                    mSID == IOTCAPIs.IOTC_ER_CONNECT_IS_CALLING -> {
//                        delay(1000L)
//                        continue
//                    }
//                    mSID == IOTCAPIs.IOTC_ER_UNKNOWN_DEVICE ||
//                            mSID == IOTCAPIs.IOTC_ER_UNLICENSE ||
//                            mSID == IOTCAPIs.IOTC_ER_CAN_NOT_FIND_DEVICE -> {
//                        emit(ConnectEvent.Status(CONNECTION_STATE_UNKNOWN_DEVICE))
//                        break
//                    }
//                    mSID == IOTCAPIs.IOTC_ER_TIMEOUT -> {
//                        emit(ConnectEvent.Status(CONNECTION_STATE_TIMEOUT))
//                        break
//                    }
//                    mSID == IOTCAPIs.IOTC_ER_DEVICE_NOT_SECURE_MODE ||
//                            mSID == IOTCAPIs.IOTC_ER_DEVICE_SECURE_MODE -> {
//                        emit(ConnectEvent.Status(CONNECTION_STATE_UNSUPPORTED))
//                        break
//                    }
//                    else -> {
//                        emit(ConnectEvent.Status(CONNECTION_STATE_CONNECT_FAILED))
//                        break
//                    }
//                }
//            }
//
//            // ---- 阶段 2：保持连接，定时检查 ----
//            if (mSID >= 0 && mSID != IOTC_CONNECT_ING) {
//                delay(30000L)
//                if (!connecting || !currentCoroutineContext().isActive) break
//                if (mSID < 0 || mSID == IOTC_CONNECT_ING) continue
//
//                val stSInfoEx = St_SInfoEx()
//                val ret = IOTCAPIs.IOTC_Session_Check_Ex(mSID, stSInfoEx)
//                currentCoroutineContext().ensureActive()
//
//                if (ret >= 0) {
//                    mSessionMode = stSInfoEx.Mode.toInt()
//                } else if (ret == IOTCAPIs.IOTC_ER_REMOTE_TIMEOUT_DISCONNECT ||
//                    ret == IOTCAPIs.IOTC_ER_TIMEOUT
//                ) {
//                    mSID = -1
//                    setAvChannelSid(-1)
//                    emit(ConnectEvent.Status(CONNECTION_STATE_TIMEOUT))
//                } else {
//                    mSID = -1
//                    setAvChannelSid(-1)
//                    emit(ConnectEvent.Status(CONNECTION_STATE_CONNECT_FAILED))
//                }
//            }
//
//            // ---- 阶段 3：重试 ----
//            if (mSID < 0 && mReconnectTime >= 1000 && connecting &&
//                currentCoroutineContext().isActive
//            ) {
//                retryCount++
//                Liotc.d("startConnectJob", "reconnect retry=$retryCount uid[$uid] delay=$mReconnectTime")
//                delay(mReconnectTime)
//                if (connecting && currentCoroutineContext().isActive) {
//                    emit(ConnectEvent.Reconnect)
//                }
//                break
//            }
//        }
//        if (currentCoroutineContext().isActive) {
//            emit(ConnectEvent.Disconnected)
//        }
//    }
//
//    private fun stopConnectJob() {
//        connecting = false
//        if (nGSID >= 0) {
//            IOTCAPIs.IOTC_Connect_Stop_BySID(nGSID)
//        }
//        // cancelAndJoin 需 suspend；这里同步 cancel，join 交给调用方（disconnect 里已先停）
//        connectJob?.cancel()
//        connectJob = null
//    }
//
//    private fun setAvChannelSid(sid: Int) {
//        mAVChannels.forEach { it.setSid(sid) }
//    }
//
//    /*----------------------------------AVChannel 管理------------------------------------------*/
//
//    fun start(avChannel: Int, viewAccount: String, viewPasswd: String, delayTime: Long = 500) {
//        var channel = mAVChannels.firstOrNull { it.mChannel == avChannel }
//        if (channel == null) {
//            d(TAG, "mAVChannels add channel=$avChannel")
//            channel = AVChannel(avChannel, viewAccount, viewPasswd, getDeviceUid(), this, this)
//            channel.setSid(mSID)
//            mAVChannels.add(channel)
//        }
//        channel.start(delayTime)
//    }
//
//    internal fun getSid() = mSID
//
//    fun stop(avChannel: Int) {
//        val channel = mAVChannels.firstOrNull { it.mChannel == avChannel } ?: return
//        channel.stop()
//        if (channel.mAvIndex >= 0) {
//            AVAPIs.avClientStop(channel.mAvIndex)
//        }
//        mAVChannels.remove(channel)
//    }
//
//    internal fun setPlayMode(channel: Int, playMode: PlayMode = PlayMode.PLAY_LIVE) {
//        mAVChannels.firstOrNull { it.mChannel == channel }?.apply {
//            Liotc.d("PlaybackMonitor", "setPlayMode playMode=$playMode")
//            this.playMode = playMode
//        }
//    }
//
//    internal fun setVoiceType(channel: Int, voiceType: VoiceType = VoiceType.ONE_WAY_VOICE) {
//        mAVChannels.firstOrNull { it.mChannel == channel }?.setVoiceType(voiceType)
//    }
//
//    @Synchronized
//    internal fun startShow(
//        context: Context?,
//        channel: Int,
//        ratation: Int = 0,
//        withYuv: Boolean = false
//    ) {
//        mAVChannels.firstOrNull { it.mChannel == channel }
//            ?.startShow(context, ratation, withYuv)
//    }
//
//    @Synchronized
//    internal fun stopShow(channel: Int) {
//        mAVChannels.firstOrNull { it.mChannel == channel }?.stopShow()
//    }
//
//    @Synchronized
//    internal fun changeQualityStopDecoderVideo(channel: Int, changeing: Boolean = false) {
//        mAVChannels.firstOrNull { it.mChannel == channel }
//            ?.changeQualityStopDecoderVideo(changeing)
//    }
//
//    @Synchronized
//    internal fun setAudioTrackStatus(context: Context?, channel: Int, status: Boolean) {
//        mAVChannels.firstOrNull { it.mChannel == channel }
//            ?.setAudioTrackStatus(context, status, LocalRecordHelper.recording)
//    }
//
//    @Synchronized
//    internal fun setAudioRecordStatus(context: Context?, channel: Int, status: Boolean) {
//        mAVChannels.firstOrNull { it.mChannel == channel }?.setAudioRecordStatus(context, status)
//    }
//
//    internal fun releaseAudio(channel: Int) {
//        mAVChannels.firstOrNull { it.mChannel == channel }?.releaseAudio()
//    }
//
//    /*----------------------------------录像------------------------------------------*/
//
//    internal fun startRecord(
//        context: Context?,
//        channel: Int,
//        file: String?,
//        width: Int,
//        height: Int,
//        onResultCallback: OnResultCallback<RecordStatus>? = null
//    ) {
//        val ch = mAVChannels.firstOrNull { it.mChannel == channel }
//        if (ch == null) {
//            onResultCallback?.onResult(RecordStatus.VIDEO_CODEC_NULL)
//            return
//        }
//        LocalRecordHelper.startRecord(context, file, width, height, ch, onResultCallback)
//    }
//
//    internal fun stopRecord() {
//        Liotc.d("stopRecord", "stopRecord")
//        LocalRecordHelper.stopRecord()
//    }
//
//    /*----------------------------------文件传输------------------------------------------*/
//
//    fun sendFile(
//        context: Context?,
//        channel: Int,
//        name: String?,
//        alias: String?,
//        tracks: Int,
//        file: String?,
//        date: Long = System.currentTimeMillis() / 1000
//    ) {
//        if (name.isNullOrEmpty() || alias.isNullOrEmpty() || file.isNullOrEmpty() ||
//            mSendFileUri != null || !mSendFile.isNullOrEmpty()
//        ) {
//            onAVChannelSendFileStatus(SendFileStatus.RDSENDER_STATE_STOP, 0, 0, 0)
//            return
//        }
//        sendSendFileOrder(channel, name, alias, tracks, date)
//        mAvSendFileChannel = channel
//        mSendFile = file
//        mSendFileUri = null
//        mSendFileContext = WeakReference(context)
//    }
//
//    fun sendFileUri(
//        context: Context?,
//        channel: Int,
//        name: String?,
//        alias: String?,
//        tracks: Int,
//        file: Uri?,
//        date: Long = System.currentTimeMillis() / 1000
//    ) {
//        if (name.isNullOrEmpty() || alias.isNullOrEmpty() || file == null ||
//            mSendFileUri != null || !mSendFile.isNullOrEmpty()
//        ) {
//            onAVChannelSendFileStatus(SendFileStatus.RDSENDER_STATE_STOP, 0, 0, 0)
//            return
//        }
//        sendSendFileOrder(channel, name, alias, tracks, date)
//        mAvSendFileChannel = channel
//        mSendFileUri = file
//        mSendFile = null
//        mSendFileContext = WeakReference(context)
//    }
//
//    private fun startSendFile() {
//        val channel = mAVChannels.firstOrNull { it.mChannel == mAvSendFileChannel } ?: return
//        if (!mSendFile.isNullOrEmpty()) {
//            channel.startSendFile(mSendFileContext?.get(), mSendFile)
//        } else if (mSendFileUri != null) {
//            channel.startSendFile(mSendFileContext?.get(), mSendFileUri)
//        }
//    }
//
//    fun stopSendFile(channelIndex: Int) {
//        val channel = mAVChannels.firstOrNull { it.mChannel == channelIndex } ?: return
//        channel.releaseSendFile()
//        mSendFileContext = null
//        mSendFile = null
//        mSendFileUri = null
//        mAvSendFileChannel = null
//    }
//
//    fun downFile(context: Context?, channelIndex: Int, srcFile: FileDirectory, dstFile: String?) {
//        downFile(context, channelIndex, srcFile.file, dstFile)
//    }
//
//    fun downFile(context: Context?, channelIndex: Int, srcFile: String?, dstFile: String?) {
//        if (srcFile.isNullOrEmpty() || dstFile.isNullOrEmpty() ||
//            !mDownloadDstFile.isNullOrEmpty() || mDownloadDstUri != null ||
//            !mDownloadSrcFile.isNullOrEmpty()
//        ) {
//            onAVChanneldownloadFileStatus(
//                DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0, dstFile, null
//            )
//            return
//        }
//        mDownloadDstFile = dstFile
//        mDownloadFileContext = WeakReference(context)
//        mDownloadSrcFile = srcFile
//        mAvDownloadFileChannel = channelIndex
//        mDownloadDstUri = null
//        sendDownloadFileOrder(channelIndex)
//    }
//
//    fun downFile(context: Context?, channelIndex: Int, srcFile: FileDirectory, dstUri: Uri?) {
//        downFile(context, channelIndex, srcFile.file, dstUri)
//    }
//
//    fun downFile(context: Context?, channelIndex: Int, srcFile: String?, dstUri: Uri?) {
//        if (srcFile.isNullOrEmpty() || dstUri == null ||
//            !mDownloadDstFile.isNullOrEmpty() || mDownloadDstUri != null ||
//            !mDownloadSrcFile.isNullOrEmpty()
//        ) {
//            onAVChanneldownloadFileStatus(
//                DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0, null, dstUri
//            )
//            return
//        }
//        mDownloadDstUri = dstUri
//        mDownloadFileContext = WeakReference(context)
//        mDownloadSrcFile = srcFile
//        mAvDownloadFileChannel = channelIndex
//        mDownloadDstFile = null
//        sendDownloadFileOrder(channelIndex)
//    }
//
//    private fun startDownloadFile() {
//        val channel = mAVChannels.firstOrNull { it.mChannel == mAvDownloadFileChannel } ?: return
//        if (!mDownloadDstFile.isNullOrEmpty()) {
//            channel.startDownloadFile(mDownloadSrcFile, mDownloadDstFile)
//        } else if (mDownloadDstUri != null) {
//            channel.startDownloadFile(
//                mDownloadFileContext?.get(), mDownloadSrcFile, mDownloadDstUri
//            )
//        }
//    }
//
//    fun stopDownloadFile(channelIndex: Int) {
//        val channel = mAVChannels.firstOrNull { it.mChannel == channelIndex } ?: return
//        channel.releaseDownloadFile()
//        mDownloadFileContext = null
//        mDownloadSrcFile = null
//        mDownloadDstUri = null
//        mDownloadDstFile = null
//        mAvDownloadFileChannel = null
//    }
//
//    internal fun getAvChannel(avChannel: Int): AVChannel? =
//        mAVChannels.firstOrNull { it.mChannel == avChannel }
//
//    internal fun isMultiStreamSupport(channel: Int = 0) =
//        mAVChannels.firstOrNull { it.mChannel == channel }?.supportMultiStreamMode() ?: false
//
//    fun supportTimeZone() = mTTimeZone?.supportTimeZone ?: false
//    fun getTimeZoneGmtDiff() = mTTimeZone?.gmtDiff
//
//    fun getTimeZoneData(): TTimeZone? {
//        if (mTTimeZone == null) getTimeZone()
//        return mTTimeZone
//    }
//
//    fun getCheckYCount() = checkYCount
//
//    /*----------------------------------广播分发------------------------------------------*/
//
//    private fun broadCameraSessionStatus(status: Int) {
//        mOnSessionChannelCallbacks.forEach { it.receiveSessionInfo(this, status) }
//    }
//
//    private fun broadCameraChannelInfo(channel: Int, status: Int) {
//        mOnSessionChannelCallbacks.forEach { it.receiveChannelInfo(this, channel, status) }
//    }
//
//    private fun broadCameraReceiverIOCtrlData(channel: Int, type: Int, data: ByteArray?) {
//        when (type) {
//            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_PETS_AUDIO_FILE_SEND_RESP -> {
//                if (mAvSendFileChannel == channel) startSendFile()
//            }
//
//            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_GETSUPPORTSTREAM_RESP -> {
//                mSupportStreamList.clear()
//                if (data == null || data.size < 4 || channel != DEFAULT_AV_CHANNEL) return
//                if (isMultiStreamSupport(channel)) {
//                    var num = data.littleInt(0)
//                    val offset = 4
//                    val eachSize = 8
//                    if ((data.size - offset) / eachSize != num) {
//                        num = (data.size - offset) / eachSize
//                    }
//                    (0 until num).forEach { index ->
//                        val start = index * eachSize + offset
//                        val stream = TSupportStream(
//                            data.littleShort(start).toInt(),
//                            data.littleShort(start + 2).toInt()
//                        )
//                        mSupportStreamList.add(stream)
//                        start(stream.channel, viewAccount, psw)
//                    }
//                }
//            }
//
//            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_DOWNLOAD_FILE_RESP -> {
//                if (mAvDownloadFileChannel == channel) startDownloadFile()
//            }
//
//            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_GET_TIMEZONE_RESP -> {
//                data.parseTimeZone()?.let { mTTimeZone = it }
//            }
//
//            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_SET_TIMEZONE_RESP -> {
//                data.parseTimeZone()?.let { mTTimeZone = it }
//            }
//        }
//
//        mOnIOCallbacks.forEach {
//            it.receiveIOCtrlData(this, channel, type, data)
//        }
//    }
//
//    private fun broadCameraReceiveExtraInfo(
//        channel: Int,
//        type: Int,
//        recvFrame: Int,
//        dispFrame: Int
//    ) {
//        mOnExtraCallbacks.forEach { it.receiveExtraInfo(this, channel, type, recvFrame, dispFrame) }
//    }
//
//    private fun broadCameraReceiverFrameData(channel: Int, bitmap: Bitmap?) {
//        mOnFrameCallbacks.forEach { it.receiveFrameData(this, channel, bitmap) }
//    }
//
//    private fun broadCameraReceiverFrameData(channel: Int, bitmap: Bitmap?, time: Long) {
//        mOnFrameCallbacks.forEach { it.receiveFrameData(this, channel, bitmap, time) }
//    }
//
//    private fun broadCameraReceiverFrameDataTime(time: Long) {
//        mOnFrameCallbacks.forEach { it.receiveFrameDataTime(time) }
//    }
//
//    private fun broadCameraReceiverFrameInfo(
//        channel: Int,
//        bitRate: Int,
//        franRate: Int,
//        onlineNumber: Int,
//        frameCount: Int,
//        incompleteFrameCount: Int
//    ) {
//        mOnFrameCallbacks.forEach {
//            it.receiveFrameInfo(
//                this, channel, bitRate.toLong(), franRate,
//                onlineNumber, frameCount, incompleteFrameCount
//            )
//        }
//    }
//
//    /*----------------------------------IAVChannelListener 实现------------------------------------------*/
//
//    override fun onAVChannelStatus(channel: Int, status: Int) {
//        broadCameraChannelInfo(channel, status)
//    }
//
//    override fun onAVChannelRecv(channel: Int, type: Int, data: ByteArray?) {
//        // RecvIOJob 的 collect 已在 Main，直接分发
//        broadCameraReceiverIOCtrlData(channel, type, data)
//    }
//
//    override fun onAVChannelReceiveExtraInfo(
//        channel: Int,
//        type: Int,
//        recvFrame: Int,
//        dispFrame: Int
//    ) {
//        broadCameraReceiveExtraInfo(channel, type, recvFrame, dispFrame)
//    }
//
//    override fun onAVChannelReceiverFrameData(channel: Int, bitmap: Bitmap?) {
//        broadCameraReceiverFrameData(channel, bitmap)
//    }
//
//    override fun onAVChannelReceiverFrameData(channel: Int, bitmap: Bitmap?, time: Long) {
//        broadCameraReceiverFrameData(channel, bitmap, time)
//    }
//
//    override fun onAVChannelReceiverFrameDataTime(time: Long) {
//        broadCameraReceiverFrameDataTime(time)
//    }
//
//    override fun onAVChannelReceiverFrameInfo(
//        channel: Int,
//        bitRate: Int,
//        franRate: Int,
//        onlineNumber: Int,
//        frameCount: Int,
//        incompleteFrameCount: Int
//    ) {
//        broadCameraReceiverFrameInfo(
//            channel, bitRate, franRate, onlineNumber, frameCount, incompleteFrameCount
//        )
//    }
//
//    override fun onAVChannelRecordStatus(status: RecordStatus, file: String?, time: Int) {
//        mIAVChannelRecordStatus.forEach { it.onAVChannelRecordStatus(status, file, time) }
//    }
//
//    override fun onAVChannelSendFileStatus(
//        status: SendFileStatus,
//        total: Int,
//        sendTotal: Int,
//        progress: Int
//    ) {
//        mSendFileStatusCallbacks.forEach {
//            it.onAvChannelSendFileStatus(status, total, sendTotal, progress)
//        }
//    }
//
//    override fun onAVChanneldownloadFileStatus(
//        status: DownLoadFileStatus,
//        total: Int,
//        downloadTotal: Int,
//        progress: Int,
//        dstFilePath: String?,
//        dstUri: Uri?
//    ) {
//        mDownloadFileStatusCallbacks.forEach {
//            it.onAvChannelDownloadFileStatus(
//                status, total, downloadTotal, progress, dstFilePath, dstUri
//            )
//        }
//        if (status == DownLoadFileStatus.DOWNLOAD_STATE_FINISH ||
//            status == DownLoadFileStatus.DOWNLOAD_STATE_CANCEL ||
//            status == DownLoadFileStatus.DOWNLOAD_STATE_CLOSED ||
//            status == DownLoadFileStatus.DOWNLOAD_STATE_ERROR
//        ) {
//            mDownloadDstFile = null
//            mDownloadDstUri = null
//            mDownloadSrcFile = null
//            mAvDownloadFileChannel = null
//            mDownloadFileContext = null
//        }
//    }
//
//    override fun onListenerStatus(status: Boolean) {
//        onAudioListener?.onListenerStatus(status)
//    }
//
//    override fun onTalkStatus(status: Boolean) {
//        onAudioListener?.onTalkStatus(status)
//    }
//
//    override fun onAudioRecordVolume(volume: Double) {
//        onAudioListener?.onAudioRecordVolume(volume)
//    }
//
//    /*----------------------------------日志------------------------------------------*/
//
//    private fun d(tag: String, msg: String) = Liotc.d(tag, "$msg   uid[$uid]")
//    private fun i(tag: String, msg: String) = Liotc.i(tag, "$msg   uid[$uid]")
//    private fun e(tag: String, msg: String) = Liotc.e(tag, "$msg   uid[$uid]")
//}