package com.jkapp.aec

import android.util.Log

/**
 * 单个通道的回声消除处理器（WebRTC AEC3 + NS + HPF）。
 *
 * 与旧的 com.tutk.libSLC.AcousticEchoCanceler 相比：
 *  - 换成 webrtc-audio-processing 的 AEC3（libjk_aec.so），效果与 PCM 双向一致；
 *  - 每个通道一个 native 句柄，多路双向并发互不影响；
 *  - 帧长按 10ms 整数倍聚合（8kHz 下 160 字节），不足补零，保证 far/near 严格同长。
 *
 * 用法（保持旧调用点形状）：
 * ```
 * aec.open(8000, 16)
 * aec.capture(decodedPcm, len)   // 下行：解码后、写 AudioTrack 前喂远端参考
 * aec.play(micPcm, size)         // 上行：采集后、编码前做消除（原地修改 micPcm）
 * aec.close()
 * ```
 *
 * 注意：far 参考必须连续。播放暂停期间不调用 [capture] 时，[play] 会用静音补足，
 * 不会让参考流与采集流错位。
 */
class AecProcessor(private val delayMs: Int = DEFAULT_DELAY_MS) {

    companion object {
        private const val TAG = "AecProcessor"

        /** 延迟提示：与君正方案一致，帮助 AEC3 快速收敛（内部仍会自动估计） */
        const val DEFAULT_DELAY_MS = 60

        /** far 环形缓冲容量（秒），仅作为上限保护 */
        private const val FAR_CAPACITY_SECONDS = 1

        /**
         * far 与 near 的配对深度上限（毫秒）。
         * 解码突发会让 far 跑在前面，超过该深度时丢弃最旧的远端数据，
         * 使配对偏移保持在 AEC3 的延迟估计范围内。
         */
        private const val MAX_PAIR_DEPTH_MS = 400
    }

    private var handle = 0L

    /** 10ms 对应字节数（16bit 单声道） */
    private var blockBytes = 0

    // far 环形缓冲
    private var farBuf = ByteArray(0)
    private var farCap = 0
    private var farHead = 0
    private var farCount = 0
    private var maxDepth = 0

    // 复用的工作缓冲，避免每帧分配
    private var nearScratch = ByteArray(0)
    private var outScratch = ByteArray(0)
    private var farScratch = ByteArray(0)

    val isOpened: Boolean
        get() = handle != 0L

    /**
     * 打开 AEC。
     *
     * @param rate 采样率，需与采集端一致（当前工程固定 8000）
     * @param bits 位深，仅支持 16
     */
    @Synchronized
    fun open(rate: Int, bits: Int): Boolean {
        closeInternal()
        if (bits != 16) {
            Log.w(TAG, "open: only 16bit supported, bits=$bits")
            return false
        }
        val h = try {
            JkAec.nativeCreate(rate)
        } catch (t: Throwable) {
            // libjk_aec.so 缺失或加载失败时降级为直通，不影响上下行
            Log.e(TAG, "open: load jk_aec failed", t)
            return false
        }
        if (h == 0L) {
            Log.w(TAG, "open: nativeCreate failed, rate=$rate")
            return false
        }
        handle = h
        blockBytes = rate / 100 * 2
        farCap = rate * 2 * FAR_CAPACITY_SECONDS
        farBuf = ByteArray(farCap)
        farHead = 0
        farCount = 0
        maxDepth = rate * 2 / 1000 * MAX_PAIR_DEPTH_MS
        Log.d(TAG, "open: rate=$rate block=$blockBytes cap=$farCap maxDepth=$maxDepth")
        return true
    }

    /**
     * 喂入远端参考（下行解码后的 PCM）。
     *
     * @param far    远端 PCM（16bit 单声道）
     * @param length 有效字节数
     */
    @Synchronized
    fun capture(far: ByteArray, length: Int) {
        if (handle == 0L || length <= 0) return
        val len = if (length > far.size) far.size else length
        writeFar(far, 0, len)
        // 控制配对深度，防止解码突发导致 far 无限领先
        if (farCount > maxDepth) {
            dropFar(farCount - maxDepth)
        }
    }

    /**
     * 近端消回声，结果原地写回 near。
     *
     * @param near   麦克风采集的 PCM（16bit 单声道）
     * @param length 有效字节数，可非 10ms 整数倍（内部补零到块边界处理，回写时截断）
     */
    @Synchronized
    fun play(near: ByteArray, length: Int) {
        if (handle == 0L || length <= 0) return
        val len = if (length > near.size) near.size else length
        val padded = (len + blockBytes - 1) / blockBytes * blockBytes

        ensureScratch(padded)
        System.arraycopy(near, 0, nearScratch, 0, len)
        if (padded > len) {
            java.util.Arrays.fill(nearScratch, len, padded, 0)
        }
        readFar(farScratch, padded)

        val rc = JkAec.nativeProcess(
            handle, farScratch, nearScratch, outScratch, padded, delayMs, 1.0f, 1.0f
        )
        if (rc > 0) {
            System.arraycopy(outScratch, 0, near, 0, len)
        } else {
            // 处理失败时保持近端直通，避免上行中断
            Log.w(TAG, "play: nativeProcess rc=$rc, passthrough")
        }
    }

    @Synchronized
    fun close() {
        closeInternal()
    }

    private fun closeInternal() {
        if (handle != 0L) {
            JkAec.nativeDestroy(handle)
            handle = 0L
        }
        blockBytes = 0
        farHead = 0
        farCount = 0
        farBuf = ByteArray(0)
        farCap = 0
        maxDepth = 0
    }

    private fun ensureScratch(size: Int) {
        if (nearScratch.size < size) {
            nearScratch = ByteArray(size)
            outScratch = ByteArray(size)
            farScratch = ByteArray(size)
        }
    }

    private fun dropFar(len: Int) {
        if (farCap == 0) return
        val d = if (len > farCount) farCount else len
        farHead = (farHead + d) % farCap
        farCount -= d
    }

    private fun writeFar(src: ByteArray, offset: Int, length: Int) {
        if (farCap == 0 || length <= 0) return
        var off = offset
        var len = length
        // 单次写入超过容量时只保留最后 farCap 字节
        if (len > farCap) {
            off += len - farCap
            len = farCap
        }
        if (farCount + len > farCap) {
            dropFar(farCount + len - farCap)
        }
        val tail = (farHead + farCount) % farCap
        val first = if (tail + len <= farCap) len else farCap - tail
        System.arraycopy(src, off, farBuf, tail, first)
        if (len - first > 0) {
            System.arraycopy(src, off + first, farBuf, 0, len - first)
        }
        farCount += len
    }

    /** 取 length 字节远端数据；不足部分补静音（表示此刻没有可播放的远端信号） */
    private fun readFar(dst: ByteArray, length: Int) {
        if (farCap == 0) {
            java.util.Arrays.fill(dst, 0, length, 0)
            return
        }
        val take = if (length > farCount) farCount else length
        if (take > 0) {
            val first = if (farHead + take <= farCap) take else farCap - farHead
            System.arraycopy(farBuf, farHead, dst, 0, first)
            if (take - first > 0) {
                System.arraycopy(farBuf, 0, dst, first, take - first)
            }
            farHead = (farHead + take) % farCap
            farCount -= take
        }
        if (take < length) {
            java.util.Arrays.fill(dst, take, length, 0)
        }
    }
}
