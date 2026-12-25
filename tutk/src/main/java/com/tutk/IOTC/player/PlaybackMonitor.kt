package com.tutk.IOTC.player

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.Rect
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Message
import android.os.SystemClock
import android.provider.MediaStore
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewConfiguration
import androidx.lifecycle.LifecycleObserver
import com.tutk.IOTC.AVAPIs
import com.tutk.IOTC.AVIOCTRLDEFs
import com.tutk.IOTC.Camera
import com.tutk.IOTC.FrameBitmapPool
import com.tutk.IOTC.Liotc
import com.tutk.IOTC.listener.IAVChannelRecordStatus
import com.tutk.IOTC.listener.OnFrameCallback
import com.tutk.IOTC.listener.OnIOCallback
import com.tutk.IOTC.listener.OnResultCallback
import com.tutk.IOTC.listener.OnSessionChannelCallback
import com.tutk.IOTC.status.PlayMode
import com.tutk.IOTC.status.PlaybackStatus
import com.tutk.IOTC.status.RecordStatus
import com.tutk.IOTC.status.VoiceType
import com.tutk.bean.TEvent
import com.tutk.io.getAudioCodec
import com.tutk.io.parsePlayBack
import com.tutk.io.playback
import com.tutk.io.playbackSeekToPercent
import com.tutk.utils.PermissionUtil
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * @Author: wangyj
 * @CreateDate: 2021/12/8
 * @Description:回放播放器
 */
class PlaybackMonitor @JvmOverloads constructor(
    context: Context,
    attr: AttributeSet?,
    defStyle: Int = 0
) : SurfaceView(context, attr, defStyle), LifecycleObserver, SurfaceHolder.Callback, OnIOCallback,
    OnSessionChannelCallback, OnFrameCallback {

    //播放新的视频
    private val OPT_RESTART_NEW_EVENT = 2134

    private val TAG = PlaybackMonitor::class.java.simpleName

    private var mPlayMode: PlayMode = PlayMode.PLAY_BACK
    private var mVoiceType: VoiceType = VoiceType.ONE_WAY_VOICE

    private val DEFAULT_MAX_ZOOM_SCALE = 3.0F


    private val NONE = 0
    private val DRAG = 1
    private val ZOOM = 2

    private val mPaint = Paint()
    private var nScreenWidth = 0
    private var nScreenHeight = 0

    private var mPinchedMode = NONE
    private val mStartPoint = PointF()
    private val mCurrentPoint = PointF()


    private var mOrigDist = 0f
    private var mLastZoomTime = 0L

    /**判定双指/滑动的最小距离*/
    private val mTouchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var mCurrentScale = 1.0f
    private var mCurrentMaxScale = DEFAULT_MAX_ZOOM_SCALE

    private var mGestureDetector: GestureDetector? = null
    private var mSurHolder: SurfaceHolder? = null

    private var vLeft = 0
    private var vTop = 0
    private var vRight = 0
    private var vBottom = 0

    private val mRectCanvas = Rect()
    private val mRectMonitor = Rect()
    private val mMoveRect = Rect()

    private var mLastFrame: Bitmap? = null
    private var mCamera: Camera? = null
    private var mAvChannel = -1

    private var mCurVideoWidth = 0
    private var mCurVideoHeight = 0

    private var mRenderJob: Job? = null

    private val mStartClickPoint = PointF()

    private var mBitmapWidth = 0
    private var mBitmapHeight = 0


    private var isRunning = false


    private var mOnClickListener: OnClickListener? = null

    private var isFullScreen = false

    private var mAVChannelRecordStatus: IAVChannelRecordStatus? = null


    var isRecording = false

    private var mRecordEvent: TEvent? = null
    private var mRecordDuration: Int = 0
    private var mRecordIndex: Int = 0

    private var mPlaybackStatus: PlaybackStatus? = null

    private var mOnPlaybackCallback: OnPlayBackCallback? = null

    //总时长
    private var mVideoTotalTime = 0

    //已播放时长
    private var mVideoPlayTime = 0

    //音频监听开关
    private var mAudioTrackStatus: Boolean = true

    private var mPlayTimeJob: Job? = null
    private var mPlayTimeRunning = false

    /**是否使用libyuv解析图片*/
    var withYuv = false

    private var mSeekTime = 0

    /**已发出、但还没收到响应的 STOP 命令数：这些 STOP 响应属于已经废弃的旧会话，不能再去影响当前回放*/
    private var mPendingStopResp = 0

    /**最近一次发出 START 命令的时刻*/
    private var mLastStartCmdAt = 0L

    /**最近一次发出 STOP 命令的时刻*/
    private var mLastStopCmdAt = 0L

    /**最近一次发出「影响播放进度」的命令（START/SEEK/恢复）的时刻，用于避免把定位耗时误判成卡死*/
    private var mLastPlayCmdAt = 0L

    /**STOP 响应有效期，超过则认为不是本次 STOP 命令的响应*/
    private val STOP_RESP_VALID_MS = 5000L

    /**进度允许超出总时长的容差，超过则认为是设备时间戳异常*/
    private val PROGRESS_JUMP_TOLERANCE_MS = 3000L

    /**播放中连续这么久收不到任何视频帧，认为回放已经卡死（设备不再推数据）*/
    private val PLAYBACK_STALL_MS = 5000L

    /**进度距离总时长这么近时，数据停止视为「正常播放结束」而不是卡死*/
    private val PLAYBACK_END_TOLERANCE_MS = 1500L

    /**两次自动恢复之间的最小间隔*/
    private val PLAYBACK_RECOVER_COOLDOWN_MS = 10_000L

    /**同一次回放最多自动恢复次数，超过则上报错误由界面处理*/
    private val PLAYBACK_RECOVER_MAX = 2

    /**回放卡死看门狗*/
    private var mWatchdogJob: Job? = null

    /**最近一次收到视频帧（设备时间戳回调）的时刻，用于卡死检测*/
    private var mLastFrameDataAt = 0L

    /**最近一次自动恢复的时刻*/
    private var mLastRecoverAt = 0L

    /**本次回放已自动恢复的次数*/
    private var mRecoverCount = 0

    /**自动恢复流程里自己发出的 STOP 的响应：只做内部清理，不能当成"播放结束"回调给界面*/
    private var mRecoveringStopResp = false

    /**自动恢复 STOP 响应的有效窗口，超过则认为标志已失效*/
    private val RECOVER_STOP_RESP_VALID_MS = 2500L

    /**
     * 用户已请求暂停。
     * 设备卡死时连 PAUSE 响应都可能收不到，[mPlaybackStatus] 会一直是 PLAYING，
     * 靠这个标志让看门狗和自动恢复让路，避免「用户点了暂停，画面自己又播起来」
     */
    private var mPauseIntent = false

    /**自动恢复流程里等待发送的 START，用户暂停或离开页面时要能取消*/
    private var mRecoverStartRunnable: Runnable? = null

    private var canDraw = false
    private var mMonitorThread: MonitorThread? = null

    /**是否使用设备端返回的播放进度*/
    var userDeviceStatusBarTime = false
    private var firstStatusBarTime = -1L
    private var mCurrentDeviceStatusBar = 0

    /**是否是新的录像方式*/
    var meoofRecord: Boolean = false

    /**是否是新的进度方式*/
    var isNewTimeDuration: Boolean = false

    private var isSeekTo = false
    private var seekToTime = -1

    private var isRegisterEarphonesReceiver = false
    private var earPhoneReceiver: EarphonesReceiver? = null
    private lateinit var audioManager: AudioManager

    var isDefaultFullScreen = false

    private var isFirstFullScreen = false

    /**宽高比例（实际生效的比例）*/
    private var widthRation = 16
    private var heightRation = 9

    /**手动设置的比例，供 useFrameRatio 关闭时使用*/
    private var manuallyWidthRation = 16
    private var manuallyHeightRation = 9

    /**是否按视频帧(bitmap)的宽高比显示，默认关闭，关闭时使用 setWidthHeightRation 设置的比例（默认 16:9）*/
    private var useFrameRatio = false

    /**
     * 是否首次显示时按比例铺满屏幕（超出部分裁剪）。
     * 关闭后首次显示按真实宽高比完整显示画面（横屏/竖屏都会留出黑边）。
     */
    fun setDefaultFull(isFull: Boolean) {
        isDefaultFullScreen = isFull
    }

    init {
        mSurHolder = holder
        mSurHolder?.addCallback(this)
        isLongClickable = true
//        mGestureDetector = GestureDetector(this)
        mGestureDetector =
            GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    e1: MotionEvent?,
                    e2: MotionEvent,
                    velocityX: Float,
                    velocityY: Float
                ): Boolean {
                    Liotc.d("PlaybackMonitor", "onFling 1")
                    if (mRectCanvas.left != vLeft || mRectCanvas.top != vTop || mRectCanvas.right != vRight || mRectCanvas.bottom != vBottom)
                        return false
                    Liotc.d("PlaybackMonitor", "onFling 2")
                    return false
                }

                //双击
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (nScreenWidth <= 0 || nScreenHeight <= 0) return true
                    //显示区域不小于屏幕说明当前是铺满状态，双击归位；否则双击铺满
                    val isFull = mRectCanvas.width() >= nScreenWidth &&
                            mRectCanvas.height() >= nScreenHeight
                    Liotc.d("PlaybackMonitor", "onDoubleTap isFull[$isFull] rect=$mRectCanvas")
                    if (isFull) {
                        scaleToOrigin()
                    } else {
                        _setFullScreen()
                    }
                    return true
                }

                //单击：等到双击超时、确认没有第二下之后再回调，避免双击时先触发两次单击
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    Liotc.d("PlaybackMonitor", "onSingleTapConfirmed")
                    mOnClickListener?.onClick(this@PlaybackMonitor)
                    return true
                }
            })
    }

    //重新播放或者播放新的
    private var isRestartPlayback = false
    private var newRecordEvent: TEvent? = null
    private var newRecordEventDuration: Int = 0
    private var newRecordEventIndex: Int = 0

    private val handler = object : Handler(Looper.myLooper()!!) {
        override fun handleMessage(msg: Message) {
            super.handleMessage(msg)

            Liotc.d(
                TAG,
                "restartPlayback handleMessage=${msg.what} isRestartPlayback=$isRestartPlayback"
            )

            if (msg.what == OPT_RESTART_NEW_EVENT) {
                Liotc.d(TAG, "restartPlayback handleMessage isRestartPlayback=${isRestartPlayback}")
                if (isRestartPlayback) {
                    newRecordEvent?.let { event ->
                        mRecordEvent = event
                        mRecordDuration = newRecordEventDuration
                        mRecordIndex = newRecordEventIndex
                        newRecordEvent = null
                        newRecordEventDuration = 0
                        newRecordEventIndex = 0
                        swapFrame(null)
                        isReleaseCanvas = true
                        Liotc.d(TAG, "restartPlayback handleMessage mAvChannel=$mAvChannel")
                        if (mAvChannel < 0) {
                            Liotc.d(
                                TAG,
                                "restartPlayback handleMessage mAvChannel=$mAvChannel  1111"
                            )
                            mRecordEvent?.let {
                                Liotc.d(
                                    TAG,
                                    "restartPlayback handleMessage mAvChannel=$mAvChannel  mPlaybackStatus=$mPlaybackStatus  2222"
                                )
                                if (mPlaybackStatus == null || mPlaybackStatus == PlaybackStatus.ERROR) {
                                    Liotc.d(
                                        TAG,
                                        "restartPlayback handleMessage mAvChannel=$mAvChannel  mPlaybackStatus=$mPlaybackStatus  33333"
                                    )
                                    mCamera.playback(
                                        type = PlaybackStatus.START,
                                        time = it,
                                        duration = mRecordDuration,
                                        index = mRecordIndex
                                    )
                                    mLastStartCmdAt = SystemClock.uptimeMillis()
                                }
                            }
                        }
                    }
                }
            }
        }
    }


    /**
     * 设置宽高比例（仅在 [setUseFrameRatio] 关闭时生效）
     */
    fun setWidthHeightRation(widthRation: Int, heightRation: Int) {
        if (widthRation <= 0 || heightRation <= 0) return
        manuallyWidthRation = widthRation
        manuallyHeightRation = heightRation
        if (useFrameRatio) return
        this.widthRation = widthRation
        this.heightRation = heightRation
        relayoutVideoRect()
    }

    /**
     * 是否使用视频帧(bitmap)的宽高比显示，默认关闭。
     * 开启后首次收到帧（以及切分辨率时）以帧的真实宽高比显示，横屏/竖屏都按比例居中，不拉伸画面；
     * 关闭后恢复使用 [setWidthHeightRation] 设置的比例（默认 16:9）。
     */
    fun setUseFrameRatio(use: Boolean) {
        if (useFrameRatio == use) return
        useFrameRatio = use
        if (use) {
            //已经有帧的情况下立即生效，不必等到下一帧或切分辨率
            updateRatio(mBitmapWidth, mBitmapHeight)
        } else {
            widthRation = manuallyWidthRation
            heightRation = manuallyHeightRation
        }
        Liotc.d("PlaybackMonitor", "setUseFrameRatio [$use] wr=$widthRation hr=$heightRation")
        relayoutVideoRect()
    }

    /**
     * 比例变化后按新比例重算显示区域，并保持当前的铺满/原始显示状态。
     */
    private fun relayoutVideoRect() {
        synchronized(this) {
            if (nScreenWidth <= 0 || nScreenHeight <= 0) return
            val wasFullScreen = mRectCanvas.left <= 0 && mRectCanvas.top <= 0 &&
                    mRectCanvas.right >= nScreenWidth && mRectCanvas.bottom >= nScreenHeight
            applyOriginRect()
            //保持铺满状态，或应用宿主调用 setFullScreen() 后待生效的铺满
            if (wasFullScreen || isFullScreen) {
                _setFullScreen()
            }
        }
    }

    /**
     * 根据视频帧宽高更新显示比例。
     * 首次收到帧以及视频分辨率变化时调用，保证按真实画面宽高比显示（横屏、竖屏都适用）。
     * [useFrameRatio] 关闭时不做处理，继续使用手动设置的比例。
     * @return 显示比例是否发生变化
     */
    private fun updateRatio(w: Int, h: Int): Boolean {
        if (!useFrameRatio) return false
        if (w <= 0 || h <= 0) return false
        val g = gcd(w, h)
        val newWidthRation = w / g
        val newHeightRation = h / g
        if (newWidthRation == widthRation && newHeightRation == heightRation) {
            return false
        }
        widthRation = newWidthRation
        heightRation = newHeightRation
        Liotc.d(
            "PlaybackMonitor",
            "updateRatio [${w}x${h}] -> [${widthRation}:${heightRation}]"
        )
        return true
    }

    private fun gcd(a: Int, b: Int): Int {
        var x = abs(a)
        var y = abs(b)
        while (y != 0) {
            val t = x % y
            x = y
            y = t
        }
        return if (x == 0) 1 else x
    }

    /**
     * 按宽高比居中计算原始显示区域，并记录缩放复位基准(vLeft/vTop/vRight/vBottom)。
     * 画面比屏幕"矮"时以宽度为基准、上下留黑边；画面比屏幕"窄"（如竖屏）时以高度为基准、左右留黑边。
     */
    private fun applyOriginRect() {
        if (nScreenWidth <= 0 || nScreenHeight <= 0 || widthRation <= 0 || heightRation <= 0) {
            return
        }
        val cHeight = nScreenWidth.toLong() * heightRation / widthRation
        if (cHeight >= nScreenHeight) {
            //高度超出，则以高度为基准并左右居中
            val cWidth = (nScreenHeight.toLong() * widthRation / heightRation).toInt()
            val space = (nScreenWidth - cWidth) / 2
            mRectCanvas.set(space, 0, cWidth + space, nScreenHeight)
        } else {
            //以宽度为基准并上下居中
            val height = cHeight.toInt()
            val space = (nScreenHeight - height) / 2
            mRectCanvas.set(0, space, nScreenWidth, height + space)
        }

        vLeft = mRectCanvas.left
        vTop = mRectCanvas.top
        vRight = mRectCanvas.right
        vBottom = mRectCanvas.bottom

        mCurrentScale = 1f
    }

    /**设置充满全屏（按比例放大到铺满屏幕，超出部分裁剪）*/
    private fun _setFullScreen() {
        Liotc.d("PlaybackMonitor", "_setFullScreen wr=$widthRation hr=$heightRation")
        if (nScreenWidth > 0 && nScreenHeight > 0 && widthRation > 0 && heightRation > 0) {
            isFullScreen = false
            val cHeight = nScreenWidth.toLong() * heightRation / widthRation
            if (cHeight >= nScreenHeight) {
                //竖屏画面（或以高为基准）：铺满宽，上下裁剪并居中
                val ratio = cHeight * 1.0f / nScreenHeight
                val space = ((cHeight - nScreenHeight) / 2).toInt()
                mCurrentScale = ratio
                mRectCanvas.set(0, -space, nScreenWidth, cHeight.toInt() - space)
            } else {
                //以宽为基准：铺满高，左右裁剪并居中
                val cWidth = (nScreenHeight.toLong() * widthRation / heightRation).toInt()
                val ratio = cWidth * 1.0f / nScreenWidth
                val space = (cWidth - nScreenWidth) / 2
                mCurrentScale = ratio
                mRectCanvas.set(-space, 0, cWidth - space, nScreenHeight)
            }
            //铺满所需的倍数可能超过用户设置的最大倍数，这里保底，保证铺满后仍可双指缩放
            if (mCurrentScale > mCurrentMaxScale) {
                mCurrentMaxScale = mCurrentScale
            }
        }
    }

    /**设置充满全屏*/
    fun setFullScreen() {
        isFullScreen = true
    }

    fun setNowFullScreen() {
        _setFullScreen()
    }

    /**缩放至原始大小*/
    private fun scaleToOrigin() {
        applyOriginRect()
    }

    /**横向可滑动的最小 left：铺满屏幕时限制在屏幕内，未铺满时限制在原始显示区域内*/
    private fun minLeftOf(rect: Rect): Int =
        if (rect.width() >= nScreenWidth) nScreenWidth - rect.width() else vRight - rect.width()

    /**横向可滑动的最大 left*/
    private fun maxLeftOf(rect: Rect): Int =
        if (rect.width() >= nScreenWidth) 0 else vLeft

    /**纵向可滑动的最小 top*/
    private fun minTopOf(rect: Rect): Int =
        if (rect.height() >= nScreenHeight) nScreenHeight - rect.height() else vBottom - rect.height()

    /**纵向可滑动的最大 top*/
    private fun maxTopOf(rect: Rect): Int =
        if (rect.height() >= nScreenHeight) 0 else vTop

    /**
     * 约束显示区域：不能移出屏幕；画面小于屏幕时不允许滑动，也就是黑边区域不能拖动。
     */
    private fun clampRectInBounds(rect: Rect) {
        if (nScreenWidth <= 0 || nScreenHeight <= 0) return
        //注意：这里必须用 rect 自身的宽高，不能用 View 的 width/height（那会把显示区域强行改成控件大小）
        val width = rect.width()
        val height = rect.height()
        if (width <= 0 || height <= 0) return

        val minLeft = minLeftOf(rect)
        val maxLeft = maxLeftOf(rect)
        val minTop = minTopOf(rect)
        val maxTop = maxTopOf(rect)

        var left = rect.left
        var top = rect.top
        if (left < minLeft) left = minLeft
        if (left > maxLeft) left = maxLeft
        if (top < minTop) top = minTop
        if (top > maxTop) top = maxTop

        rect.set(left, top, left + width, top + height)
    }

    /**
     * 画面是否已放大（即可以拖动）。
     * 用显示区域与原始区域的尺寸比较，避免依赖可能被夹取过的 mCurrentScale。
     */
    private fun isVideoCanMove(): Boolean {
        val originWidth = vRight - vLeft
        val originHeight = vBottom - vTop
        if (originWidth <= 0 || originHeight <= 0) return false
        return mRectCanvas.width() > originWidth || mRectCanvas.height() > originHeight
    }

    /**
     * 控制父布局是否拦截触摸事件。
     * - 画面放大/缩放且还能继续滑动时禁止父布局拦截，否则 ViewPager、ScrollView 等会先一步拦截，
     *   导致画面拖动失效、与父布局滑动冲突；
     * - 画面滑到边缘后恢复父布局拦截，把手势交还给父布局继续滑动；
     * - 画面未放大时直接把手势交给父布局。
     */
    private fun disallowParentIntercept(disallow: Boolean) {
        parent?.requestDisallowInterceptTouchEvent(disallow)
    }

    /**设置最大缩放倍数*/
    fun setMaxZoom(max: Float) {
        mCurrentMaxScale = max
    }

    /**
     * 必须调用此方法 回复才能正常运行
     */
    fun startPlayback(
        camera: Camera?,
        event: TEvent?,
        duration: Int = 0,
        index: Int = 0,
        playBackCallback: OnPlayBackCallback?
    ) {
        Liotc.d(TAG, "restartPlayback startPlayback 111")
        mRecordEvent = event
        mRecordDuration = duration
        mRecordIndex = index
        mOnPlaybackCallback = playBackCallback
        mCamera = camera
        //新的手动播放：自动恢复次数重新计数
        mRecoverCount = 0
        mLastRecoverAt = 0L
        mPauseIntent = false
        cancelPendingRecoverStart()

        mCamera?.registerSessionChannelCallback(this)
        mCamera?.registerIOCallback(this)
        mCamera?.registerFrameCallback(this)
        registerAVChannelRecordStatus(mAVChannelRecordStatus)
//        renderJob()
        if (mAvChannel < 0) {
            mRecordEvent?.let {
                if (mPlaybackStatus != PlaybackStatus.STOP && mPlaybackStatus != PlaybackStatus.START) {
                    mCamera.playback(
                        type = PlaybackStatus.START,
                        time = it,
                        duration = duration,
                        index = index
                    )
                    mLastStartCmdAt = SystemClock.uptimeMillis()
                }
            }
        }
    }

    //重新播放或者播放新的
    fun restartPlayback(
        camera: Camera? = null,
        event: TEvent?,
        duration: Int = 0,
        index: Int = 0,
        delay: Long = 500L,
        playBackCallback: OnPlayBackCallback?
    ) {
        Liotc.d(TAG, "restartPlayback 1111")
        isSeekTo = false
        mSeekTime = 0
        //新的手动播放：自动恢复次数重新计数
        mRecoverCount = 0
        mLastRecoverAt = 0L
        mPauseIntent = false
        cancelPendingRecoverStart()
        if (mRecordEvent == null) {
            startPlayback(camera, event, duration, index, playBackCallback)
            return
        }
        Liotc.d(TAG, "restartPlayback 22222")
        if (isRecording) {
            stopRecord()
        }
        destroyRendjob()
        stop()
        isReleaseCanvas = true
        if (mCamera == null) {
            mCamera = camera
            mCamera?.registerSessionChannelCallback(this)
            mCamera?.registerIOCallback(this)
            mCamera?.registerFrameCallback(this)
            registerAVChannelRecordStatus(mAVChannelRecordStatus)
        }
        if (mOnPlaybackCallback == null) {
            mOnPlaybackCallback = playBackCallback
        }
        Liotc.d(TAG, "restartPlayback 3333 isRestartPlayback=$isRestartPlayback")
        handler.removeMessages(OPT_RESTART_NEW_EVENT)
        isRestartPlayback = true
        newRecordEvent = event
        newRecordEventDuration = duration
        newRecordEventIndex = index
        swapFrame(null)
        isReleaseCanvas = true
        handler.sendEmptyMessageDelayed(OPT_RESTART_NEW_EVENT, delay)
        Liotc.d(TAG, "restartPlayback 4444 isRestartPlayback=$isRestartPlayback")
    }


    fun changePlayStatus() {
        Liotc.d(
            TAG,
            "restartPlayback changePlayStatus 111 mPlaybackStatus=$mPlaybackStatus pauseIntent=$mPauseIntent"
        )
        if (mAvChannel >= 0 && (mPlaybackStatus == PlaybackStatus.PLAYING || mPlaybackStatus == PlaybackStatus.PAUSE)) {
            mRecordEvent?.let {
                if (mPlaybackStatus == PlaybackStatus.PLAYING) {
                    //用户要暂停：立刻记下意图并取消自动恢复里还没发出的 START，
                    //否则 400ms 后那条 START 会把暂停「复活」，画面自己在跑
                    mPauseIntent = true
                    cancelPendingRecoverStart()
                    //设备已经不推帧时 PAUSE 响应也可能收不到，本地先把进度计时停掉
                    stopPlayTime()
                } else {
                    mPauseIntent = false
                }
                Liotc.d(TAG, "restartPlayback changePlayStatus 222")
                mCamera.playback(type = PlaybackStatus.PAUSE, time = it)
            }
        } else if ((mAvChannel < 0 && mPlaybackStatus == null) || (mPlaybackStatus == PlaybackStatus.ERROR)) {
            mRecordEvent?.let {
                if (mRecoverStartRunnable != null) {
                    //自动恢复正处在「STOP 已发、START 未发」的间隙，界面此时还显示播放中，
                    //用户点的其实是暂停：不能把回放重新拉起来
                    Liotc.d(TAG, "restartPlayback changePlayStatus 恢复间隙中的暂停，不重新拉起回放")
                    mPauseIntent = true
                    cancelPendingRecoverStart()
                    stopPlayTime()
                    return@let
                }
                //从暂停点续播：START 响应回来后会自动 seek 回暂停位置，
                //否则设备会从文件开头重新推，进度条也会回到 0
                if (mPauseIntent && mVideoTotalTime > 0 && mVideoPlayTime > 0) {
                    isSeekTo = true
                    mSeekTime = mVideoPlayTime
                }
                mPauseIntent = false
                Liotc.d(TAG, "restartPlayback changePlayStatus 333")
                mCamera.playback(
                    type = PlaybackStatus.START,
                    time = it,
                    duration = mRecordDuration,
                    index = mRecordIndex
                )
                mLastStartCmdAt = SystemClock.uptimeMillis()
            }
        }
    }

    /**
     * 暂停、开始播放
     */
    private fun pause() {
        if (mAvChannel >= 0 && mPlaybackStatus == PlaybackStatus.PLAYING) {
            mRecordEvent?.let {
                Liotc.d(TAG, "restartPlayback pause 111")
                mPauseIntent = true
                cancelPendingRecoverStart()
                mCamera.playback(type = PlaybackStatus.PAUSE, time = it)
            }
        }
    }

    /**
     * 暂停播放后回复播放
     */
    private fun resume() {
        if (mAvChannel >= 0 && mPlaybackStatus == PlaybackStatus.PAUSE) {
            mRecordEvent?.let {
                Liotc.d(TAG, "restartPlayback resume 111")
                mPauseIntent = false
                mCamera.playback(type = PlaybackStatus.PAUSE, time = it)
                mLastPlayCmdAt = SystemClock.uptimeMillis()
            }
        }
    }

    fun seekTo(seekTime: Int) {
        if (mAvChannel >= 0 && mVideoTotalTime > 0) {
            mRecordEvent?.let {
                Liotc.d(TAG, "restartPlayback seekTo 111")
                AVAPIs.avClientCleanAudioBuf(mAvChannel)
                mSeekTime = seekTime
                mLastPlayCmdAt = SystemClock.uptimeMillis()
                val percent = ((mSeekTime * 1.0 / mVideoTotalTime) * 100).toInt()
                mCamera.playbackSeekToPercent(time = it, percent = percent)
            }
        } else if (mAvChannel == -1) {

            mRecordEvent?.let {
                isSeekTo = true

                Liotc.d(TAG, "restartPlayback seekTo 111")
                AVAPIs.avClientCleanAudioBuf(mAvChannel)
                mSeekTime = seekTime
                val percent = ((mSeekTime * 1.0 / mVideoTotalTime) * 100).toInt()
                mCamera.playbackSeekToPercent(time = it, percent = percent)
            }
        }
    }

    fun seekTo(
        camera: Camera? = null,
        event: TEvent?,
        duration: Int = 0,
        index: Int = 0,
        delay: Long = 500L,
        playBackCallback: OnPlayBackCallback?,
        seekTime: Int
    ) {
        if (mAvChannel >= 0 && mVideoTotalTime > 0) {
            mRecordEvent?.let {
                Liotc.d(TAG, "restartPlayback seekTo 111")
                AVAPIs.avClientCleanAudioBuf(mAvChannel)
                mSeekTime = seekTime
                mLastPlayCmdAt = SystemClock.uptimeMillis()
                val percent = ((mSeekTime * 1.0 / mVideoTotalTime) * 100).toInt()
                mCamera.playbackSeekToPercent(time = it, percent = percent)
            }
        } else if (mAvChannel == -1) {

            restartPlayback(camera, event, duration, index, delay, playBackCallback)
            isSeekTo = true
            mSeekTime = seekTime

        }
    }

    /**
     * 停止播放
     * 释放播放资源
     */
    private fun stop() {
//        if (mAvChannel >= 0 && mPlaybackStatus != PlaybackStatus.STOP) {
        Liotc.d(TAG, "restartPlayback stop mAvChannel=$mAvChannel")
        stopPlaybackWatchdog()
        if (mAvChannel >= 0) {
            releaseAudio()
            Liotc.d(TAG, "stop1")
            mRecordEvent?.let {
                if (mPlaybackStatus != PlaybackStatus.STOP) {
                    Liotc.d(TAG, "restartPlayback stop 111")
                    Liotc.d(TAG, "stop 2")
                    Liotc.d("PlaybackMonitor", "receiveFrameDataTime stop playback")
                    mCamera.playback(type = PlaybackStatus.STOP, time = it)
                    //记录 STOP 命令的发出情况，用于后续丢弃迟到的 STOP 响应
                    mPendingStopResp++
                    mLastStopCmdAt = SystemClock.uptimeMillis()
                }
            }
            Liotc.d(TAG, "stop 3")
            if (isRecording) {
                stopRecord()
            }
            Liotc.d(TAG, "stop 4")
//            setAudioTrackStatus(false)
            Liotc.d(TAG, "stop 5")
            stopShow()
            Liotc.d(TAG, "stop 6")
            mCamera?.stop(mAvChannel)
            Liotc.d(TAG, "stop 7")
            //释放音频资源
            releaseAudio()

            stopPlayTime()
            mAvChannel = -1
            mPlaybackStatus = null
//            mOnPlaybackCallback = null
        } else {
            mPlaybackStatus = null
        }
    }

    /**
     * 判断收到的 STOP/END 响应是否属于已经废弃的旧会话：
     * 发出 STOP 之后又重新发起了 START（重启回放），此时迟到的 STOP/END 响应不能再去影响当前会话
     */
    private fun isStaleStopResp(): Boolean {
        if (mPendingStopResp <= 0) return false
        if (SystemClock.uptimeMillis() - mLastStopCmdAt > STOP_RESP_VALID_MS) {
            mPendingStopResp = 0
            return false
        }
        return mLastStartCmdAt > mLastStopCmdAt
    }

    private fun startPlayTime() {
        if (userDeviceStatusBarTime) return
        mPlayTimeJob?.cancel()
        mPlayTimeJob = null
        mPlayTimeRunning = true


        mPlayTimeJob = GlobalScope.launch(Dispatchers.Main) {
            flow {
                while (mPlayTimeRunning) {
                    emit(1)
                    delay(1000)
                }
            }.flowOn(Dispatchers.IO)
                .collect {
                    if (mPlayTimeJob?.isActive == true) {
                        mVideoPlayTime++
                        mOnPlaybackCallback?.onPlayBackStatus(
                            mPlaybackStatus,
                            mVideoTotalTime,
                            mVideoPlayTime
                        )
                    }
                }
        }
    }

    private fun stopPlayTime() {
        mPlayTimeRunning = false
        mPlayTimeJob?.cancel()
        mPlayTimeJob = null
    }

    /**
     * 回放卡死看门狗。
     * 设备侧（文件读失败、回放被中断）或链路异常时，设备只是停止推数据，
     * 既不推帧也不发 STOP/END 响应，界面会一直停在最后一帧、进度条不动。
     * 这里主动检测「播放中长时间没有新帧」，按情况收尾或从当前位置重新拉起回放。
     */
    /**看门狗总开关，暂时屏蔽：置 false 时只记录不检测、不自动恢复*/
    private val PLAYBACK_WATCHDOG_ENABLED = false

    private fun startPlaybackWatchdog() {
        mLastFrameDataAt = SystemClock.uptimeMillis()
        if (!PLAYBACK_WATCHDOG_ENABLED) return
        if (mWatchdogJob?.isActive == true) return
        mWatchdogJob = GlobalScope.launch(Dispatchers.Main) {
            while (isActive) {
                runCatching { checkPlaybackStall() }
                delay(1000L)
            }
        }
    }

    private fun stopPlaybackWatchdog() {
        mWatchdogJob?.cancel()
        mWatchdogJob = null
        mLastFrameDataAt = 0L
    }

    private fun checkPlaybackStall() {
        val now = SystemClock.uptimeMillis()
        //非播放态（暂停/结束/切文件）不判定，顺便把基准时间推到现在
        if (mPlaybackStatus != PlaybackStatus.PLAYING) {
            mLastFrameDataAt = now
            return
        }
        //用户已点暂停但 PAUSE 响应还没回来（设备卡死时可能永远不回）：既要停止判定，
        //更不能自动恢复，否则会出现「已经暂停了画面又自己播起来」
        if (mPauseIntent) {
            mLastFrameDataAt = now
            return
        }
        if (mLastFrameDataAt == 0L) {
            mLastFrameDataAt = now
            return
        }
        val silent = now - mLastFrameDataAt
        if (silent < PLAYBACK_STALL_MS) {
            //已经稳定出图：恢复计数清零，一段长录像里偶发多次卡死也能继续自愈
            if (mRecoverCount > 0 && mLastRecoverAt > 0L &&
                now - mLastRecoverAt >= PLAYBACK_RECOVER_COOLDOWN_MS
            ) {
                mRecoverCount = 0
                mLastRecoverAt = 0L
                Liotc.d(TAG, "回放已恢复正常，自动恢复计数清零")
            }
            return
        }

        //刚发过 START/SEEK/恢复命令：设备定位、重新打开文件本身就要几秒，这段时间不算卡死
        val lastCmdAt = maxOf(mLastStartCmdAt, mLastPlayCmdAt, mLastStopCmdAt)
        if (lastCmdAt > 0L && now - lastCmdAt < PLAYBACK_STALL_MS) return

        //已经播到结尾附近：设备不再推数据属于正常结束（部分设备不回复 END 响应）
        if (mVideoTotalTime > 0 && mVideoPlayTime >= mVideoTotalTime - PLAYBACK_END_TOLERANCE_MS) {
            Liotc.d(TAG, "回放数据停止 silent=${silent}ms，已在结尾，按 END 处理")
            finishAsEnd()
            return
        }

        if (now - mLastRecoverAt < PLAYBACK_RECOVER_COOLDOWN_MS && mLastRecoverAt > 0L) return

        if (mRecoverCount >= PLAYBACK_RECOVER_MAX || mAvChannel < 0) {
            Liotc.e(
                TAG,
                "回放卡死 silent=${silent}ms progress=${mVideoPlayTime}/${mVideoTotalTime} " +
                        "recoverCount=${mRecoverCount}，上报错误"
            )
            mPlaybackStatus = PlaybackStatus.ERROR
            mOnPlaybackCallback?.onPlayBackStatus(
                PlaybackStatus.ERROR,
                mVideoTotalTime,
                mVideoPlayTime
            )
            stopPlaybackWatchdog()
            stopPlayTime()
            return
        }

        mRecoverCount++
        mLastRecoverAt = now
        //避免冷却期间重复触发
        mLastFrameDataAt = now
        Liotc.d(
            TAG,
            "回放卡死 silent=${silent}ms progress=${mVideoPlayTime}/${mVideoTotalTime} " +
                    "第${mRecoverCount}次自动恢复"
        )
        recoverPlayback()
    }

    /**取消自动恢复里还没发出的 START（用户点了暂停、离开页面、或重新发起播放时）*/
    private fun cancelPendingRecoverStart() {
        mRecoverStartRunnable?.let {
            handler.removeCallbacks(it)
            Liotc.d(TAG, "restartPlayback 取消待发送的自动恢复 START")
        }
        mRecoverStartRunnable = null
    }

    /**
     * 从当前进度重新拉起回放：先发 STOP 复位设备侧状态，再发 START，
     * START 响应回来后会按 [mSeekTime] 自动 seek 回原位置
     */
    private fun recoverPlayback() {
        val event = mRecordEvent ?: return
        val resumeTime = mVideoPlayTime.coerceIn(0, if (mVideoTotalTime > 0) mVideoTotalTime else Int.MAX_VALUE)
        if (mAvChannel >= 0) {
            runCatching { AVAPIs.avClientCleanAudioBuf(mAvChannel) }
        }
        isSeekTo = true
        mSeekTime = resumeTime
        //标记这次 STOP 是恢复流程自己发的，它的响应不能当成播放结束
        mRecoveringStopResp = true
        mCamera.playback(type = PlaybackStatus.STOP, time = event)
        mPendingStopResp++
        mLastStopCmdAt = SystemClock.uptimeMillis()
        cancelPendingRecoverStart()
        val startRunnable = Runnable {
            mRecoverStartRunnable = null
            //STOP 已经发出去了，这期间用户可能点了暂停：不能再把回放拉起来
            if (mPauseIntent || mPlaybackStatus == PlaybackStatus.PAUSE) {
                Liotc.d(TAG, "restartPlayback 自动恢复已被用户暂停，不再重启回放")
                return@Runnable
            }
            mPlaybackStatus = PlaybackStatus.PLAYING
            mCamera.playback(
                type = PlaybackStatus.START,
                time = event,
                duration = mRecordDuration,
                index = mRecordIndex
            )
            mLastStartCmdAt = SystemClock.uptimeMillis()
        }
        mRecoverStartRunnable = startRunnable
        handler.postDelayed(startRunnable, 400L)
    }

    /**按播放结束处理（设备没有回 END 响应时兜底），进度补满*/
    private fun finishAsEnd() {
        if (mVideoTotalTime > 0) {
            mVideoPlayTime = mVideoTotalTime
        }
        mPlaybackStatus = PlaybackStatus.END
        mOnPlaybackCallback?.onPlayBackStatus(
            PlaybackStatus.END,
            mVideoTotalTime,
            mVideoPlayTime
        )
        stopPlaybackWatchdog()
        stopPlayTime()
        stop()
    }

    /**解绑Camera*/
    fun unAttachCamera() {
        stopPlaybackWatchdog()
        cancelPendingRecoverStart()
        mPauseIntent = false
        mAvChannel = -1

        mCamera?.unregisterSessionChannelCallback(this)
        mCamera?.unregisterFrameCallback(this)
        mCamera?.unregisterIOCallback(this)
        mCamera = null

        destroyRendjob()
        Liotc.d(TAG, "restartPlayback unAttachCamera")
    }

    private fun destroyRendjob() {
        isRunning = false
        mMonitorThread?.stopThread()
        kotlin.runCatching {
            mMonitorThread?.join()
        }
        mMonitorThread = null
    }

    /**
     * 开始播放回放
     */
    private fun startShow() {
        renderJob()
        Liotc.d("PlaybackMonitor", "playback audio playMode=${mPlayMode}")

        mCamera?.setVoiceType(mAvChannel, mVoiceType)
        mCamera?.start(mAvChannel, mCamera?.viewAccount ?: "admin", mCamera?.psw ?: "")
        mCamera?.setPlayMode(mAvChannel, mPlayMode)
        mCamera.getAudioCodec(mAvChannel)
        mCamera?.startShow(context, mAvChannel, withYuv = withYuv)
        setAudioTrackStatus(mAudioTrackStatus)

    }


    private fun stopShow() {
        mCamera?.stopShow(mAvChannel)
    }

    fun setAudioTrackStatus(status: Boolean) {
        mAudioTrackStatus = status
        Liotc.d("PlaybackMonitor", "motion setAudioListener=$status")
        setAudioListener(if (mAudioTrackStatus) AudioListener.UNMUTE else AudioListener.MUTE)
    }

    /**监听*/
    private fun setAudioListener(audioListener: AudioListener) {
        if (mAvChannel >= 0) {
            Liotc.d("PlaybackMonitor", "motion setAudioListener=$audioListener")
            mCamera?.setAudioTrackStatus(context, mAvChannel, audioListener == AudioListener.UNMUTE)
        }
    }


    /**释放音频*/
    fun releaseAudio() {
        mCamera?.releaseAudio(mAvChannel)
    }

    fun registerAVChannelRecordStatus(listener: IAVChannelRecordStatus?) {
        mAVChannelRecordStatus = listener
        mCamera?.registerAVChannelRecordStatus(listener)
    }

    fun unRegisterAVChannelRecordStatus() {
        mCamera?.unRegisterAVChannelRecordStatus(mAVChannelRecordStatus)
        mAVChannelRecordStatus = null
    }

    fun startRecord(file: String?, callback: OnResultCallback<RecordStatus>?) {
        mCamera?.startRecord(context, mAvChannel, file, mBitmapWidth, mBitmapHeight) { result ->
            isRecording = result == RecordStatus.RECORDING
            callback?.onResult(result)
        }
    }


    fun stopRecord() {
        Liotc.d("stopRecord", "stopRecord")
        mCamera?.stopRecord()
        isRecording = false
    }

    private var isReleaseCanvas = false
    private fun renderJob() {
        kotlin.runCatching {
            Liotc.d("PlaybackMonitor", "renderJob is Running[$isRunning]")
            Liotc.d("PlaybackMonitor", "renderJob running")
            isRunning = true


            mMonitorThread = object : MonitorThread(surfaceHolder = holder) {
                override fun run() {

                    var videoCanvas: Canvas? = null

                    mPaint.isDither = true

                    while (isThreadRunning()) {
                        if (mCamera == null) break
                        Liotc.d(
                            "PlaybackMonitor",
                            "renderJob -----[${mLastZoomTime != null}],[${mLastFrame?.isRecycled == false}],canDraw=$canDraw  isThreadRunning=${isThreadRunning()}"
                        )
                        if (!isThreadRunning()) {
                            break
                        }
                        if(isReleaseCanvas){
                            Liotc.d(
                                "PlaybackMonitor",
                                "renderJob -----isReleaseCanvas==00"
                            )
                            // 关键：没有可用帧时，主动清屏，覆盖掉残留的上一帧
                            try {
                                Liotc.d(
                                    "PlaybackMonitor",
                                    "renderJob -----isReleaseCanvas==111"
                                )
                                videoCanvas = mSurHolder?.lockCanvas()
                                videoCanvas?.drawColor(Color.BLACK)
                                videoCanvas?.let { mSurHolder?.unlockCanvasAndPost(it) }
                                Liotc.d(
                                    "PlaybackMonitor",
                                    "renderJob -----isReleaseCanvas==222"
                                )
                            } catch (e: Exception) {
                                // ignore
                                videoCanvas?.let {
                                    if (this@PlaybackMonitor.canDraw) {
                                        mSurHolder?.unlockCanvasAndPost(it)
                                    }
                                }
                                Liotc.d(
                                    "PlaybackMonitor",
                                    "renderJob -----isReleaseCanvas==333"
                                )
                            }
                            isReleaseCanvas = false
                        }else if (mLastFrame != null && mLastFrame?.isRecycled == false && canDraw) {
                            try {
                                videoCanvas = mSurHolder?.lockCanvas()
                                videoCanvas?.let { canvas ->
                                    canvas.drawColor(Color.BLACK)
                                    mLastFrame?.let { bitmap ->
                                        Liotc.d("PlaybackMonitor", "renderJob drawBitmap")
                                        canvas.drawBitmap(bitmap, null, mRectCanvas, mPaint)
                                    }
                                }
                            } catch (e: Exception) {
                                e.printStackTrace()
                                Liotc.d(
                                    "PlaybackMonitor",
                                    "renderJob surfaceDestroyed renderJob error=${e.message}"
                                )
                            } finally {
                                videoCanvas?.let {
                                    if (this@PlaybackMonitor.canDraw) {
                                        mSurHolder?.unlockCanvasAndPost(it)
                                    }
                                }

                            }
                        }
                        Thread.sleep(33L)
                    }
                    isRunning = false

                    Liotc.d("PlaybackMonitor", "renderJob end")
                }


            }
            mMonitorThread?.start()

        }.onFailure {

        }
    }

    override fun setOnClickListener(listener: OnClickListener?) {
        mOnClickListener = listener
    }


    fun onStart() {
        Liotc.d("PlaybackMonitor", "onStart")

    }

    fun onResume() {
        resume()
    }

    fun onPause() {
        if (mAvChannel >= 0 && mPlaybackStatus == PlaybackStatus.PLAYING) {
            pause()
        }
    }


    fun onStop() {
        //页面不可见：别再偷偷把回放重新拉起来
        cancelPendingRecoverStart()
        mPauseIntent = false
        if (isRecording) {
            stopRecord()
        }
        destroyRendjob()
    }

    fun onDestroy() {
        Liotc.d(TAG, "restartPlayback onDestroy 111")
        isRestartPlayback = false
        newRecordEvent = null
        newRecordEventDuration = 0
        newRecordEventIndex = 0
        mPauseIntent = false
        cancelPendingRecoverStart()
        handler.removeCallbacksAndMessages(null)
        Liotc.d("PlaybackMonitor", "onDestroy")
        if (isRecording) {
            stopRecord()
        }
        destroyRendjob()
        Liotc.d(TAG, "restartPlayback onDestroy 222 mAvChannel=$mAvChannel")
        stop()
        mOnPlaybackCallback = null
        unRegisterAVChannelRecordStatus()
        Liotc.d(TAG, "restartPlayback onDestroy")
        unAttachCamera()
    }


    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean {
        val evt = event ?: return true
        Liotc.d("PlaybackMonitor", "motion event action [${evt.action}]")
        when (evt.action and MotionEvent.ACTION_MASK) {
            MotionEvent.ACTION_DOWN -> {
                //画面已放大时自己处理滑动并独占手势，未放大时交给父布局
                val canMove = isVideoCanMove()
                mPinchedMode = if (canMove) DRAG else NONE
                disallowParentIntercept(canMove)

                mStartPoint.set(evt.x, evt.y)
                mStartClickPoint.set(evt.x, evt.y)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                val dist = spacing(evt)
                if (dist > mTouchSlop) {
                    mPinchedMode = ZOOM
                    mOrigDist = dist
                    //双指缩放由画面处理，父布局不拦截
                    disallowParentIntercept(true)
                }
            }

            MotionEvent.ACTION_MOVE -> {
                //注意：这里不要 return，否则会跳过 mGestureDetector，导致双击/单击/onFling 丢失事件
                if (mPinchedMode == ZOOM) {
                    scaleVideo(evt)
                } else if (mPinchedMode == DRAG) {
                    moveVideo(evt)
                }
            }

            MotionEvent.ACTION_POINTER_UP -> {
                //双指松开一指后转为拖动，避免剩余手指继续触发缩放
                if (evt.pointerCount - 1 == 1) {
                    mOrigDist = 0f
                    if (isVideoCanMove()) {
                        mPinchedMode = DRAG
                        val remainIndex = if (evt.actionIndex == 0) 1 else 0
                        mStartPoint.set(evt.getX(remainIndex), evt.getY(remainIndex))
                    } else {
                        mPinchedMode = NONE
                    }
                }
            }

            MotionEvent.ACTION_UP -> {
                mPinchedMode = NONE
                mOrigDist = 0f
                //单击/双击回调统一由 GestureDetector 分发（onSingleTapConfirmed / onDoubleTap），
                //这里不再直接回调，否则双击会先触发单击
                //手指抬起后把画面约束回合法范围：铺满时不留白边，未铺满时不允许移出原位
                clampRectInBounds(mRectCanvas)
                //手势结束，恢复父布局拦截
                disallowParentIntercept(false)
            }

            MotionEvent.ACTION_CANCEL -> {
                mPinchedMode = NONE
                mOrigDist = 0f
                clampRectInBounds(mRectCanvas)
                disallowParentIntercept(false)
            }
        }
        mGestureDetector?.onTouchEvent(evt)
        return true
    }

    /**计算双指巨鹿*/
    private fun spacing(event: MotionEvent): Float {
        Liotc.d("PlaybackMonitor", "spacing [${event.pointerCount}]")
        if (event.pointerCount > 1) {
            val x = event.getX(0) - event.getX(1)
            val y = event.getY(0) - event.getY(1)
            return sqrt(x * x + y * y)
        }
        return 0f
    }


    /**
     * 当前画面在主滑动方向上是否还能继续滑动。
     * 已经滑到边缘（再滑就出界）时返回 false，此时应把手势交还给父布局。
     */
    private fun canPan(offsetX: Int, offsetY: Int): Boolean {
        if (offsetX == 0 && offsetY == 0) return true
        val rect = mRectCanvas
        return if (abs(offsetX) >= abs(offsetY)) {
            //以横向滑动为主
            if (offsetX > 0) rect.left < maxLeftOf(rect) else rect.left > minLeftOf(rect)
        } else {
            //以纵向滑动为主
            if (offsetY > 0) rect.top < maxTopOf(rect) else rect.top > minTopOf(rect)
        }
    }

    /**滑动视频，返回 true 表示本事件已被消费*/
    private fun moveVideo(event: MotionEvent): Boolean {
        if (System.currentTimeMillis() - mLastZoomTime < 33) {
            return true
        }
        mCurrentPoint.set(event.x, event.y)

        val offsetX = (mCurrentPoint.x - mStartPoint.x).toInt()
        val offsetY = (mCurrentPoint.y - mStartPoint.y).toInt()

        mStartPoint.set(mCurrentPoint.x, mCurrentPoint.y)

        //已滑到画面边缘：不再移动画面，恢复父布局拦截，把后续滑动交给父布局处理
        if (!canPan(offsetX, offsetY)) {
            disallowParentIntercept(false)
            return false
        }
        //还能滑动，保持独占手势，避免父布局中途抢走
        disallowParentIntercept(true)

        mMoveRect.set(mRectCanvas)
        mMoveRect.offset(offsetX, offsetY)
        //横屏/竖屏统一按"不超出屏幕且覆盖原始显示区域"约束
        clampRectInBounds(mMoveRect)
        mRectCanvas.set(mMoveRect)

        return false
    }

    /**缩放视频*/
    private fun scaleVideo(event: MotionEvent): Boolean {
        Liotc.d("PlaybackMonitor", "scaleVideo 1 [${event.pointerCount}]")
        if (System.currentTimeMillis() - mLastZoomTime < 33 || event.pointerCount == 1) {
            return true
        }
        val newDist = spacing(event)
        Liotc.d("PlaybackMonitor", "scaleVideo 2 [$newDist]")
        if (mOrigDist == 0f) {
            return true
        }
        val scale = newDist / mOrigDist
        mCurrentScale *= scale
        mOrigDist = newDist
        Liotc.d("PlaybackMonitor", "scaleVideo 3 [$mCurrentScale],[$mCurrentMaxScale],[$scale]")
        if (mCurrentScale > mCurrentMaxScale) {
            mCurrentScale = mCurrentMaxScale
            return true
        }

        if (mCurrentScale < 1f) {
            mCurrentScale = 1f
        }

        val origWidth = vRight - vLeft
        val origHeight = vBottom - vTop

        val maxWidth = (origWidth * mCurrentMaxScale).toInt()
        val maxHeight = (origHeight * mCurrentMaxScale).toInt()

        val scaleWidth = (origWidth * mCurrentScale).toInt()
        val scaleHeight = (origHeight * mCurrentScale).toInt()

        //以视图中心为锚点缩放（原始画面按比例居中，中心与视图中心重合）
        val centerX = if (nScreenWidth > 0) nScreenWidth / 2 else mRectMonitor.width() / 2
        val centerY = if (nScreenHeight > 0) nScreenHeight / 2 else mRectMonitor.height() / 2

        var l = (centerX - (centerX - mRectCanvas.left) * scale).toInt()
        var t = (centerY - (centerY - mRectCanvas.top) * scale).toInt()

        var r = l + scaleWidth
        var b = t + scaleHeight
        Liotc.d("PlaybackMonitor", "scaleVideo 4 ")
        if (scaleWidth <= origWidth || scaleHeight <= origHeight) {
            l = vLeft
            t = vTop
            r = vRight
            b = vBottom
        } else if (scaleWidth >= maxWidth || scaleHeight >= maxHeight) {
            l = mRectCanvas.left
            t = mRectCanvas.top
            r = l + maxWidth
            b = t + maxHeight
        }
        mRectCanvas.set(l, t, r, b)
        Liotc.d("PlaybackMonitor", "scaleVideo 5 ")
        mLastZoomTime = System.currentTimeMillis()
        return false
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        canDraw = true
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Liotc.d(
            "PlaybackMonitor",
            "surfaceChanged [screen[$nScreenWidth,$nScreenWidth]],[surface[$width,$height]],measured[$measuredWidth,$measuredHeight]"
        )
        canDraw = true
        synchronized(this) {
            nScreenWidth = measuredWidth
            nScreenHeight = measuredHeight
            mRectMonitor.set(0, 0, width, height)

            //按当前显示比例（可能是首帧给出的比例）居中计算显示区域
            applyOriginRect()

//            if (layoutOrientation == Camera.LANDS_ORIENTATION) {
//                mRectCanvas.set(0, 0, width, height)
//            } else {
//                mRectCanvas.set(0, 0, nScreenWidth, nScreenHeight)
//            }

//            if (mCurVideoWidth == 0 || mCurVideoHeight == 0) {
//                if (layoutOrientation == Camera.LANDS_ORIENTATION) {
//                    mRectCanvas.right = 4 * height / 3
//                    mRectCanvas.offset((width - mRectCanvas.right) / 2, 0)
//                } else {
//                    mRectCanvas.bottom = 3 * width / 4
//                    mRectCanvas.offset(0, (height - mRectCanvas.bottom) / 2)
//                }
//            } else {
//                if (layoutOrientation == Camera.LANDS_ORIENTATION) {
//
//                    mRectCanvas.right = mRectMonitor.right
//                    mRectCanvas.offset(0, 0)
//                } else {
//                    val ratio = mCurVideoWidth.toDouble() / mCurVideoHeight
//                    mRectCanvas.bottom = (mRectCanvas.right / ratio).toInt()
//                    mRectCanvas.offset(0, (mRectMonitor.bottom - mRectCanvas.bottom) / 2)
//
//                    //使图片居中
//                    val rmRight = mRectMonitor.right
//                    val rcRight = mRectCanvas.right
//
//                    val offsetX = (rmRight - rcRight) / 2
//                    mRectCanvas.set(offsetX, 0, mRectCanvas.width() + offsetX, mRectCanvas.bottom)
//                }
//            }

            Liotc.d("PlaybackMonitor", "_setFullScreen surfaceChanged[$isFullScreen]")


//            parseMidPoint(
//                mMidPoint,
//                vLeft.toFloat(),
//                vTop.toFloat(),
//                vRight.toFloat(),
//                vBottom.toFloat()
//            )
//            parseMidPoint(
//                mMidPointForCanvas,
//                vLeft.toFloat(),
//                vTop.toFloat(),
//                vRight.toFloat(),
//                vBottom.toFloat()
//            )
        }
//        renderJob()

        if (isDefaultFullScreen) {
            _setFullScreen()
        }
        isFirstFullScreen = false

    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        canDraw = false
        isRunning = false
        mMonitorThread?.stopThread()

        mRenderJob?.cancel()
        // 归还最后一帧到复用池
        swapFrame(null)
    }

    override fun receiveFrameData(camera: Camera?, avChannel: Int, bmp: Bitmap?) {


    }

    /** 替换当前帧，并把旧帧归还复用池 */
    private fun swapFrame(bmp: Bitmap?) {
        val holder = mSurHolder
        if (holder != null) {
            synchronized(holder) { recycleAndReplaceFrame(bmp) }
        } else {
            recycleAndReplaceFrame(bmp)
        }
    }

    private fun recycleAndReplaceFrame(bmp: Bitmap?) {
        val old = mLastFrame
        mLastFrame = bmp
        if (old != null && old !== bmp) {
            FrameBitmapPool.recycle(old)
        }
    }

    override fun receiveFrameData(camera: Camera?, avChannel: Int, bmp: Bitmap?, time: Long) {


        Liotc.d(
            "PlaybackMonitor",
            "receiveFrameData time=$time"
        )
        if (avChannel != mAvChannel) {
            Liotc.d(
                "PlaybackMonitor",
                "receiveFrameData error [$avChannel],[$mAvChannel],[${bmp == null}]"
            )
        }
        if (avChannel == mAvChannel) {
            Liotc.d(
                "PlaybackMonitor",
                "receiveFrameData success [$avChannel],[$mAvChannel],[${bmp == null}]"
            )
            swapFrame(bmp)

            if (mRenderJob == null || mRenderJob?.isActive != true || !isRunning) {
                Liotc.d("PlaybackMonitor", "restart render job")
//                renderJob()
            }

            nScreenWidth = measuredWidth
            nScreenHeight = measuredHeight

            //视频分辨率是否变化（首次收到帧时 mBitmapWidth/mBitmapHeight 为 0）
            val isFrameSizeChanged = (bmp?.width ?: 0) > 0 && (bmp?.height ?: 0) > 0 &&
                    (mBitmapWidth != bmp?.width || mBitmapHeight != bmp?.height)
            mBitmapWidth = bmp?.width ?: 0
            mBitmapHeight = bmp?.height ?: 0

            val isScreenChanged = nScreenHeight != mCurVideoHeight || nScreenWidth != mCurVideoWidth
            if (isFrameSizeChanged || isScreenChanged) {
                Liotc.d(
                    "PlaybackMonitor",
                    "screen[${nScreenWidth},${nScreenHeight}],video[${mCurVideoWidth},${mCurVideoHeight}]"
                )

                mCurVideoWidth = nScreenWidth
                mCurVideoHeight = nScreenHeight

                //首次收到帧或分辨率变化时确定显示比例：开启 useFrameRatio 时取帧的真实宽高比（横屏/竖屏），
                //否则沿用 setWidthHeightRation 设置的比例；随后按新比例重新布局并保持当前显示状态
                updateRatio(bmp?.width ?: 0, bmp?.height ?: 0)
                relayoutVideoRect()
                Liotc.d("PlaybackMonitor", "_setFullScreen receiveFrameData[$isFullScreen]")
            }

            if (isFullScreen) {
                _setFullScreen()
            }

            if (!isFirstFullScreen && isDefaultFullScreen) {
                isFirstFullScreen = true
                _setFullScreen()
            }
        }
    }

    override fun receiveFrameDataTime(time: Long) {
        //先记录收帧时刻：卡死检测与进度换算方式无关，任何时候收到帧都要刷新
        mLastFrameDataAt = SystemClock.uptimeMillis()
        if (!userDeviceStatusBarTime) return
        //部分帧不带设备时间（time 为 0），如果拿它当基准，之后的进度会全部算错
        if (time <= 0L) return

        if (firstStatusBarTime == -1L) {
            //回放：以录像起始时间(ms)为基准；没有录像信息时退化为用首帧时间
            val startTime = (mRecordEvent?.time ?: 0L) * 1000
            firstStatusBarTime = if (startTime > 0L) startTime else time
            mCurrentDeviceStatusBar = 0
            Liotc.d(
                "PlaybackMonitor",
                "receiveFrameDataTime 建立基准 time=$time  firstStatusBarTime=$firstStatusBarTime"
            )
        }

        val totalTime = if (mVideoTotalTime > 0) mVideoTotalTime.toLong() else 0L
        var playTime = if (isNewTimeDuration) time else time - firstStatusBarTime

        //设备时间戳异常（相对/绝对时间混用、校时跳变、切换文件）：重新对齐，且不能把这一帧当成进度上报，
        //否则进度条会被 SeekBar 钳到 max（表现为跳到末尾）或者变成负数
        if (playTime < 0 || (totalTime > 0 && playTime > totalTime + PROGRESS_JUMP_TOLERANCE_MS)) {
            val keepTime =
                if (totalTime > 0) mVideoPlayTime.coerceIn(0, totalTime.toInt()) else mVideoPlayTime
            firstStatusBarTime = time - keepTime
            playTime = keepTime.toLong()
            Liotc.d(
                "PlaybackMonitor",
                "receiveFrameDataTime 时间戳跳变 time=$time  playTime=$playTime  firstStatusBarTime=$firstStatusBarTime"
            )
        }

        mCurrentDeviceStatusBar =
            (if (totalTime > 0) playTime.coerceIn(0L, totalTime) else playTime.coerceAtLeast(0L)).toInt()
        mVideoPlayTime = mCurrentDeviceStatusBar
        if (meoofRecord && mPlaybackStatus == PlaybackStatus.PLAYING) {
            mOnPlaybackCallback?.onPlayBackStatus(
                mPlaybackStatus,
                mVideoTotalTime,
                mCurrentDeviceStatusBar
            )
        }
    }

    override fun receiveFrameInfo(
        camera: Camera?,
        avChannel: Int,
        bitRate: Long,
        frameRate: Int,
        onlineNm: Int,
        frameCount: Int,
        incompleteFrameCount: Int
    ) {
    }

    override fun receiveSessionInfo(camera: Camera?, resultCode: Int) {

    }

    override fun receiveChannelInfo(camera: Camera?, avChannel: Int, resultCode: Int) {

    }


    override fun receiveIOCtrlData(
        camera: Camera?,
        avChannel: Int,
        avIOCtrlMsgType: Int,
        data: ByteArray?
    ) {
        when (avIOCtrlMsgType) {

            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_RECORD_PLAYCONTROL_RESP -> {

                val playback = data.parsePlayBack()
                Liotc.d(
                    "PlaybackMonitor",
                    "--------IOTYPE_USER_IPCAM_RECORD_PLAYCONTROL_RESP type=${playback?.type},${mOnPlaybackCallback == null},channel=${playback?.channel}"
                )
                Liotc.d(
                    "PlaybackMonitor",
                    "JKVideo--------IOTYPE_USER_IPCAM_RECORD_PLAYCONTROL_RESP type=${playback?.type},${mOnPlaybackCallback == null},channel=${playback?.channel}"
                )


                when (playback?.type) {
                    PlaybackStatus.START -> {
                        mVideoTotalTime = if (meoofRecord) {
                            mRecordDuration * 1000
                        } else {
                            playback.time / 1000
                        }
                        //新的回放会话：进度从 0（或本次 seek 的目标位置）开始，
                        //不能沿用上一次会话残留的 mCurrentDeviceStatusBar，否则进度条会跳回旧位置
                        mVideoPlayTime = if (isSeekTo && mSeekTime > 0) mSeekTime else 0
                        mCurrentDeviceStatusBar = 0
                        firstStatusBarTime = -1L
                        mPlaybackStatus = PlaybackStatus.START
                        mOnPlaybackCallback?.onPlayBackStatus(
                            mPlaybackStatus,
                            mVideoTotalTime,
                            mVideoPlayTime
                        )
                        if (playback.channel in 0..31) {
                            mAvChannel = playback.channel
                            startShow()
                            mPlaybackStatus = PlaybackStatus.PLAYING
                            startPlayTime()
                            //卡死看门狗：设备不再推数据时能把回放重新拉起来
                            startPlaybackWatchdog()
                            if (isSeekTo && mSeekTime > 0) {
                                seekTo(mSeekTime)
                            }
                        } else {
                            mPlaybackStatus = PlaybackStatus.ERROR
                            mOnPlaybackCallback?.onPlayBackStatus(mPlaybackStatus, 0, 0)
                            stopPlayTime()
                        }
                        isSeekTo = false
                        mSeekTime = 0
                    }

                    PlaybackStatus.PAUSE -> {
                        if (mPlaybackStatus == PlaybackStatus.PAUSE) {
                            mPauseIntent = false
                            mPlaybackStatus = PlaybackStatus.PLAYING
                            startPlayTime()
                            renderJob()
                        } else {
                            mPauseIntent = true
                            cancelPendingRecoverStart()
                            isRunning = false
                            mPlaybackStatus = PlaybackStatus.PAUSE
                            stopPlayTime()
                            if (isRecording) {
                                stopRecord()
                            }
                        }
                        mOnPlaybackCallback?.onPlayBackStatus(
                            mPlaybackStatus,
                            mVideoTotalTime,
                            mVideoPlayTime
                        )
                    }

                    PlaybackStatus.STOP -> {
                        Liotc.d(TAG, "restartPlayback receiveIOCtrlData stop")
                        Liotc.d("PlaybackMonitor", "receiveFrameDataTime resp stop play")
                        //迟到的 STOP 响应（属于已经重启掉的旧会话）：直接丢弃，
                        //否则会把刚启动的新回放 stop 掉，表现为画面卡住、进度条乱跳
                        if (isStaleStopResp()) {
                            mPendingStopResp--
                            Liotc.d(TAG, "restartPlayback 丢弃旧会话的 STOP 响应")
                            return
                        }
                        //是否是我们自动恢复时自己发出的 STOP：
                        //这条响应只做内部清理，不能回调 STOP（界面会当成播放结束、进度条跳到末尾），
                        //紧随其后的 START 响应会把回放重新拉起来
                        val isRecoverStop = mRecoveringStopResp &&
                                SystemClock.uptimeMillis() - mLastStopCmdAt <= RECOVER_STOP_RESP_VALID_MS
                        mRecoveringStopResp = false
                        isRunning = false
                        stopPlayTime()
                        //先置位，避免 stop() 内部再发一次 STOP 命令（会产生又一个迟到的 STOP 响应）
                        mPlaybackStatus = PlaybackStatus.STOP
                        stop()
                        if (isRecoverStop) {
                            Liotc.d(TAG, "restartPlayback 自动恢复的 STOP 响应：不回调结束状态")
                        } else {
                            mOnPlaybackCallback?.onPlayBackStatus(
                                mPlaybackStatus,
                                mVideoTotalTime,
                                mVideoPlayTime
                            )
                        }
                        mPlaybackStatus = null
                    }

                    PlaybackStatus.END -> {
                        Liotc.d(TAG, "restartPlayback receiveIOCtrlData end stop")
                        //同上：重启回放期间收到的 END 同样是旧会话的残留
                        if (isStaleStopResp()) {
                            mPendingStopResp = 0
                            Liotc.d(TAG, "restartPlayback 丢弃旧会话的 END 响应")
                            return
                        }
                        mPlaybackStatus = PlaybackStatus.END
                        mOnPlaybackCallback?.onPlayBackStatus(
                            mPlaybackStatus,
                            mVideoTotalTime,
                            mVideoPlayTime
                        )
                        stopPlayTime()
                        stop()
                    }

                    PlaybackStatus.SEEKTIME -> {
                        mPlaybackStatus = PlaybackStatus.PLAYING
                        mVideoPlayTime = mSeekTime
                    }
//                    PlaybackStatus.ERROR->{
//                        mPlaybackStatus = PlaybackStatus.ERROR
//                        mOnPlaybackCallback?.onPlayBackStatus(
//                            mPlaybackStatus,
//                            mVideoTotalTime,
//                            mVideoPlayTime
//                        )
//                        stopPlayTime()
//                        stop()
//                    }
                    else -> {

                    }
                }
            }
        }


    }

    //拍照：返回副本，内部帧来自复用池，会被后续帧覆盖
    fun takePhoto(): Bitmap? = snapshotLastFrame()

    /** 在绘制锁内拷出当前帧，避免与解码线程复用像素冲突 */
    private fun snapshotLastFrame(): Bitmap? {
        val holder = mSurHolder
        val frame = if (holder != null) synchronized(holder) { mLastFrame } else mLastFrame
        return frame?.takeIf { !it.isRecycled }?.copy(Bitmap.Config.ARGB_8888, false)
    }

    //拍照并保存到文件
    fun takePhoto(path: String, name: String): File? {
        val bitmap = snapshotLastFrame() ?: return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            //读写权限
            if (PermissionUtil.permissionIsGranted(
                    context, Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
                )
            ) {
                val file = File(path, name)
                FileOutputStream(file).use { fos ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 90, fos)
                    fos.flush()
                }
                val contentResolver = context.contentResolver
                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DATA, file.absolutePath)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/*")
                }
                contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?.let { uri ->
                        context.sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE).apply {
                            data = uri
                        })
                    }
                return file
            } else {
                throw SecurityException("requires Manifest.permission.READ_EXTERNAL_STORAGE and Manifest.permission.WRITE_EXTERNAL_STORAGE")
            }
        } else {
            val file = File(path, name)
            FileOutputStream(file).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.PNG, 90, fos)
                fos.flush()
            }
            val contentResolver = context.contentResolver
            val value = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/*")
                put(MediaStore.Images.Media.TITLE, name)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/")
            }
            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, value)
                ?.let { uri ->
                    FileInputStream(file).use { fis ->
                        BufferedInputStream(fis).use { bis ->
                            contentResolver.openOutputStream(uri)?.use { os ->
                                BufferedOutputStream(os).use { bos ->

//                                    val buffer = ByteArray(1024)
                                    var length: Int
                                    while (bis.read().also { length = it } != -1) {
                                        bos.write(length)
//                                        bos.write(buffer, 0, length)
                                    }
                                }
                            }
                        }
                    }
                }
            return file
        }
    }


    //使用ContentResolver保存
    fun takePhotoUri(path: String, name: String, title: String?): Uri? {
        val bitmap = snapshotLastFrame() ?: return null

        val contentResolver = context.contentResolver
        val value = ContentValues().apply {
            put(MediaStore.Images.Media.MIME_TYPE, "image/*")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.TITLE, title ?: name)
                put(MediaStore.Images.Media.RELATIVE_PATH, path)
            } else {
                put(MediaStore.Images.Media.DATA, "$path/$name")
            }
        }
        val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, value)
        uri?.let {
            try {
                contentResolver.openOutputStream(it)?.use { os ->
                    bitmap.compress(Bitmap.CompressFormat.PNG, 90, os)
                }
                return it
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return null
    }

    fun interface OnPlayBackCallback {
        /**
         *  @param status
         *  @param totalTime 视频总时长 秒
         *  @param currentTime 当前播放的时长 秒
         */
        fun onPlayBackStatus(status: PlaybackStatus?, totalTime: Int, currentTime: Int)
    }

    //注册外放监听
    fun registerEarphoneChangeListener() {
        if (!this::audioManager.isInitialized) {
            val service = context.getSystemService(Context.AUDIO_SERVICE)
            if (service is AudioManager) {
                audioManager = service
            }
        }
        if (isRegisterEarphonesReceiver) return
        isRegisterEarphonesReceiver = true
        if (earPhoneReceiver == null) {
            earPhoneReceiver = EarphonesReceiver(audioManager, mVoiceType)
        }
        earPhoneReceiver?.voiceType = mVoiceType
        context?.registerReceiver(earPhoneReceiver, earPhoneReceiver?.getIntentFilter())
    }

    fun unregisterEarPhoneChangeListener() {
        kotlin.runCatching {
            if (isRegisterEarphonesReceiver) {
                isRegisterEarphonesReceiver = false
                earPhoneReceiver?.let { receiver ->
                    context?.unregisterReceiver(receiver)
                }
            }
        }

    }
}
