package com.tutk.IOTC.player

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.media.AudioManager
import android.net.Uri
import android.os.*
import android.provider.MediaStore
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewConfiguration
import androidx.lifecycle.LifecycleObserver
import com.tutk.IOTC.AVIOCTRLDEFs
import com.tutk.IOTC.Camera
import com.tutk.IOTC.FrameBitmapPool
import com.tutk.IOTC.GifEncoder
import com.tutk.IOTC.GifFrameBuffer
import com.tutk.IOTC.Liotc
import com.tutk.IOTC.camera.LocalRecordHelper
import com.tutk.IOTC.camera.VideoQuality
import com.tutk.IOTC.camera.VideoQualityTrace
import com.tutk.IOTC.listener.*
import com.tutk.IOTC.status.PlayMode
import com.tutk.IOTC.status.RecordStatus
import com.tutk.IOTC.status.VoiceType
import com.tutk.io.getAudioCodec
import com.tutk.io.getVideoQuality
import com.tutk.io.setVideoQuality
import com.tutk.utils.PermissionUtil
import java.io.*
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 放大（铺满裁剪）时的显示区域，九宫格位置。
 * horizontal：0=左 1=中 2=右；vertical：0=上 1=中 2=下。
 */
enum class DisplayArea(val horizontal: Int, val vertical: Int) {
    /**左上角*/
    TOP_LEFT(0, 0),

    /**中上*/
    TOP_CENTER(1, 0),

    /**右上角*/
    TOP_RIGHT(2, 0),

    /**左中*/
    CENTER_LEFT(0, 1),

    /**中*/
    CENTER(1, 1),

    /**右中*/
    CENTER_RIGHT(2, 1),

    /**左下角*/
    BOTTOM_LEFT(0, 2),

    /**中下*/
    BOTTOM_CENTER(1, 2),

    /**右下角*/
    BOTTOM_RIGHT(2, 2)
}

/**画面滑动方向模式*/
enum class ScrollMode {
    /**仅支持横向滑动*/
    HORIZONTAL,

    /**仅支持竖直滑动*/
    VERTICAL,

    /**横向、竖直均支持*/
    BOTH,

    /**全部不支持滑动*/
    NONE
}

/**
 * @Author: wangyj
 * @CreateDate: 2021/10/9
 * @Description: 视频播放器
 */
class Monitor @JvmOverloads constructor(
    context: Context,
    attr: AttributeSet?,
    defStyle: Int = 0
) : SurfaceView(context, attr, defStyle), LifecycleObserver, SurfaceHolder.Callback, OnIOCallback,
    OnSessionChannelCallback, OnFrameCallback, OnAudioListener {


    private var mPlayMode: PlayMode = PlayMode.PLAY_LIVE
    private var mVoiceType: VoiceType = VoiceType.ONE_WAY_VOICE

    private val DEFAULT_MAX_ZOOM_SCALE = 3.0F
    private val FLING_MIN_DISTANCE = 100
    private val FLING_MIN_VELOCITY = 0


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

    @Volatile
    private var mLastFrame: Bitmap? = null

    /**是否保留最后一帧画面：开启后离开直播时缓存当前帧，再次进入且未收到新帧时先绘制它*/
    @Volatile
    private var isKeepLastFrame = false

    /**缓存帧是否已过期：收到新帧后置 true，缓存一次后置 false，避免重复拷贝*/
    @Volatile
    private var isKeepFrameDirty = false

    /**当前缓存的归属键（camera.uid + 通道）：缓存帧跟随 camera，不同设备/通道互不影响*/
    @Volatile
    private var keepFrameKey: String? = null

    /**GIF 环形缓冲：保存最近几秒的画面，可随时导出成 GIF；null 表示未开启*/
    @Volatile
    private var gifBuffer: GifFrameBuffer? = null

    private var mCamera: Camera? = null
    private var mAvChannel = -1

    /**0x032A（GETAUDIOOUTFORMAT）最大重发次数*/
    private val AUDIO_CODEC_MAX_RETRY = 10

    /**0x032A 等待 0x032B 的超时时间，也是重发间隔(ms)*/
    private val AUDIO_CODEC_RETRY_DELAY = 800L

    /**已重发次数，0 表示首发*/
    private var audioCodecRetryCount = 0

    /**本次是否已收到 0x032B 并启动过视频，用于丢弃重发造成的重复应答*/
    @Volatile
    private var isAudioCodecResponded = false

    private val audioCodecRetryHandler by lazy { Handler(Looper.getMainLooper()) }
    private val audioCodecRetryTask = Runnable { resendAudioCodec() }

    private var mCurVideoWidth = 0
    private var mCurVideoHeight = 0

    /** 清晰度切换追踪日志的节流时间戳 */
    private var mLastFrameTraceLogAt = 0L

    private val mStartClickPoint = PointF()

    private var mBitmapWidth = 0
    private var mBitmapHeight = 0


    private var isRunning = true

    //云台监听
    var onPTZListener: OnPtzListener? = null

    private var mOnClickListener: OnClickListener? = null
    private var mDownTime: Long = 0L

    private var isFullScreen = false

    private var mAVChannelRecordStatus: IAVChannelRecordStatus? = null

    private var mOnMonitorVideoQualityCallback: OnMonitorVideoQualityCallback? = null
    var mVideoQuality: VideoQuality? = null

    var isRecording = false

    /**宽高比例（实际生效的比例）*/
    private var widthRation = 16
    private var heightRation = 9

    /**手动设置的比例，供 useFrameRatio 关闭时使用*/
    private var manuallyWidthRation = 16
    private var manuallyHeightRation = 9

    /**是否按视频帧(bitmap)的宽高比显示，默认关闭，关闭时使用 setWidthHeightRation 设置的比例（默认 16:9）*/
    private var useFrameRatio = false

    /**是否使用libyuv解析图片*/
    var withYuv = false

    private var canDraw = false

    private var mMonitorThread: MonitorThread? = null

    var onAudioListener: OnAudioListener? = null

    //surface 是否回调了destroy
    private var surfaceIsDestroy = true

    //是否切换了视频分辨率
    private var isChangeVideoQuality = false

    private var isRegisterEarphonesReceiver = false
    private var isRegisterAudioDeviceCallback = false
    private var earPhoneReceiver: EarphonesReceiver? = null
    private lateinit var audioManager: AudioManager

    private var isDefaultFull = true
    private var isFirstDefaultFull = false

    /**
     * 放大（铺满裁剪）时的显示区域，默认居中。
     * 例如 [DisplayArea.TOP_LEFT] 表示放大后优先显示画面左上角区域。
     * 设置后若当前正处于放大/铺满状态会立即生效，否则在下次放大时生效。
     */
    var displayArea: DisplayArea = DisplayArea.CENTER
        set(value) {
            if (field == value) return
            field = value
            Liotc.d("Monitor", "setDisplayArea [$value]")
            synchronized(this) {
                if (isUserFull || isFullScreen) {
                    _setFullScreen()
                }
            }
        }

    /**
     * 画面滑动模式，默认横向、竖直均支持。
     * 可设置为仅横向、仅竖直、全部支持、全部不支持。
     */
    var scrollMode: ScrollMode = ScrollMode.BOTH
        set(value) {
            if (field == value) return
            field = value
            Liotc.d("Monitor", "setScrollMode=$value")
            if (value == ScrollMode.NONE && mPinchedMode == DRAG) {
                mPinchedMode = NONE
            }
        }

    /**是否允许双指手势缩放画面，默认开启；关闭后不响应双指缩放*/
    var isZoomEnabled: Boolean = true
        set(value) {
            field = value
            Liotc.d("Monitor", "setZoomEnabled=$value")
            if (!value && mPinchedMode == ZOOM) {
                mPinchedMode = NONE
            }
        }

    /**
     * 用户/宿主显式选择了铺满（裁剪式全屏）。
     * 这是一份"状态位"，不再用 mRectCanvas 是否覆盖控件这种几何方式去推断，
     * 否则返回直播页时 surface 重建 + 默认比例那一帧很容易被误判成铺满，并被一直保持下去。
     */
    private var isUserFull = false

    /**
     * 是否首次显示时按比例铺满屏幕（超出部分裁剪）。
     * 关闭后首次显示按真实宽高比完整显示画面（横屏/竖屏都会留出黑边）。
     */
    fun setDefaultFull(isFull: Boolean) {
        val changed = isDefaultFull != isFull
        isDefaultFull = isFull
        if (!isFull && changed) {
            //关闭默认铺满时，把之前残留的铺满状态一起清掉，
            //保证重新进入直播页一定按真实比例居中显示（留黑边）
            isFirstDefaultFull = false
            isFullScreen = false
            isUserFull = false
        }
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
                    Liotc.d("Monitor", "onFling 1")
                    if (mRectCanvas.left != vLeft || mRectCanvas.top != vTop || mRectCanvas.right != vRight || mRectCanvas.bottom != vBottom)
                        return false
                    Liotc.d("Monitor", "onFling 2")
                    when {
                        (e1?.x ?: 0f) - (e2?.x
                            ?: 0f) > FLING_MIN_DISTANCE && abs(velocityX) > FLING_MIN_VELOCITY -> {
                            //PTZ right
                            onPTZListener?.onPtz(PTZ.right)
                        }

                        (e2?.x ?: 0f) - (e1?.x
                            ?: 0f) > FLING_MIN_DISTANCE && abs(velocityX) > FLING_MIN_VELOCITY -> {
                            //PTZ left
                            onPTZListener?.onPtz(PTZ.left)
                        }

                        (e1?.y ?: 0f) - (e2?.y
                            ?: 0f) > FLING_MIN_DISTANCE && abs(velocityY) > FLING_MIN_VELOCITY -> {
                            //PTZ bottom
                            onPTZListener?.onPtz(PTZ.bottom)
                        }

                        (e2?.y ?: 0f) - (e1?.y
                            ?: 0f) > FLING_MIN_DISTANCE && abs(velocityY) > FLING_MIN_VELOCITY -> {
                            //PTZ top
                            onPTZListener?.onPtz(PTZ.top)
                        }
                    }
                    return false
                }

                //双击
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    if (nScreenWidth <= 0 || nScreenHeight <= 0) return true
                    //不支持缩放时，双击放大/还原也不生效
                    if (!isZoomEnabled) {
                        Liotc.d("Monitor", "onDoubleTap ignored: zoom disabled")
                        return true
                    }
                    //用显式状态判断当前是否铺满：铺满则归位，否则铺满
                    val isFull = isUserFull
                    Liotc.d("Monitor", "onDoubleTap isFull[$isFull] rect=$mRectCanvas")
                    if (isFull) {
                        isUserFull = false
                        scaleToOrigin()
                    } else {
                        isUserFull = true
                        _setFullScreen()
                    }
                    return true
                }

                override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                    Liotc.d("Monitor", "onDoubleTap--onSingleTapConfirmed")
                    mOnClickListener?.onClick(this@Monitor)
                    return true
                }
            })
    }

    /**设置充满全屏（按比例放大到铺满屏幕，超出部分裁剪）*/
    private fun _setFullScreen() {
//        Liotc.d("Monitor", "_setFullScreen 1 wr=${widthRation} hr=${heightRation}")
        if (nScreenWidth > 0 && nScreenHeight > 0 && widthRation > 0 && heightRation > 0) {
//            Liotc.d("Monitor", "_setFullScreen 2")
            isFullScreen = false
            val area = displayArea
            val cHeight = nScreenWidth.toLong() * heightRation / widthRation
            if (cHeight >= nScreenHeight) {
                //竖屏画面（或以高为基准）：铺满宽，上下按显示区域裁剪
                val height = cHeight.toInt()
                val ratio = cHeight * 1.0f / nScreenHeight
                val overflow = height - nScreenHeight
                //vertical: 0=顶部 1=居中 2=底部
                val top = -overflow * area.vertical / 2
                mCurrentScale = ratio
                mRectCanvas.set(0, top, nScreenWidth, top + height)
            } else {
                //以宽为基准：铺满高，左右按显示区域裁剪
                val cWidth = (nScreenHeight.toLong() * widthRation / heightRation).toInt()
                val ratio = cWidth * 1.0f / nScreenWidth
                val overflow = cWidth - nScreenWidth
                //horizontal: 0=左边 1=居中 2=右边
                val left = -overflow * area.horizontal / 2
                mCurrentScale = ratio
                mRectCanvas.set(left, 0, left + cWidth, nScreenHeight)
            }
            //铺满所需的倍数可能超过用户设置的最大倍数，这里保底，保证铺满后仍可双指缩放
            if (mCurrentScale > mCurrentMaxScale) {
                mCurrentMaxScale = mCurrentScale
            }
        }
    }

    /**设置充满全屏（只打标记，下次比例/尺寸变化时生效）*/
    fun setFullScreen() {
        isFullScreen = true
        isUserFull = true
    }

    fun setNowFullScreen() {
        isFullScreen = false
        isUserFull = true
        _setFullScreen()
    }

    /**缩放至原始大小*/
    private fun scaleToOrigin() {
        applyOriginRect()
    }

    /**
     * 复位画面显示状态（铺满/缩放/原始区域/已记录的画面尺寸）。
     *
     * 退出直播页时调用，保证下次进入一定是"按真实比例居中、留黑边"的初始状态，
     * 不会把上一次的铺满状态带到下次进入（这也是返回后偶现铺满的直接原因）。
     */
    private fun resetDisplayState() {
        isFirstDefaultFull = false
        isFullScreen = false
        isUserFull = false
        mCurrentScale = 1f
        mCurVideoWidth = 0
        mCurVideoHeight = 0
        //清掉已记录的帧尺寸，下次首帧一定会重新走 updateRatio + relayout
        mBitmapWidth = 0
        mBitmapHeight = 0
        mRectCanvas.setEmpty()
        mPinchedMode = NONE
        mOrigDist = 0f
        vLeft = 0
        vTop = 0
        vRight = 0
        vBottom = 0
    }

    /**设置最大缩放倍数*/
    fun setMaxZoom(max: Float) {
        mCurrentMaxScale = max
    }

    /**
     * 设置是否保留最后一帧画面。
     *
     * 开启后：退出直播界面（surface 销毁 / 解绑相机）时把当前最后一帧按 camera 缓存下来，
     * 再次进入同一 camera 的直播且尚未收到新帧时先把这帧画上去，避免黑屏；
     * 收到新帧后自动以实时帧为准。默认关闭，不影响原有行为。
     *
     * 缓存只存在于进程内（内存），退出 App 后自然没有；
     * 不同 camera（camera.uid + 通道）各自缓存，互不串用。
     * 每帧缓存最多保留 10 分钟，超过后再进入直播就不再显示这张旧画面。
     */
    fun setKeepLastFrame(keep: Boolean) {
        isKeepLastFrame = keep
        Liotc.d("Monitor", "setKeepLastFrame=$keep")
        if (!keep) clearKeepFrame()
    }

    /**清掉当前 camera 缓存的最后一帧*/
    fun clearKeepFrame() {
        val key = keepFrameKey
        if (key != null) {
            synchronized(keepFrameLock) {
                val old = sKeepFrames.remove(key)
                if (old != null && !old.bitmap.isRecycled) {
                    old.bitmap.recycle()
                }
            }
        }
        Liotc.d("Monitor", "clearKeepFrame key=$key")
    }

    /**
     * 开启/关闭「最近 N 秒」的 GIF 缓冲。
     *
     * 开启后每个实时帧按 [fps] 采样、等比缩放到长边不超过 [maxSide]，只保留最近 [seconds] 秒，
     * 之后随时可以调 [saveRecentGif] 把这段画面导出成 GIF。默认关闭。
     * 内存占用约为 每秒帧数 × 秒数 × 缩放后一帧大小（480px 长边约 0.5MB/帧），按需调整。
     */
    fun setGifRecordEnabled(
        enable: Boolean,
        seconds: Int = 3,
        fps: Int = 8,
        maxSide: Int = 480
    ) {
        gifBuffer?.clear()
        gifBuffer = if (enable) {
            GifFrameBuffer(seconds, fps, maxSide).also {
                Liotc.d("Monitor", "setGifRecordEnabled seconds=$seconds fps=$fps maxSide=$maxSide")
            }
        } else {
            null
        }
    }

    /**GIF 缓冲当前已攒下的帧数（0 表示还没数据或未开启）*/
    fun getGifFrameCount(): Int = gifBuffer?.size() ?: 0

    /**清空 GIF 缓冲（开关状态不变）*/
    fun clearGifFrames() {
        gifBuffer?.clear()
    }

    /**
     * 把缓冲里「最近 N 秒」的画面导出成 GIF 文件（同步执行，几十帧需要几百毫秒，建议在子线程调用）。
     * 导出会取走并清空缓冲，之后继续录新的。
     *
     * @return 生成的 File；未开启/还没有数据/编码失败返回 null
     */
    fun saveRecentGif(path: String, name: String): File? {
        val buffer = gifBuffer ?: return null
        if (buffer.size() == 0) return null
        val file = File(path, name)
        val dir = File(path)
        if (!dir.exists() && !dir.mkdirs()) {
            Liotc.d("Monitor", "saveRecentGif mkdirs failed: $path")
            return null
        }
        return try {
            val ok = FileOutputStream(file).use { fos ->
                BufferedOutputStream(fos).use { bos -> encodeRecentGif(bos) }
            }
            if (!ok) {
                file.delete()
                return null
            }
            Liotc.d("Monitor", "saveRecentGif ${file.absolutePath} ${file.length()} bytes")
            notifyMediaStore(file, name)
            file
        } catch (e: Exception) {
            Liotc.d("Monitor", "saveRecentGif error=${e.message}")
            null
        }
    }

    /**
     * 同 [saveRecentGif]，但通过 MediaStore 输出并返回 Uri（方便分享/预览，Android 10+ 无需存储权限）。
     */
    fun saveRecentGifUri(path: String, name: String, title: String? = null): Uri? {
        val buffer = gifBuffer ?: return null
        if (buffer.size() == 0) return null
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/gif")
            put(MediaStore.Images.Media.TITLE, title ?: name)
            put(MediaStore.Images.Media.RELATIVE_PATH, "$path/")
        }
        val uri = context.contentResolver.insert(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
        ) ?: return null
        val ok = try {
            context.contentResolver.openOutputStream(uri)?.use { os ->
                BufferedOutputStream(os).use { bos -> encodeRecentGif(bos) }
            } ?: false
        } catch (e: Exception) {
            Liotc.d("Monitor", "saveRecentGifUri error=${e.message}")
            false
        }
        if (!ok) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            return null
        }
        Liotc.d("Monitor", "saveRecentGifUri $uri")
        return uri
    }

    /**把缓冲里的帧编码成 GIF 写入 [out]；取走的帧在这里统一回收*/
    private fun encodeRecentGif(out: OutputStream): Boolean {
        val buffer = gifBuffer ?: return false
        val frames = buffer.takeAll()
        if (frames.isEmpty()) return false
        return try {
            val encoder = GifEncoder(buffer.frameIntervalMs.toInt())
            var ok = encoder.start(out, frames[0].width, frames[0].height)
            if (ok) {
                frames.forEach { encoder.addFrame(it) }
                encoder.finish()
            }
            Liotc.d("Monitor", "encodeRecentGif frames=${frames.size} ok=$ok")
            ok
        } catch (e: Exception) {
            Liotc.d("Monitor", "encodeRecentGif error=${e.message}")
            false
        } finally {
            frames.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    /**Q 以下把文件插入媒体库，Q 以上按分区写入（与拍照保存保持一致）*/
    private fun notifyMediaStore(file: File, name: String) {
        val resolver = context.contentResolver
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DATA, file.absolutePath)
                put(MediaStore.Images.Media.MIME_TYPE, "image/gif")
            }
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            context.sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE).apply {
                data = Uri.fromFile(file)
            })
        } else {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/gif")
                put(MediaStore.Images.Media.TITLE, name)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/")
            }
            resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }
    }

    /**绑定Camera*/
    fun attachCamera(camera: Camera?, avChannel: Int) {
        //换通道前清掉上一个通道残留的重发任务与应答标记
        cancelAudioCodecRetry()
        isAudioCodecResponded = false
        mMonitorThread?.stopThread()
        mMonitorThread = null
        mCamera = camera
        //缓存跟随 camera：切设备/通道时重新绑定键，上一台设备的帧不会算到新设备头上
        val newKeepFrameKey = keepFrameKeyOf(camera, avChannel)
        if (newKeepFrameKey != keepFrameKey) {
            isKeepFrameDirty = false
        }
        keepFrameKey = newKeepFrameKey
        mCamera?.registerSessionChannelCallback(this)
        mCamera?.registerIOCallback(this)
        mCamera?.registerFrameCallback(this)
        mCamera?.onAudioListener = this
        //先释放音频
//        mCamera?.releaseAudio(avChannel)

        mAvChannel = avChannel
        //释放音频
        releaseAudio()
        mCamera?.setPlayMode(mAvChannel, mPlayMode)
        mCamera?.setVoiceType(mAvChannel, mVoiceType)
        registerAVChannelRecordStatus(mAVChannelRecordStatus)
//        Liotc.d("Monitor", "attachCamera")
//        Liotc.d("Monitor", "renderJob--------->attachCamera")
//        Liotc.d("Monitor", "renderJob  surfaceIsDestroy=$surfaceIsDestroy")
        if (!surfaceIsDestroy) {
//            Liotc.d("Monitor", "renderJob  surfaceIsDestroy=$surfaceIsDestroy ---------")
            renderJob(holder)
        }
    }


    /**解绑Camera*/
    fun unAttachCamera() {
        cancelAudioCodecRetry()
        isAudioCodecResponded = false
        mAvChannel = -1
        mCamera?.onAudioListener = null
        mCamera?.unregisterSessionChannelCallback(this)
        mCamera?.unregisterFrameCallback(this)
        mCamera?.unregisterIOCallback(this)
        mCamera = null

        destroyRendjob()
        //渲染线程已停止，这里复位显示状态是安全的；保证下次进入不会沿用本次的铺满状态
        resetDisplayState()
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
//        Liotc.d("Monitor", "setWidthHeightRation wr=${this.widthRation} hr=${this.heightRation}")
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
        Liotc.d("Monitor", "setUseFrameRatio [$use] wr=$widthRation hr=$heightRation")
        relayoutVideoRect()
    }

    /**
     * 比例变化后按新比例重算显示区域，并保持当前的铺满/原始显示状态。
     *
     * 注意：这里只能用 [isUserFull] / [isFullScreen] 这种显式状态判断是否铺满，
     * 不能再用"mRectCanvas 是否覆盖控件"去推断。否则返回直播页时 surface 重建那一拍
     * 用默认比例算出来的矩形恰好盖满控件，就会被误判成铺满并一直锁存下去（偶现）。
     */
    private fun relayoutVideoRect() {
        synchronized(this) {
            if (nScreenWidth <= 0 || nScreenHeight <= 0) return
            applyOriginRect()
            //保持用户的铺满选择，或应用宿主调用 setFullScreen() 后待生效的铺满
            if (isUserFull || isFullScreen) {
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
            "Monitor",
            "updateRatioFromFrame [${w}x${h}] -> [${widthRation}:${heightRation}]"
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
     * 按真实宽高比居中计算原始显示区域，并记录缩放复位基准(vLeft/vTop/vRight/vBottom)。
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
     * 设置播放类型
     * @param playMode 播放类型
     * */
    fun setPlayMode(playMode: PlayMode) {
        mPlayMode = playMode
        mCamera?.setPlayMode(mAvChannel, mPlayMode)
    }

    /**
     *音频类型
     * */
    fun setVoiceType(voiceType: VoiceType) {
        mVoiceType = voiceType
        mCamera?.setVoiceType(mAvChannel, mVoiceType)
        earPhoneReceiver?.voiceType = voiceType
    }

    /**播放视频*/
    fun startShow() {
//        Liotc.d("Monitor", "send Audio Codec")
        mCamera?.registerSessionChannelCallback(this)
        mCamera?.registerIOCallback(this)
        mCamera?.registerFrameCallback(this)
        //直接启动视频，不再等待 0x032B；启动流程幂等，0x032B 回来时会再调一次(不会重复创建解码)
        mCamera?.startShow(context, mAvChannel, withYuv = withYuv)
        //发送 0x032A 并启动超时重发，收到 0x032B 后取消
        audioCodecRetryCount = 0
        isAudioCodecResponded = false
        sendAudioCodec()

        if (mPlayMode == PlayMode.PLAY_LIVE) {
            getMonitorVideoQuality()
        }
    }

    /**发送 0x032A（GETAUDIOOUTFORMAT），并安排一次超时重发*/
    private fun sendAudioCodec() {
        mCamera.getAudioCodec(mAvChannel)
        audioCodecRetryHandler.removeCallbacks(audioCodecRetryTask)
        audioCodecRetryHandler.postDelayed(audioCodecRetryTask, AUDIO_CODEC_RETRY_DELAY)
    }

    /**超时未收到 0x032B，重发 0x032A，最多重发 [AUDIO_CODEC_MAX_RETRY] 次*/
    private fun resendAudioCodec() {
        val camera = mCamera
        if (camera == null || mAvChannel < 0) {
//            Liotc.d("Monitor", "audio codec retry cancel, camera=$camera avChannel=$mAvChannel")
            cancelAudioCodecRetry()
            return
        }
        if (audioCodecRetryCount >= AUDIO_CODEC_MAX_RETRY) {
            Liotc.e(
                "Monitor",
                "audio codec no resp after ${AUDIO_CODEC_MAX_RETRY} retry, avChannel=$mAvChannel"
            )
            return
        }
        audioCodecRetryCount++
        Liotc.d(
            "Monitor",
            "audio codec timeout(${AUDIO_CODEC_RETRY_DELAY}ms), resend 0x032A " +
                    "${audioCodecRetryCount}/$AUDIO_CODEC_MAX_RETRY avChannel=$mAvChannel"
        )
        camera.getAudioCodec(mAvChannel)
        audioCodecRetryHandler.postDelayed(audioCodecRetryTask, AUDIO_CODEC_RETRY_DELAY)
    }

    /**收到 0x032B 或解绑时，停止重发*/
    private fun cancelAudioCodecRetry() {
        audioCodecRetryCount = 0
        audioCodecRetryHandler.removeCallbacks(audioCodecRetryTask)
    }

    fun stopShow() {
        mCamera?.stopShow(mAvChannel)
    }

    //切换分辨率的时候，停止解码视频
    private fun changeQualityStopDecoderVideo(changeing: Boolean = false) {
        if (changeing) {
            // 若正在录像，通知录像库丢弃切换过渡帧、从下一个关键帧继续写
            LocalRecordHelper.notifyVideoSwitch(mAvChannel)
        }
//        mCamera?.changeQualityStopDecoderVideo(mAvChannel, changeing)
    }

    /**监听*/
    fun setAudioListener(audioListener: AudioListener) {
        if (mVoiceType == VoiceType.ONE_WAY_VOICE && audioListener == AudioListener.UNMUTE) {
            //如果是单向语音，开启了监听，必须要关闭通话
            setAudioTalker(AudioTalker.UNTALK)
        }
        mCamera?.setAudioTrackStatus(context, mAvChannel, audioListener == AudioListener.UNMUTE)
    }

    /**通话*/
    fun setAudioTalker(audioTalker: AudioTalker) {
        if (mVoiceType == VoiceType.ONE_WAY_VOICE && audioTalker == AudioTalker.TALK) {
            //如果是单向语音，开启了通话，必须要关闭监听
            setAudioListener(AudioListener.MUTE)
        }
        mCamera?.setAudioRecordStatus(context, mAvChannel, audioTalker == AudioTalker.TALK)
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

    fun startRecord(file: String?, callback: OnResultCallback<RecordStatus>?): Boolean {
        // 先判断视频编码：没拿到编码直接结束，不进入录像流程
        val codec = mCamera?.getVideoCodec(mAvChannel) ?: -1
        if (codec < 0) {
            Liotc.d("Monitor", "startRecord video codec not ready avChannel=$mAvChannel, abort")
            callback?.onResult(RecordStatus.VIDEO_CODEC_NULL)
            return false
        }

        mCamera?.startRecord(
            context,
            mAvChannel,
            file,
            mBitmapWidth,
            mBitmapHeight
//            if (mBitmapWidth <= 1280) 1280 else mBitmapWidth,
//            if (mBitmapHeight <= 720) 720 else mBitmapHeight
        ) { result ->
            isRecording = result == RecordStatus.RECORDING
            callback?.onResult(result)
        }
        return true
    }


    fun stopRecord() {
        Liotc.d("stopRecord", "stopRecord")
        mCamera?.stopRecord()
        isRecording = false
    }

    fun registerOnMonitorVideoQualityCallback(callback: OnMonitorVideoQualityCallback?) {
        mOnMonitorVideoQualityCallback = callback
    }

    fun unRegisterOnMonitorVideoQualityCallback() {
        mOnMonitorVideoQualityCallback = null
    }

    fun getMonitorVideoQuality() {
        mCamera?.getVideoQuality(mAvChannel)
    }

    fun setMonitorVideoQuality(quality: VideoQuality, stopShow: Boolean = false) {
        Liotc.d(
            "Monitor",
            "setMonitorVideoQuality quality=$quality avChannel=$mAvChannel" +
                    " connected=${mCamera?.isSessionConnected()}"
        )
        if (mCamera?.isSessionConnected() == true) {
            if (mCamera?.setVideoQuality(mAvChannel, quality) == true) {
                // 记录切换起点：之后收帧(RecvVideoJob)/解码(DecodeVideoJob)日志都会带
                // "SW=xxxms" 相对时间，用来区分卡顿是「没收到帧」还是「解码慢/等 I 帧」
                VideoQualityTrace.begin(
                    "Monitor",
                    "quality=$quality avChannel=$mAvChannel uid=${mCamera?.uid}"
                )
                changeQualityStopDecoderVideo(true)
            } else {
                VideoQualityTrace.log("Monitor", "setMonitorVideoQuality send fail quality=$quality")
            }
        } else {
            VideoQualityTrace.log("Monitor", "setMonitorVideoQuality ignored, session not connected")
        }
    }

    private fun renderJob(holder: SurfaceHolder) {
        runCatching {
            if (isRunning && mMonitorThread?.isThreadRunning() == true) {
//                Liotc.d("Monitor", "renderJob is Running return [$isRunning]")
                return
            }
//            Liotc.d("Monitor", "surfaceDestroyed 1 renderJob=$canDraw")
            if (!canDraw) return
//            Liotc.d("Monitor", "renderJob running")
            isRunning = true

            mMonitorThread = object : MonitorThread(surfaceHolder = holder) {
                override fun run() {

                    var videoCanvas: Canvas? = null

                    mPaint.isDither = true

                    while (isThreadRunning()) {
                        if (mCamera == null) break
//                        Liotc.d(
//                            "Monitor",
//                            "renderJob -----[mLastFrame=${mLastFrame != null}],[${mLastFrame?.isRecycled == false}],canDraw=$canDraw"
//                        )
                        if (!isThreadRunning()) {
                            break
                        }
                        //优先画实时帧；刚进入直播还没有流时，若开启了保留最后一帧就把缓存帧画上去
                        val drawFrame = if (mLastFrame != null && mLastFrame?.isRecycled == false) {
                            mLastFrame
                        } else {
                            keepFrameToDraw()
                        }
                        //还没有实时帧时，用缓存帧的尺寸先修正显示比例，避免缓存帧被拉伸
                        if (drawFrame != null && drawFrame !== mLastFrame && mBitmapWidth == 0) {
                            if (updateRatio(drawFrame.width, drawFrame.height)) {
                                relayoutVideoRect()
                            }
                        }
                        if (drawFrame != null && !isChangeVideoQuality) {
                            this@Monitor.mSurHolder?.let { surfaceHolder ->
                                synchronized(surfaceHolder) {
                                    try {
                                        videoCanvas = mSurHolder?.lockCanvas()
                                        videoCanvas?.let { canvas ->

//                                            Liotc.d(
//                                                "Monitor",
//                                                "drawBitmap width=${drawFrame.width} height=${drawFrame.height}"
//                                            )
                                            if (isThreadRunning() && !drawFrame.isRecycled) {
                                                canvas.drawColor(Color.BLACK)
                                                canvas.drawBitmap(
                                                    drawFrame,
                                                    null,
                                                    mRectCanvas,
                                                    mPaint
                                                )
                                            }
                                        }
                                    } catch (e: Exception) {
                                        e.printStackTrace()
                                        Liotc.d(
                                            "Monitor",
                                            "surfaceDestroyed renderJob error=${e.message}"
                                        )
                                    } finally {
                                        videoCanvas?.let {
                                            if (this@Monitor.canDraw) {
                                                mSurHolder?.unlockCanvasAndPost(it)
                                            }
                                        }

                                    }
                                }
                            }
                        }
                        Thread.sleep(33L)
                    }
                    Liotc.d("Monitor", "renderJob end")
                }
            }
            mMonitorThread?.start()
        }.onFailure {
            Liotc.d("Monitor", "renderJob total error = ${it.message}")
        }
    }

    override fun setOnClickListener(listener: OnClickListener?) {
        mOnClickListener = listener
    }


    fun onStart() {
        Liotc.d("Monitor", "onStart")
        startShow()
    }

    fun onStop() {
        // 生命周期钩子:资源清理统一在 onDestroy 中处理
    }

    fun onDestroy() {
        Liotc.d("Monitor", "onDestroy")
        Liotc.d("Monitor", "onStop-------")
        stopShow()
        Liotc.d("Monitor", "onStop------- 111")
        //释放音频资源
        releaseAudio()
        Liotc.d("Monitor", "onStop------- 2222")
        if (isRecording) {
            stopRecord()
        }
//        mCamera = null
        Liotc.d("Monitor", "onStop------- 333")
        Liotc.d("Monitor", "surfaceDestroyed 3 onStop=$canDraw")
        unAttachCamera()
        unRegisterOnMonitorVideoQualityCallback()
        unRegisterAVChannelRecordStatus()
        unregisterEarPhoneChangeListener()
        Liotc.d("Monitor", "surfaceDestroyed 4 onDestroy")
    }

    private fun destroyRendjob() {
        isRunning = false
        mMonitorThread?.stopThread()
        kotlin.runCatching {
            mMonitorThread?.join()
        }
        mMonitorThread = null
        //开启了保留最后一帧：先拷一份到缓存，再归还复用池
        keepCurrentFrame()
        //GIF 缓冲随直播结束释放，避免长时间持有位图
        gifBuffer?.clear()
        // 归还最后一帧到复用池,避免 Bitmap 内存泄漏
        FrameBitmapPool.recycle(mLastFrame)
        mLastFrame = null
    }

    /**
     * 替换当前帧并回收旧帧。
     * 与渲染线程共用同一把锁(mSurHolder),保证"回收旧帧"与"绘制"互斥,避免绘制已回收的 Bitmap。
     */
    private fun swapFrame(bmp: Bitmap?) {
        val holder = mSurHolder
        if (holder != null) {
            synchronized(holder) {
                recycleAndReplaceFrame(bmp)
            }
        } else {
            recycleAndReplaceFrame(bmp)
        }
    }

    private fun recycleAndReplaceFrame(bmp: Bitmap?) {
        val old = mLastFrame
        mLastFrame = bmp
        if (bmp != null) {
            //收到新帧，缓存需要刷新
            isKeepFrameDirty = true
        }
        if (old != null && old !== bmp) {
            // 归还复用池（不要 recycle）：解码线程会直接复用这块像素内存
            FrameBitmapPool.recycle(old)
        }
    }

    /**
     * 把当前最后一帧拷进缓存，供下次进入同一 camera 的直播时先显示。
     * mLastFrame 来自复用池，像素会被解码线程复用，所以必须 copy 一份独立的 Bitmap。
     */
    private fun keepCurrentFrame() {
        if (!isKeepLastFrame || !isKeepFrameDirty) return
        val key = keepFrameKey
        if (key == null) {
            Liotc.d("Monitor", "keepCurrentFrame skip: no camera")
            return
        }
        val holder = mSurHolder
        val frame = if (holder != null) synchronized(holder) { mLastFrame } else mLastFrame
        if (frame == null || frame.isRecycled) return
        val copy = runCatching { frame.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        if (copy == null) {
            Liotc.d("Monitor", "keepCurrentFrame copy failed")
            return
        }
        isKeepFrameDirty = false
        val savedAt = SystemClock.elapsedRealtime()
        synchronized(keepFrameLock) {
            //顺带丢掉已经超时的缓存，避免过期画面一直占着内存
            pruneExpiredFramesLocked(savedAt)
            val old = sKeepFrames.put(key, KeepFrame(copy, savedAt))
            if (old != null && old.bitmap !== copy && !old.bitmap.isRecycled) {
                old.bitmap.recycle()
            }
            //超出上限时淘汰最久未用的，避免缓存的画面长期占内存
            while (sKeepFrames.size > MAX_KEEP_FRAMES) {
                val iterator = sKeepFrames.entries.iterator()
                if (!iterator.hasNext()) break
                val evicted = iterator.next().value
                iterator.remove()
                if (!evicted.bitmap.isRecycled) evicted.bitmap.recycle()
            }
        }
        Liotc.d("Monitor", "keepCurrentFrame key=$key ${copy.width}x${copy.height}")
    }

    /**没有实时帧时用于绘制的缓存帧（按当前 camera 取）；未开启开关或已超过有效期时返回 null*/
    private fun keepFrameToDraw(): Bitmap? {
        if (!isKeepLastFrame) return null
        val key = keepFrameKey ?: return null
        val now = SystemClock.elapsedRealtime()
        synchronized(keepFrameLock) {
            val keep = sKeepFrames[key] ?: return null
            val age = now - keep.savedAtUptime
            if (age > KEEP_FRAME_TIMEOUT_MS) {
                sKeepFrames.remove(key)
                if (!keep.bitmap.isRecycled) keep.bitmap.recycle()
                Liotc.d("Monitor", "keepFrameToDraw expired key=$key age=${age}ms")
                return null
            }
            return keep.bitmap.takeIf { !it.isRecycled }
        }
    }

    /**清掉已超过有效期的缓存帧（调用方需持有 [keepFrameLock]）*/
    private fun pruneExpiredFramesLocked(now: Long) {
        val iterator = sKeepFrames.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.savedAtUptime > KEEP_FRAME_TIMEOUT_MS) {
                iterator.remove()
                val bitmap = entry.value.bitmap
                if (!bitmap.isRecycled) bitmap.recycle()
                Liotc.d("Monitor", "keepFrame expired key=${entry.key}")
            }
        }
    }


    /**当前滑动模式是否允许横向滑动*/
    private fun canScrollHorizontally(): Boolean =
        scrollMode == ScrollMode.BOTH || scrollMode == ScrollMode.HORIZONTAL

    /**当前滑动模式是否允许竖直滑动*/
    private fun canScrollVertically(): Boolean =
        scrollMode == ScrollMode.BOTH || scrollMode == ScrollMode.VERTICAL

    /**
     * 画面是否已放大且当前滑动模式允许拖动。
     * 用显示区域与原始区域的尺寸比较，避免依赖可能被夹取过的 mCurrentScale。
     */
    private fun isVideoCanMove(): Boolean {
        val originWidth = vRight - vLeft
        val originHeight = vBottom - vTop
        if (originWidth <= 0 || originHeight <= 0) return false
        val canMoveH = canScrollHorizontally() && mRectCanvas.width() > originWidth
        val canMoveV = canScrollVertically() && mRectCanvas.height() > originHeight
        return canMoveH || canMoveV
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

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent?): Boolean {
        val evt = event ?: return true
        Liotc.d("Monitor", "motion event action [${evt.action}]")
        when (evt.action and MotionEvent.ACTION_MASK) {
            MotionEvent.ACTION_DOWN -> {
                mDownTime = System.currentTimeMillis()
                //画面已放大且允许滑动时自己处理滑动并独占手势，否则交给父布局
                val canMove = isVideoCanMove()
                mPinchedMode = if (canMove) DRAG else NONE
                disallowParentIntercept(canMove)

                mStartPoint.set(evt.x, evt.y)
                mStartClickPoint.set(evt.x, evt.y)
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (isZoomEnabled) {
                    val dist = spacing(evt)
                    if (dist > mTouchSlop) {
                        mPinchedMode = ZOOM
                        mOrigDist = dist
                        //双指缩放由画面处理，父布局不拦截
                        disallowParentIntercept(true)
                    }
                }
            }

            MotionEvent.ACTION_MOVE -> {
                //注意：这里不要 return，否则会跳过 mGestureDetector，导致双击/单击/onFling 丢失事件
                if (mPinchedMode == ZOOM && isZoomEnabled) {
                    scaleVideo(evt)
                } else if (mPinchedMode == DRAG && scrollMode != ScrollMode.NONE) {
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
        Liotc.d("Monitor", "spacing [${event.pointerCount}]")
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
        if (scrollMode == ScrollMode.NONE) {
            return true
        }
        if (System.currentTimeMillis() - mLastZoomTime < 33) {
            return true
        }
        mCurrentPoint.set(event.x, event.y)

        var offsetX = (mCurrentPoint.x - mStartPoint.x).toInt()
        var offsetY = (mCurrentPoint.y - mStartPoint.y).toInt()
        //按滑动模式屏蔽不支持的方向
        if (!canScrollHorizontally()) offsetX = 0
        if (!canScrollVertically()) offsetY = 0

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
        if (!isZoomEnabled) {
            return true
        }
        Liotc.d("Monitor", "scaleVideo 1 [${event.pointerCount}]")
        if (System.currentTimeMillis() - mLastZoomTime < 33 || event.pointerCount == 1) {
            return true
        }
        val newDist = spacing(event)
        Liotc.d("Monitor", "scaleVideo 2 [$newDist]")
        if (mOrigDist == 0f) {
            return true
        }
        val scale = newDist / mOrigDist
        mCurrentScale *= scale
        mOrigDist = newDist
        Liotc.d("Monitor", "scaleVideo 3 [$mCurrentScale],[$mCurrentMaxScale],[$scale]")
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
        Liotc.d("Monitor", "scaleVideo 4 ")
        if (scaleWidth <= origWidth || scaleHeight <= origHeight) {
            //缩回原始大小，铺满状态随之结束
            isUserFull = false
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
        Liotc.d("Monitor", "scaleVideo 5 ")
        mLastZoomTime = System.currentTimeMillis()
        return false
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surfaceIsDestroy = false
        canDraw = true


        Liotc.d("Monitor", "surfaceDestroyed surfaceCreated")
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        Liotc.d(
            "Monitor",
            "surfaceChanged [screen[$nScreenWidth,$nScreenHeight]],[surface[$width,$height]],measured[$measuredWidth,$measuredHeight],wr=${widthRation} hr=${heightRation}"
        )
        synchronized(this) {
            //画布尺寸必须以 surface 为准（lockCanvas 拿到的就是这块区域），measured 只做兜底：
            //返回直播页时 measuredWidth/measuredHeight 可能还是上一次的尺寸，用它算显示区域会算错
            val w = if (width > 0) width else measuredWidth
            val h = if (height > 0) height else measuredHeight
            mRectMonitor.set(0, 0, w, h)
            val sizeChanged = w != nScreenWidth || h != nScreenHeight
            nScreenWidth = w
            nScreenHeight = h

            //尺寸没变就不重算，避免打断当前显示区域（也避免用默认比例覆盖首帧给出的真实比例）
            if (sizeChanged || mRectCanvas.isEmpty) {
                //按当前显示比例（可能是首帧给出的竖屏比例）居中计算显示区域
                applyOriginRect()
            }
            //保持用户的铺满选择
            if (isUserFull || isFullScreen) {
                _setFullScreen()
            }
            Liotc.d("Monitor", "surfaceChanged rect=$mRectCanvas isUserFull=$isUserFull")
        }
        surfaceIsDestroy = false
        canDraw = true
        Liotc.d("Monitor", "surfaceDestroyed surfaceChanged")
        renderJob(holder)
        if (!isFirstDefaultFull && isDefaultFull) {
            isFirstDefaultFull = true
            isFullScreen = false
            isUserFull = true
            _setFullScreen()
        }
    }

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        Liotc.d("Monitor", "surfaceDestroyed 1")
        surfaceIsDestroy = true
        canDraw = false
        //开启了保留最后一帧：销毁前把这一帧拷进缓存，供下次进入直播时先显示
        keepCurrentFrame()
        isRunning = false
        mMonitorThread?.stopThread()
    }

    override fun receiveFrameData(camera: Camera?, avChannel: Int, bmp: Bitmap?) {


    }

    override fun receiveFrameData(camera: Camera?, avChannel: Int, bmp: Bitmap?, time: Long) {
        if (avChannel != mAvChannel) {
//            Liotc.d("Monitor", "receiveFrameData error [$avChannel],[$mAvChannel],[${bmp == null}]")
        }
        if (avChannel == mAvChannel) {
//            Liotc.d(
//                "Monitor",
//                "receiveFrameData success [$avChannel],[$mAvChannel],[${bmp == null}]"
//            )


            if (mMonitorThread?.isThreadRunning() != true && !surfaceIsDestroy) {
//                Liotc.d("Monitor", "restart render job")
//                Liotc.d("Monitor", "renderJob--------->receiveFrameData")
                renderJob(holder)
            }

            //与 surfaceChanged 保持一致：统一使用 surface 尺寸。
            //surface 还没就绪时保持原值，避免用 0 或过期的 measured 尺寸算出错误矩形
            if (mRectMonitor.width() > 0 && mRectMonitor.height() > 0) {
                nScreenWidth = mRectMonitor.width()
                nScreenHeight = mRectMonitor.height()
            }

            //视频分辨率是否变化（首次收到帧时 mBitmapWidth/mBitmapHeight 为 0，不参与判断）
            val isFrameSizeChanged = (bmp?.width ?: 0) > 0 && (bmp?.height ?: 0) > 0 &&
                    (mBitmapWidth != bmp?.width || mBitmapHeight != bmp?.height)
            if (mBitmapWidth != 0 && mBitmapHeight != 0) {
                isChangeVideoQuality = isFrameSizeChanged
                if (isChangeVideoQuality) {
                    //视频大小不同，说明切换了分辨率，这时候请求当前分辨率
                    getMonitorVideoQuality()
                }
            }
            mBitmapWidth = bmp?.width ?: 0
            mBitmapHeight = bmp?.height ?: 0

            //清晰度切换排查：记录「解码结果真正到达界面」的时刻/分辨率（节流 500ms）
            if (VideoQualityTrace.isActive()) {
                val traceNow = SystemClock.uptimeMillis()
                if (isFrameSizeChanged || traceNow - mLastFrameTraceLogAt >= 500L) {
                    mLastFrameTraceLogAt = traceNow
                    VideoQualityTrace.log(
                        "Monitor",
                        "receiveFrameData ${bmp?.width}x${bmp?.height}" +
                                " frameSizeChanged=$isFrameSizeChanged"
                    )
                }
            }

            swapFrame(bmp)
            //GIF 录制：把新帧按间隔采样存进环形缓冲（内部自己缩放/拷贝，不持有原帧）
            gifBuffer?.offer(bmp)

            val isScreenChanged = nScreenHeight != mCurVideoHeight || nScreenWidth != mCurVideoWidth
            if (isFrameSizeChanged || isScreenChanged) {
                mCurVideoWidth = nScreenWidth
                mCurVideoHeight = nScreenHeight

                //首次收到帧或分辨率变化时确定显示比例：开启 useFrameRatio 时取帧的真实宽高比（横屏/竖屏），
                //否则沿用 setWidthHeightRation 设置的比例；随后按新比例重新布局并保持当前显示状态
                updateRatio(bmp?.width ?: 0, bmp?.height ?: 0)
                relayoutVideoRect()
            } else if (isFullScreen) {
                _setFullScreen()
            }
        }
    }

    override fun receiveFrameDataTime(time: Long) {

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
            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_GETAUDIOOUTFORMAT_RESP -> {
                Liotc.d("Monitor", " Audio Codec resp avChannel=$avChannel mAvChannel=$mAvChannel")
                if (avChannel != mAvChannel) {
                    Liotc.d("Monitor", "Audio Codec resp ignored, not this channel")
                    return
                }
                if (isAudioCodecResponded) {
                    //重发产生的重复应答，首个已处理过，直接丢弃
                    Liotc.d("Monitor", "Audio Codec resp duplicated, ignored")
                    return
                }
                isAudioCodecResponded = true
                cancelAudioCodecRetry()
                mCamera?.startShow(context, mAvChannel, withYuv = withYuv)
            }

            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_GETSTREAMCTRL_RESP -> {
                //获取清晰度
                data?.let {
                    if (it.size >= 5) {
                        when (it[4].toInt()) {
                            VideoQuality.FHD.value -> {
                                mVideoQuality = VideoQuality.FHD
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.FHD)
                            }

                            VideoQuality.HD.value -> {
                                mVideoQuality = VideoQuality.HD
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.HD)
                            }

                            VideoQuality.SMOOTH.value -> {
                                mVideoQuality = VideoQuality.SMOOTH
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.SMOOTH)
                            }

                            VideoQuality.SSD.value -> {
                                mVideoQuality = VideoQuality.SSD
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.SSD)
                            }

                            else -> {
                                mVideoQuality = VideoQuality.SD
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.SD)
                            }
                        }
                    }
                }
            }

            AVIOCTRLDEFs.IOTYPE_USER_IPCAM_SETSTREAMCTRL_RESP -> {
                //设置清晰度
                data?.let {
                    if (it.size >= 5) {
                        when (it[4].toInt()) {
                            VideoQuality.FHD.value -> {
                                mVideoQuality = VideoQuality.FHD
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.FHD)
                            }

                            VideoQuality.HD.value -> {
                                mVideoQuality = VideoQuality.HD
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.HD)
                            }

                            VideoQuality.SMOOTH.value -> {
                                mVideoQuality = VideoQuality.SMOOTH
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.SMOOTH)
                            }

                            VideoQuality.SSD.value -> {
                                mVideoQuality = VideoQuality.SSD
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.SSD)
                            }

                            else -> {
                                mVideoQuality = VideoQuality.SD
                                mOnMonitorVideoQualityCallback?.onMonitorVideoQuality(VideoQuality.SD)
                            }
                        }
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
                context.sendBroadcast(Intent(Intent.ACTION_MEDIA_SCANNER_SCAN_FILE).apply {
                    data = Uri.fromFile(file)
                })
                return file
            } else {
                throw SecurityException("requires Manifest.permission.READ_EXTERNAL_STORAGE and Manifest.permission.WRITE_EXTERNAL_STORAGE")
            }
        } else {
            val file = File(path, name)
            FileOutputStream(file).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 90, fos)
                fos.flush()
            }
            val contentResolver = context.contentResolver
            val value = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/*")
                put(MediaStore.Images.Media.TITLE, name)
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/")
            }
            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, value)
                ?.let { uri ->
                    FileInputStream(file).use { fis ->
                        BufferedInputStream(fis).use { bis ->
                            contentResolver.openOutputStream(uri)?.use { os ->
                                BufferedOutputStream(os).use { bos ->
                                    val buffer = ByteArray(1024 * 8)
                                    var length: Int
                                    while (bis.read(buffer).also { length = it } != -1) {
                                        bos.write(buffer, 0, length)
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
                    bitmap.compress(Bitmap.CompressFormat.JPEG, 90, os)
                }
                return it
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
        return null
    }

    enum class PTZ {
        left, top, right, bottom
    }

    fun interface OnPtzListener {
        fun onPtz(ptz: PTZ)
    }

    fun interface OnMonitorVideoQualityCallback {
        fun onMonitorVideoQuality(quality: VideoQuality)
    }

    override fun onListenerStatus(status: Boolean) {
        onAudioListener?.onListenerStatus(status)
    }

    override fun onTalkStatus(status: Boolean) {
        onAudioListener?.onTalkStatus(status)
    }



    override fun onAudioRecordVolume(volume: Double) {
        onAudioListener?.onAudioRecordVolume(volume)
    }

    //注册外放监听
    fun registerEarphoneChangeListener() {
        if (!this::audioManager.isInitialized) {
            val service = context.getSystemService(Context.AUDIO_SERVICE)
            if (service is AudioManager) {
                audioManager = service
            } else {
                Liotc.e("Monitor", "AudioManager is not available")
                return
            }
        }
        if (isRegisterEarphonesReceiver) return
        isRegisterEarphonesReceiver = true
        if (earPhoneReceiver == null) {
            earPhoneReceiver = EarphonesReceiver(audioManager, mVoiceType)
        }
        earPhoneReceiver?.voiceType = mVoiceType
        val receiver = earPhoneReceiver ?: return
        val filter = receiver.getIntentFilter()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            context.registerReceiver(receiver, filter)
        }
        // Android 6.0+ 再注册音频设备回调:设备就绪后的增删可更可靠地切换路由
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !isRegisterAudioDeviceCallback) {
            isRegisterAudioDeviceCallback = true
            audioManager.registerAudioDeviceCallback(receiver.audioDeviceCallback, null)
        }
    }

    fun unregisterEarPhoneChangeListener() {
        kotlin.runCatching {
            if (isRegisterEarphonesReceiver) {
                isRegisterEarphonesReceiver = false
                earPhoneReceiver?.let { receiver ->
                    context?.unregisterReceiver(receiver)
                }
            }
            if (isRegisterAudioDeviceCallback) {
                isRegisterAudioDeviceCallback = false
                earPhoneReceiver?.let { receiver ->
                    audioManager.unregisterAudioDeviceCallback(receiver.audioDeviceCallback)
                }
            }
        }
    }

    companion object {
        /**最多同时缓存几路 camera 的画面，超出按最久未用淘汰*/
        private const val MAX_KEEP_FRAMES = 6

        /**
         * 缓存帧的有效期：超过这个时间就不再显示。
         * 设备离线太久后，上次的画面已经没有参考价值，继续画上去反而误导用户。
         */
        private const val KEEP_FRAME_TIMEOUT_MS = 10 * 60 * 1000L

        /**缓存帧 + 保存时刻（[SystemClock.elapsedRealtime]，含设备休眠时间）*/
        private class KeepFrame(val bitmap: Bitmap, val savedAtUptime: Long)

        /**
         * 按 camera 分桶缓存的最后一帧：key = camera.uid + 通道。
         *
         * 只存在于进程内存，所以「退出 App 再进入」时自然没有缓存；
         * 同一 App 内退出直播界面再进入同一 camera 时，可以先把上次的画面画上去。
         * accessOrder = true 即 LRU：先淘汰最久没被绘制过的那路画面。
         * 超过 [KEEP_FRAME_TIMEOUT_MS] 的帧取出时直接丢弃，不参与绘制。
         * Bitmap 不持有 Context，不会造成内存泄漏。
         */
        private val sKeepFrames =
            LinkedHashMap<String, KeepFrame>(MAX_KEEP_FRAMES, 0.75f, true)

        /**保护 [sKeepFrames] 的读写与回收*/
        private val keepFrameLock = Any()

        /**缓存键：同一 camera 的不同通道画面不同，需要分开缓存*/
        private fun keepFrameKeyOf(camera: Camera?, avChannel: Int): String? {
            val uid = camera?.uid
            if (uid.isNullOrEmpty()) return null
            return "$uid#$avChannel"
        }

        /**清掉所有 camera 的缓存帧（例如退出 App / 切换账号时主动释放内存）*/
        @JvmStatic
        fun clearAllKeepFrames() {
            synchronized(keepFrameLock) {
                val iterator = sKeepFrames.values.iterator()
                while (iterator.hasNext()) {
                    val bitmap = iterator.next().bitmap
                    if (!bitmap.isRecycled) bitmap.recycle()
                }
                sKeepFrames.clear()
            }
            Liotc.d("Monitor", "clearAllKeepFrames")
        }
    }

}

/**
 * 监听开关
 * @param MUTE  静音
 * @param UNMUTE 开启
 */
enum class AudioListener {
    MUTE, UNMUTE
}

enum class AudioTalker {
    TALK, UNTALK
}


open class MonitorThread(
    var surfaceHolder: SurfaceHolder?,
    var isRunning: Boolean = true,
    var canDraw: Boolean = true
) : Thread() {
    fun stopThread() {
        isRunning = false
        canDraw = false
    }

    fun isThreadRunning() = isRunning && canDraw
}