package com.tutk.IOTC

import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
import java.util.ArrayDeque

/**
 * 最近若干秒的 GIF 帧缓冲（环形队列）。
 *
 * 按 [fps] 间隔采样（不是每个实时帧都存），并把每帧等比缩放到长边不超过 [maxSide]，
 * 只保留最近 [seconds] 秒，超出淘汰最老的并 recycle —— 3 秒 8fps 480px 大约十几 MB，
 * 实时预览场景可控，所以默认关闭，由业务按需打开。
 *
 * @param rotation 画面需要旋转时传入（竖屏播放器用），缩放与旋转一次矩阵完成
 */
class GifFrameBuffer(
    seconds: Int,
    fps: Int = 8,
    private val maxSide: Int = 480,
    private val rotation: Int = 0
) {

    /**采样间隔，同时作为导出 GIF 时每帧的停留时间*/
    val frameIntervalMs: Long = (1000L / fps.coerceIn(1, 30)).coerceAtLeast(40L)

    private val maxFrames: Int =
        (seconds.coerceIn(1, 30) * 1000L / frameIntervalMs).toInt().coerceIn(2, 300)

    private val lock = Any()
    private val frames = ArrayDeque<Bitmap>()
    private var lastAcceptMs = 0L

    /**投递一帧实时画面：内部会自己缩放/旋转并拷贝，不持有原帧引用，可在解码线程直接调用*/
    fun offer(bitmap: Bitmap?) {
        if (bitmap == null || bitmap.isRecycled) return
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (now - lastAcceptMs < frameIntervalMs) return
            lastAcceptMs = now
        }
        val frame = convert(bitmap) ?: return
        synchronized(lock) {
            frames.addLast(frame)
            while (frames.size > maxFrames) {
                frames.pollFirst()?.let { old -> if (!old.isRecycled) old.recycle() }
            }
        }
    }

    /**当前缓冲的帧数*/
    fun size(): Int = synchronized(lock) { frames.size }

    /**取走全部帧并清空缓冲，调用方负责用完后 recycle*/
    fun takeAll(): List<Bitmap> = synchronized(lock) {
        val list = frames.toList()
        frames.clear()
        list
    }

    /**清空缓冲并回收内存*/
    fun clear() {
        takeAll().forEach { if (!it.isRecycled) it.recycle() }
    }

    private fun convert(src: Bitmap): Bitmap? {
        val width = src.width
        val height = src.height
        if (width <= 0 || height <= 0) return null
        val maxEdge = maxOf(width, height)
        val scale = if (maxEdge > maxSide) maxSide.toFloat() / maxEdge else 1f
        return runCatching {
            if (rotation % 360 == 0) {
                val w = (width * scale).toInt().coerceAtLeast(1)
                val h = (height * scale).toInt().coerceAtLeast(1)
                Bitmap.createScaledBitmap(src, w, h, true)
            } else {
                val matrix = Matrix()
                matrix.postScale(scale, scale)
                matrix.postRotate(rotation.toFloat())
                Bitmap.createBitmap(src, 0, 0, width, height, matrix, true)
            }
        }.getOrNull()
    }
}
