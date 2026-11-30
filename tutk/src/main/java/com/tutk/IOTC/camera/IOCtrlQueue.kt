package com.tutk.IOTC.camera

/**
 * @Author: wangyj
 * @CreateDate: 2021/9/8
 * @Description: IO 控制命令队列
 */
const val AVIOCTRL_MAX_SEND_SIZE = 30
const val AVIOCTRL_FAST_MAX_SEND_SIZE = 10

/**
 * 普通/快速 IO 控制命令队列。
 *
 * 设计要点：
 * 1. [listData] 私有，外部无法绕过锁直接操作底层容器。
 * 2. 使用 [ArrayDeque]，`removeFirstOrNull()` 为 O(1)，替代原 `mutableList.remove(value)` 的 O(n)。
 * 3. 提供原子 [poll]（有则取，无则 null），调用方不再需要"先 getQueueSize()>0 再 Dequeue()"，
 *    消除复合操作竞态。
 * 4. [isAutoRemoveBuf] 满时丢最旧（`removeFirst`），而不是 `clear()` 全清，
 *    避免多生产者并发时互相误伤刚入队的元素。
 * 5. [Enqueue] 两个重载都遵守上限保护（原版 `Enqueue(avIndex, ...)` 遗漏）。
 * 6. 私有 [lock] 作为锁对象，避免 `@Synchronized` 锁 this 被外部 `synchronized(queue)` 干扰。
 */
class IOCtrlQueue {
    var queueType = IOCtrlQueueType.COMMON_IO_CMD_QUENE
        private set

    var isAutoRemoveBuf = false

    private val lock = Any()
    private val listData = ArrayDeque<IOCtrlSet>()

    constructor(type: IOCtrlQueueType) {
        queueType = type
    }

    fun getQueueSize(): Int = synchronized(lock) { listData.size }

    fun isEmpty(): Boolean = synchronized(lock) { listData.isEmpty() }

    /** 普通入队（带上限保护） */
    fun Enqueue(type: Int, data: ByteArray?) {
        enqueueInternal(IOCtrlSet(type, data))
    }

    /** 重载：同样遵守 [isAutoRemoveBuf] 上限，避免无界增长（原版遗漏） */
    fun Enqueue(avIndex: Int, type: Int, data: ByteArray?) {
        enqueueInternal(IOCtrlSet(type, data))
    }

    private fun enqueueInternal(item: IOCtrlSet) {
        synchronized(lock) {
            if (isAutoRemoveBuf && listData.size >= AVIOCTRL_MAX_SEND_SIZE) {
                // 丢最旧，而不是 clear() 全清，避免误伤消费者/其他生产者刚入队的元素
                listData.removeFirst()
            }
            listData.add(item)
        }
    }

    /**
     * 原子"有则取，无则 null"。
     * 替代调用方"先 getQueueSize()>0 再 Dequeue()"的复合操作，消除竞态窗口。
     */
    fun poll(): IOCtrlSet? = synchronized(lock) { listData.removeFirstOrNull() }

    /** 保留旧 API，内部转调 [poll] */
    fun Dequeue(): IOCtrlSet? = poll()

    fun removeAll() {
        synchronized(lock) { listData.clear() }
    }

    class IOCtrlSet(var IOCtrlType: Int, var IOCtrlBuf: ByteArray?)
}

enum class IOCtrlQueueType {
    COMMON_IO_CMD_QUENE, FAST_MOVE_CMD_QUENE
}

/**
 * 发送 JSON 数据队列。
 *
 * 与 [IOCtrlQueue] 同构：
 * - 私有锁 + 私有 [ArrayDeque]
 * - 原子 [poll]
 * - 满时丢最旧
 * - 保留旧 API
 */
class IOCtrlJsonQueue {

    var isAutoRemoveBuf = false

    private val lock = Any()
    private val listData = ArrayDeque<IOCTrlJsonSet>()

    fun getQueueSize(): Int = synchronized(lock) { listData.size }

    fun isEmpty(): Boolean = synchronized(lock) { listData.isEmpty() }

    fun Enqueue(request: String, response: Array<String>, timeOut: Int) {
        synchronized(lock) {
            if (isAutoRemoveBuf && listData.size >= AVIOCTRL_MAX_SEND_SIZE) {
                listData.removeFirst()
            }
            listData.add(IOCTrlJsonSet(request, response, timeOut))
        }
    }

    /** 原子"有则取，无则 null" */
    fun poll(): IOCTrlJsonSet? = synchronized(lock) { listData.removeFirstOrNull() }

    /** 保留旧 API，内部转调 [poll] */
    fun Dequeue(): IOCTrlJsonSet? = poll()

    fun removeAll() {
        synchronized(lock) { listData.clear() }
    }

    class IOCTrlJsonSet(
        var requestJson: String,
        var responseJson: Array<String>,
        var timeOut: Int
    )
}