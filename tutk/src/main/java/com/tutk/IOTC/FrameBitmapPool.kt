package com.tutk.IOTC

import android.graphics.Bitmap
import android.os.SystemClock

/**
 * 视频帧 Bitmap 复用池（按尺寸分组）。
 *
 * 解码线程每帧 [obtain]，显示端在切换到新帧时把旧帧 [recycle] 回来，
 * 省掉每帧一次 8~12MB 的 Bitmap 分配与清零，避免频繁 GC。
 *
 * 归还的帧需要经过 [COOLDOWN_MS] 冷却才允许再次取用：
 * 渲染线程可能仍持有上一帧引用正在 drawBitmap，直接覆盖像素会造成画面撕裂，
 * 冷却时间远大于一次绘制耗时，因此不需要调用方额外加锁。
 */
internal object FrameBitmapPool {

    /** 每个尺寸最多缓存多少块 */
    private const val MAX_PER_SIZE = 4

    /** 最多保留几个尺寸分组，避免分辨率切换后旧池长期占内存 */
    private const val MAX_SIZE_GROUPS = 2

    /** 归还后冷却时间，远大于单帧绘制耗时 */
    private const val COOLDOWN_MS = 200L

    private class Entry(val bitmap: Bitmap, val availableAt: Long)

    private val lock = Any()

    /** key = width<<32 | height，LinkedHashMap 按插入顺序淘汰最老的分组 */
    private val pools = LinkedHashMap<Long, ArrayList<Entry>>()

    /**
     * 取一块指定尺寸的可写 Bitmap：优先复用池中已过冷却期的，
     * 没有则新建。返回的 Bitmap 归调用方所有，填充完交给下游。
     */
    fun obtain(width: Int, height: Int): Bitmap {
        require(width > 0 && height > 0) { "invalid bitmap size ${width}x$height" }
        synchronized(lock) {
            val key = keyOf(width, height)
            val list = pools[key]
            val now = SystemClock.uptimeMillis()
            if (list != null) {
                for (i in list.indices.reversed()) {
                    val entry = list[i]
                    if (entry.availableAt > now) continue
                    list.removeAt(i)
                    val bitmap = entry.bitmap
                    if (!bitmap.isRecycled && bitmap.isMutable
                        && bitmap.width == width && bitmap.height == height
                    ) {
                        return bitmap
                    }
                }
            } else {
                while (pools.size >= MAX_SIZE_GROUPS) {
                    val oldestKey = pools.keys.first()
                    pools.remove(oldestKey)
                }
                pools[key] = ArrayList()
            }
            return Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        }
    }

    /** 归还一块不再显示的帧；调用方之后不能再持有/使用该 Bitmap */
    fun recycle(bitmap: Bitmap?) {
        if (bitmap == null) return
        synchronized(lock) {
            if (bitmap.isRecycled || !bitmap.isMutable) return
            val list = pools[keyOf(bitmap.width, bitmap.height)] ?: return
            if (list.size >= MAX_PER_SIZE) return
            if (list.any { it.bitmap === bitmap }) return
            list.add(Entry(bitmap, SystemClock.uptimeMillis() + COOLDOWN_MS))
        }
    }

    /** 释放所有缓存（解码器重建/尺寸切换时可调用） */
    fun clear() {
        synchronized(lock) { pools.clear() }
    }

    private fun keyOf(width: Int, height: Int): Long =
        (width.toLong() shl 32) or (height.toLong() and 0xFFFFFFFFL)
}
