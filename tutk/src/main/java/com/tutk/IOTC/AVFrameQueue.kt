package com.tutk.IOTC

import com.tutk.IOTC.camera.vLog
import java.util.ArrayDeque
import java.util.concurrent.locks.ReentrantLock

/**
 * 视频/音频帧队列。
 *
 * 线程模型：单生产者（接收线程 addLast）+ 单消费者（解码线程 removeHead）
 *          + 偶发清空（cleanup 线程 removeAll）。
 *
 * 修复要点（相对旧实现）：
 * 1. 单锁保护所有 listData / 计数访问，addLast 与 removeHead 真正互斥。
 * 2. 移除手工维护的 mSize，改为读 ArrayDeque.size，彻底消除计数不一致。
 * 3. ArrayList.removeAt(0)（O(n)）→ ArrayDeque.pollFirst()（O(1)）。
 * 4. getFirstFrame() 用 try/finally 保证 unlock，修复漏解锁死锁。
 * 5. 水位控制改批量丢帧到低水位，丢帧时置空 frmData 尽早释放大数组。
 * 6. 新增 removeHeadIfNotIFrame()，供解码丢帧循环原子使用，
 *    消除 isFirstIFrame() + removeHead() 的竞态窗口。
 */
class AVFrameQueue(
    private val maxSize: Int = DEFAULT_MAX_SIZE,
    private val lowSize: Int = DEFAULT_LOW_SIZE
) {

    companion object {
        /** 默认高水位（音频等小帧队列沿用旧值） */
        private const val DEFAULT_MAX_SIZE = 1500

        /** 默认低水位 */
        private const val DEFAULT_LOW_SIZE = 1200
    }

    private val listData = ArrayDeque<AVFrame>()

    @Volatile
    var isDroping = false

    private val lock = ReentrantLock()

    /**
     * 当前队列长度。
     * 直接读 deque（加锁），不再手工维护，避免与 listData 不一致。
     * 保留 `mSize` 名字以兼容现有调用方（如 `queue.mSize <= 0`）。
     */
    val mSize: Int
        get() {
            lock.lock()
            try {
                return listData.size
            } finally {
                lock.unlock()
            }
        }

    /** 移除并返回队首帧；队列空返回 null */
    fun removeHead(): AVFrame? {
        lock.lock()
        try {
            return listData.pollFirst()
        } finally {
            lock.unlock()
        }
    }

    /**
     * 入队；超过高水位时批量丢到低水位，避免队列无限增长。
     *
     * 直播视频队列水位必须很小：25fps 下 30 帧 ≈ 1.2s，10 帧 ≈ 0.4s。
     * 旧值 1500/1200 相当于 60s/48s，一旦积压延迟就以分钟计。
     */
    fun addLast(avFrame: AVFrame) {
        vLog("JKVideo","addLast 000 size=${listData.size} maxSize=${maxSize} lowSize=${lowSize}")
        lock.lock()
        vLog("JKVideo","addLast 111 ${listData.size}")
        try {
            if (listData.size > maxSize) {
                while (listData.size > lowSize) {
                    val dropped = listData.pollFirst() ?: break
                    dropped.frmData = null   // 尽早释放大 ByteArray，降低 GC 压力
                }
            }
            listData.addLast(avFrame)
        } finally {
            lock.unlock()
        }
    }

    /**
     * 追帧：丢弃队首到「最新的 I 帧」之间的所有帧（保留该 I 帧在队首）。
     *
     * - 队列里没有 I 帧时不做任何丢弃（返回 0），避免丢完却无法继续解码。
     * - 返回实际丢弃的帧数，调用方据此决定是否重置解码状态。
     */
    fun dropToLatestIFrame(): Int {
        lock.lock()
        try {
            var lastIFrame: AVFrame? = null
            for (frame in listData) {
                if (frame.isIFrame()) lastIFrame = frame
            }
            val target = lastIFrame ?: return 0

            var dropped = 0
            while (true) {
                val head = listData.peekFirst() ?: break
                if (head === target) break
                listData.pollFirst()
                head.frmData = null
                dropped++
            }
            return dropped
        } finally {
            lock.unlock()
        }
    }

    /** 清空队列，并释放所有帧的大数组引用 */
    fun removeAll() {
        lock.lock()
        try {
            while (true) {
                val f = listData.pollFirst() ?: break
                f.frmData = null
            }
        } finally {
            lock.unlock()
        }
    }

    /** 队首是否为 I 帧（队列空返回 false） */
    fun isFirstIFrame(): Boolean {
        lock.lock()
        try {
            return listData.peekFirst()?.isIFrame() == true
        } finally {
            lock.unlock()
        }
    }

    /** 查看队首帧（不移除）；队列空返回 null */
    fun getFirstFrame(): AVFrame? {
        lock.lock()
        try {
            return listData.peekFirst()
        } finally {
            lock.unlock()
        }
    }

    /**
     * 原子操作：若队首不是 I 帧则移除并返回；若队首是 I 帧或队列空则返回 null。
     *
     * 供解码丢帧循环使用，替代 `isFirstIFrame()` + `removeHead()` 两步操作，
     * 消除两步之间的竞态窗口（期间 addLast/removeAll 可能改变队首）。
     */
    fun removeHeadIfNotIFrame(): AVFrame? {
        lock.lock()
        try {
            val head = listData.peekFirst() ?: return null
            if (head.isIFrame()) return null
            return listData.pollFirst()
        } finally {
            lock.unlock()
        }
    }
}