package com.tutk.IOTC.player

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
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
class PlaybackMonitorVer @JvmOverloads constructor(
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

    /**绘制（及拍照）时画面旋转角度，默认 90°用于竖屏显示，可通过 [setRatation] 覆盖*/
    private var ratation = 90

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
                    mOnClickListener?.onClick(this@PlaybackMonitorVer)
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

    /**
     * 设置绘制时画面旋转角度（竖屏播放器用）。
     * 同时影响绘制旋转、拖动方向换算和拍照方向；传 0 表示不旋转。
     */
    fun setRatation(ratation: Int) {
        this.ratation = ratation
        Liotc.d("PlaybackMonitor", "setRatation=$ratation")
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
        Liotc.d(TAG, "restartPlayback changePlayStatus 111")
        if (mAvChannel >= 0 && (mPlaybackStatus == PlaybackStatus.PLAYING || mPlaybackStatus == PlaybackStatus.PAUSE)) {
            mRecordEvent?.let {
                Liotc.d(TAG, "restartPlayback changePlayStatus 222")
                mCamera.playback(type = PlaybackStatus.PAUSE, time = it)
            }
        } else if ((mAvChannel < 0 && mPlaybackStatus == null) || (mPlaybackStatus == PlaybackStatus.ERROR)) {
            mRecordEvent?.let {
                Liotc.d(TAG, "restartPlayback changePlayStatus 333")
                mCamera.playback(
                    type = PlaybackStatus.START,
                    time = it,
                    duration = mRecordDuration,
                    index = mRecordIndex
                )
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
                mCamera.playback(type = PlaybackStatus.PAUSE, time = it)
            }
        }
    }

    fun seekTo(seekTime: Int) {
        if (mAvChannel >= 0 && mVideoTotalTime > 0) {
            mRecordEvent?.let {
                Liotc.d(TAG, "restartPlayback seekTo 111")
                AVAPIs.avClientCleanAudioBuf(mAvChannel)
                mSeekTime = seekTime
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
        if (mAvChannel >= 0) {
            releaseAudio()
            Liotc.d(TAG, "stop1")
            mRecordEvent?.let {
                if (mPlaybackStatus != PlaybackStatus.STOP) {
                    Liotc.d(TAG, "restartPlayback stop 111")
                    Liotc.d(TAG, "stop 2")
                    Liotc.d("PlaybackMonitor", "receiveFrameDataTime stop playback")
                    mCamera.playback(type = PlaybackStatus.STOP, time = it)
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

    /**解绑Camera*/
    fun unAttachCamera() {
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
                                    if (this@PlaybackMonitorVer.canDraw) {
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
                                //竖屏显示：整帧围绕控件中心旋转（默认90°），与 PlaybackMonitor 的唯一绘制差异
                                videoCanvas?.rotate(
                                    ratation.toFloat(),
                                    this@PlaybackMonitorVer.width / 2f,
                                    this@PlaybackMonitorVer.height / 2f
                                )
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
                                    if (this@PlaybackMonitorVer.canDraw) {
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

        //画布整体旋转了 ratation 度：手指位移是屏幕坐标，必须反向旋转成画布坐标，
        //否则会出现「横着拖、画面竖着动」。ratation=0 时与普通版完全一致。
        val rad = Math.toRadians(ratation.toDouble())
        val cosA = Math.cos(rad).toFloat()
        val sinA = Math.sin(rad).toFloat()
        val canvasOffsetX = (offsetX * cosA + offsetY * sinA).toInt()
        val canvasOffsetY = (-offsetX * sinA + offsetY * cosA).toInt()

        //已滑到画面边缘：不再移动画面，恢复父布局拦截，把后续滑动交给父布局处理
        if (!canPan(canvasOffsetX, canvasOffsetY)) {
            disallowParentIntercept(false)
            return false
        }
        //还能滑动，保持独占手势，避免父布局中途抢走
        disallowParentIntercept(true)

        mMoveRect.set(mRectCanvas)
        mMoveRect.offset(canvasOffsetX, canvasOffsetY)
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
        if (userDeviceStatusBarTime) {

            if (mRecordEvent == null) {
                if (firstStatusBarTime == -1L) {
                    Liotc.d("PlaybackMonitor", "receiveFrameDataTime --------------")
                    firstStatusBarTime = time
                    mCurrentDeviceStatusBar = 0
                }
            } else {
                if (firstStatusBarTime == -1L) {
                    val startTime = (mRecordEvent?.time ?: 0L) * 1000
                    Liotc.d(
                        "PlaybackMonitor",
                        "receiveFrameDataTime --------------time=${time}   startTime=${startTime}"
                    )
                    firstStatusBarTime = if (time == 0L) time else startTime
                    mCurrentDeviceStatusBar = 0
                }
            }

            Liotc.d(
                "PlaybackMonitor",
                "receiveFrameDataTime time=$time   firstStatusBarTime=$firstStatusBarTime"
            )



            if (firstStatusBarTime == -1L) {
                firstStatusBarTime = time
                mCurrentDeviceStatusBar = 0
            } else {
                mCurrentDeviceStatusBar = (time - firstStatusBarTime).toInt()
            }
            if (isNewTimeDuration) {
                mCurrentDeviceStatusBar = time.toInt()
            }
            mVideoPlayTime = mCurrentDeviceStatusBar
            if (meoofRecord) {
                if (mPlaybackStatus == PlaybackStatus.PLAYING) {
                    mOnPlaybackCallback?.onPlayBackStatus(
                        mPlaybackStatus,
                        mVideoTotalTime,
                        mCurrentDeviceStatusBar
                    )
                }
            }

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

                when (playback?.type) {
                    PlaybackStatus.START -> {
                        mVideoTotalTime = if (meoofRecord) {
                            mRecordDuration * 1000
                        } else {
                            playback.time / 1000
                        }
                        mVideoPlayTime = if (userDeviceStatusBarTime) mCurrentDeviceStatusBar else 0
                        mPlaybackStatus = PlaybackStatus.START
                        mOnPlaybackCallback?.onPlayBackStatus(
                            mPlaybackStatus,
                            mVideoTotalTime,
                            mVideoPlayTime
                        )
                        firstStatusBarTime = -1L
                        mCurrentDeviceStatusBar = 0
                        if (playback.channel in 0..31) {
                            mAvChannel = playback.channel
                            startShow()
                            mPlaybackStatus = PlaybackStatus.PLAYING
                            startPlayTime()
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
                            mPlaybackStatus = PlaybackStatus.PLAYING
                            startPlayTime()
                            renderJob()
                        } else {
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
                        isRunning = false
                        stopPlayTime()
                        stop()
                        mPlaybackStatus = PlaybackStatus.STOP
                        mOnPlaybackCallback?.onPlayBackStatus(
                            mPlaybackStatus,
                            mVideoTotalTime,
                            mVideoPlayTime
                        )
                        mPlaybackStatus = null
                    }

                    PlaybackStatus.END -> {
                        Liotc.d(TAG, "restartPlayback receiveIOCtrlData end stop")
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
    fun takePhoto(): Bitmap? = rotationBitmap(snapshotLastFrame())

    /** 在绘制锁内拷出当前帧，避免与解码线程复用像素冲突 */
    private fun snapshotLastFrame(): Bitmap? {
        val holder = mSurHolder
        val frame = if (holder != null) synchronized(holder) { mLastFrame } else mLastFrame
        return frame?.takeIf { !it.isRecycled }?.copy(Bitmap.Config.ARGB_8888, false)
    }

    /** 竖屏拍照：把画面按绘制时的角度旋转，保证拍出来的照片方向和看到的一致 */
    private fun rotationBitmap(origin: Bitmap?): Bitmap? {
        origin ?: return null
        if (ratation % 360 == 0) return origin
        val matrix = Matrix()
        matrix.setRotate(ratation.toFloat())
        return runCatching {
            Bitmap.createBitmap(origin, 0, 0, origin.width, origin.height, matrix, false)
                .also { rotated ->
                    //origin 是 snapshotLastFrame 拷出来的临时副本，旋转完及时回收，避免每次拍照多占一张全屏位图
                    if (rotated !== origin) origin.recycle()
                }
        }.getOrElse {
            Liotc.d("PlaybackMonitor", "rotationBitmap error=${it.message}")
            origin
        }
    }

    //拍照并保存到文件
    fun takePhoto(path: String, name: String): File? {
        val bitmap = rotationBitmap(snapshotLastFrame()) ?: return null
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
        val bitmap = rotationBitmap(snapshotLastFrame()) ?: return null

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
