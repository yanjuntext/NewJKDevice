package com.tutk.IOTC.camera

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import com.tutk.IOTC.*
import kotlinx.coroutines.*
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.WeakReference

/**
 * @Author: wangyj
 * @CreateDate: 2021/11/20
 * @Description: 文件下载、上传、文件目录
 */

/** 设备端文件目录路径 */
enum class FileDirectory(val file: String) {
    RECORD_LOG("/mnt/config/record/log.txt"),
    WIFI_DEBUG("/mnt/config/wifi_debug.cgi"),
    WIFI("/tmp/wifi.txt"),
    STATUS("/mnt/config/get_status.cgi"),
    SERVER("/mnt/config/server_info.cgi"),
    PROFILE("/etc/profile"),
    RECORD_VIDEO_DIRECTORY("/tmp/mnt/sdcard/video/mp4_list.info"),
}

private const val REC_MAX_BUF_SIZE = 1024
private const val SEND_MAX_BUF_SIZE = 2048
private const val DOWNLOAD_WAIT_TIME = 15000
private const val SEND_WAIT_TIME = 30000

/** 连续超时次数上限，超过才 abort */
private const val MAX_CONSECUTIVE_TIMEOUT = 3

/** 发送队列积压阈值 */
private const val SEND_QUEUE_BACKLOG_THRESHOLD = 1024000

/** 进度回调粒度：每 1% 回调一次 */
private const val PROGRESS_STEP = 1

/** 发送文件状态 */
enum class SendFileStatus {
    RDSENDER_STATE_START,
    RDSENDER_STATE_STOP,
    RDSENDER_STATE_SENDING,
}

internal data class SendFileInfo(
    val status: SendFileStatus,
    val total: Int,
    val sendTotal: Int,
    val progress: Int
)

/**
 * 文件发送。
 *
 * 流程严格按旧代码：
 * 1. RDT_Create
 * 2. ★ RDT_Read 等设备发 FILE_NAME（0x1）
 * 3. 打开文件，算 fileSize
 * 4. 发 FILE_SIZE（0x2）
 * 5. RDT_Read 等设备发 FILE_START（0x4）
 * 6. 循环 fis.read → RDT_Write 发数据
 * 7. finally RDT_Destroy
 */
internal class SendFileJob(
    val avChannel: AVChannel?,
    @Volatile var isRunning: Boolean = false,
    var iavChannelStatus: IAVChannelListener?
) {
    private val TAG = "SendFileJob"

    private val SESSION_MODE_LAN = 2

    private var runJob: Job? = null
    private var scope: CoroutineScope? = null

    @Volatile
    private var mFis: InputStream? = null

    private var mContext: WeakReference<Context?>? = null

    private val mainHandler = Handler(Looper.getMainLooper())

    fun start(file: String?, context: Context?) {
        mContext = WeakReference(context)
        d("start(file=$file, context=${context != null})")
        startInternal(
            opener = { openFileStream(context, file) },
            sizeProvider = { obtainSizeForFile(context, file) }
        )
    }

    fun start(uri: Uri?, context: Context?) {
        mContext = WeakReference(context)
        d("start(uri=$uri, context=${context != null})")
        startInternal(
            opener = { openUriStream(context, uri) },
            sizeProvider = { obtainSizeForUri(context, uri) }
        )
    }

    private fun startInternal(
        opener: () -> InputStream?,
        sizeProvider: () -> Int
    ) {
        if (isRunning) {
            d("SendFileJob is Running,not rerun")
            return
        }
        val inputStream = opener()
        if (inputStream == null) {
            d("SendFileJob is error because inputStream is NULL")
            emitStatus(SendFileStatus.RDSENDER_STATE_STOP, 0, 0, 0)
            return
        }
        isRunning = true

        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        runJob = newScope.launch {
            val recBuf = ByteArray(REC_MAX_BUF_SIZE)
            val sendBuf = ByteArray(SEND_MAX_BUF_SIZE)
            val mRecvRDTCommand = ByteArray(28)
            val mSendRDTCommand = ByteArray(28)

            var fileSize = 0
            var nTotalSendNum = 0
            var rdtId = -1

            try {
                // ---- 等待连接 ----
                d("start: waiting connection, SID=${avChannel?.SID}, avIndex=${avChannel?.mAvIndex}")
                while (isRunning && isActive && !isConnected()) delay(100)
                if (!isRunning || !isActive) {
                    d("start: aborted before connected")
                    return@launch
                }
                d("start: connected, SID=${avChannel?.SID}, avIndex=${avChannel?.mAvIndex}")

                // ---- 1. RDT_Create ----
                rdtId = RDTAPIs.RDT_Create(avChannel?.SID ?: -1, SEND_WAIT_TIME, 3)
                d("RDT_Create rdtId=$rdtId")
                if (rdtId < 0) {
                    d("RDT_Create failed rdtId=$rdtId")
                    emitStatus(SendFileStatus.RDSENDER_STATE_STOP, 0, 0, 0)
                    return@launch
                }

                // ---- 2. ★ 先 RDT_Read 等设备发 FILE_NAME ----
                var nRead = RDTAPIs.RDT_Read(rdtId, recBuf, REC_MAX_BUF_SIZE, SEND_WAIT_TIME)
                d("recv FILE_NAME ret=$nRead")
                if (nRead <= 0) {
                    d("recv FILE_NAME failed ret=$nRead, abort")
                    return@launch
                }
                System.arraycopy(recBuf, 0, mRecvRDTCommand, 0, 28)
                val recvCmd = mRecvRDTCommand[0].toInt() and 0xFF
                d(
                    "recv cmd=0x${recvCmd.toHexString()} " +
                            "expect=0x${(RDCTRLDEFs.RDT_COMMAND_FILE_NAME.toInt() and 0xFF).toHexString()}"
                )
                if (mRecvRDTCommand[0] != RDCTRLDEFs.RDT_COMMAND_FILE_NAME) {
                    d("recv cmd mismatch, abort")
                    return@launch
                }

                // ---- 3. 打开文件，算 fileSize ----
                inputStream.use { fis ->
                    mFis = fis
                    fileSize = sizeProvider()
                    d("start: sizeProvider=$fileSize, fisClass=${fis.javaClass.simpleName}")
                    if (fileSize <= 0) {
                        fileSize = runCatching { fis.available() }.getOrDefault(0)
                        d("start: sizeProvider invalid, fallback available()=$fileSize")
                    }

                    // ---- 4. 发 FILE_SIZE ----
                    val bFileSize = fileSize.toString().toByteArray()
                    mSendRDTCommand[0] = RDCTRLDEFs.RDT_COMMAND_FILE_SIZE
                    val copyLen = minOf(bFileSize.size, mSendRDTCommand.size - 1)
                    System.arraycopy(bFileSize, 0, mSendRDTCommand, 1, copyLen)

                    nRead = RDTAPIs.RDT_Write(rdtId, mSendRDTCommand, 28)
                    d("send FILE_SIZE fileSize=$fileSize ret=$nRead")
                    if (nRead < 0) {
                        d("send FILE_SIZE failed ret=$nRead, abort")
                        return@use
                    }

                    // ---- 5. RDT_Read 等 FILE_START ----
                    nRead = RDTAPIs.RDT_Read(rdtId, recBuf, REC_MAX_BUF_SIZE, SEND_WAIT_TIME)
                    d("recv FILE_START ret=$nRead")
                    if (nRead <= 0) {
                        d("recv FILE_START failed ret=$nRead, abort")
                        return@use
                    }
                    System.arraycopy(recBuf, 0, mRecvRDTCommand, 0, 28)
                    val startCmd = mRecvRDTCommand[0].toInt() and 0xFF
                    d(
                        "recv cmd=0x${startCmd.toHexString()} " +
                                "expect=0x${(RDCTRLDEFs.RDT_COMMAND_FILE_START.toInt() and 0xFF).toHexString()}"
                    )
                    if (mRecvRDTCommand[0] != RDCTRLDEFs.RDT_COMMAND_FILE_START) {
                        d("recv cmd mismatch, abort")
                        return@use
                    }

                    emitStatus(SendFileStatus.RDSENDER_STATE_START, fileSize, 0, 0)

                    // ---- 6. 循环发数据 ----
                    val status = St_RDT_Status()
                    var lastEmittedProgress = 0
                    var loopCount = 0
                    do {
                        nRead = fis.read(sendBuf)
                        loopCount++
                        if (nRead < 0) {
                            d("read file EOF after $loopCount loops, totalSent=$nTotalSendNum")
                            break
                        }
                        if (nRead == 0) {
                            delay(10)
                            continue
                        }

                        nRead = RDTAPIs.RDT_Write(rdtId, sendBuf, nRead)
                        if (nRead < 0) {
                            d("RDT_Write data failed ret=$nRead, loop=$loopCount")
                            break
                        }

                        if (RDTAPIs.RDT_Status_Check(rdtId, status) == RDTAPIs.RDT_ER_NoERROR) {
                            nTotalSendNum += nRead
                            val progress = progressOf(nTotalSendNum, fileSize)
                            if (progress - lastEmittedProgress >= PROGRESS_STEP || progress >= 100) {
                                lastEmittedProgress = progress
                                emitStatus(
                                    SendFileStatus.RDSENDER_STATE_SENDING,
                                    fileSize,
                                    nTotalSendNum,
                                    progress
                                )
                            }
                            if (status.BufSizeInSendQueue > SEND_QUEUE_BACKLOG_THRESHOLD) {
                                delay(1000)
                            }
                        } else {
                            d("RDT_Status_Check failed, abort loop")
                            break
                        }
                    } while (isRunning && isActive)

                    d("send loop end: totalSent=$nTotalSendNum, fileSize=$fileSize")
                }
            } catch (e: CancellationException) {
                d("send cancelled")
                throw e
            } catch (e: Exception) {
                e("send file error=${e.message}")
            } finally {
                d("finally: rdtId=$rdtId, totalSent=$nTotalSendNum, fileSize=$fileSize")
                if (rdtId >= 0) {
                    runCatching {
//                        val abortResult = RDTAPIs.RDT_Abort(rdtId)
                        val destroyResult = RDTAPIs.RDT_Destroy(rdtId)
                        e("RDT_Destroy destroyResult=${destroyResult}")
                    }.onFailure {
                        e("RDT_Destroy failed rdtId=$rdtId err=${it.message}")
                    }
                    d("RDT_Destroy rdtId=$rdtId")
                }
                mFis = null
                isRunning = false
                emitStatus(
                    SendFileStatus.RDSENDER_STATE_STOP,
                    fileSize,
                    nTotalSendNum,
                    progressOf(nTotalSendNum, fileSize)
                )
            }
        }
    }

    // ---------------------------------------------------------------
    // 流打开
    // ---------------------------------------------------------------

    private fun openFileStream(context: Context?, file: String?): InputStream? {
        if (file.isNullOrEmpty()) return null
        return try {
            if (file.startsWith("/")) FileInputStream(file)
            else context?.assets?.open(file)
        } catch (e: Exception) {
            e("open file fail path=$file err=${e.message}")
            null
        }
    }

    private fun openUriStream(context: Context?, uri: Uri?): InputStream? {
        if (uri == null || context == null) return null
        return runCatching {
            context.contentResolver.openInputStream(uri)
        }.getOrElse {
            e("open uri fail uri=$uri err=${it.message}")
            null
        }
    }

    // ---------------------------------------------------------------
    // 大小查询（只查不读，不消耗流）
    // ---------------------------------------------------------------

    private fun obtainSizeForFile(context: Context?, file: String?): Int {
        if (file.isNullOrEmpty()) return 0
        return try {
            if (file.startsWith("/")) {
                FileInputStream(file).use { it.channel.size().toInt() }
            } else {
                val afd = context?.assets?.openFd(file) ?: return 0
                val len = afd.length
                afd.close()
                if (len > 0) len.toInt() else 0
            }
        } catch (e: Exception) {
            e("obtainSizeForFile fail file=$file err=${e.message}")
            0
        }
    }

    private fun obtainSizeForUri(context: Context?, uri: Uri?): Int {
        if (context == null || uri == null) return 0
        return try {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                val len = afd.length
                if (len > 0) len.toInt() else 0
            } ?: 0
        } catch (e: Exception) {
            e("obtainSizeForUri fail uri=$uri err=${e.message}")
            0
        }
    }

    fun stop() {
        isRunning = false
        scope?.cancel()
        scope = null
        runJob = null
        d("send stop---------")
    }

    private fun isConnected(): Boolean {
        val ch = avChannel ?: return false
        return ch.SID >= 0 && ch.mAvIndex >= 0 && ch.SID != IOTC_CONNECT_ING
    }

    private fun emitStatus(status: SendFileStatus, total: Int, sent: Int, progress: Int) {
        mainHandler.post {
            iavChannelStatus?.onAVChannelSendFileStatus(status, total, sent, progress)
        }
    }

    private fun progressOf(sent: Int, total: Int): Int =
        if (total > 0) ((sent.toLong() * 100) / total).toInt().coerceIn(0, 100) else 0

    private fun d(msg: String) = Liotc.d(TAG, "$msg   uid[${avChannel?.uid}]")
    private fun i(msg: String) = Liotc.i(TAG, "$msg   uid[${avChannel?.uid}]")
    private fun e(msg: String) = Liotc.e(TAG, "$msg   uid[${avChannel?.uid}]")
}

/** 文件下载状态 */
enum class DownLoadFileStatus {
    DOWNLOAD_STATE_START,
    DOWNLOAD_STATE_CLOSED,
    DOWNLOAD_STATE_SENDING,
    DOWNLOAD_STATE_CANCEL,
    DOWNLOAD_STATE_FINISH,
    DOWNLOAD_STATE_HAD_DOWNLOAD,
    DOWNLOAD_STATE_ERROR
}

internal data class DownLoadInfo(
    val status: DownLoadFileStatus,
    val total: Long,
    val downloadTotal: Long,
    val progress: Int,
    val dstFilePath: String? = null,
    val dstUri: Uri? = null
)

/**
 * 文件下载。
 *
 * 流程严格按旧代码：
 * 1. RDT_Create
 * 2. 发 FILE_NAME（0x1）
 * 3. RDT_Read 等设备回 FILE_SIZE（0x2）
 * 4. 发 FILE_START（0x4）
 * 5. 循环 RDT_Read 收数据 → 写文件
 * 6. 发 FILE_STOP（0x5）
 * 7. finally RDT_Destroy
 */
internal class DownFileJob(
    val avChannel: AVChannel?,
    @Volatile var isRunning: Boolean = false,
    var iavChannelStatus: IAVChannelListener?
) {
    private val TAG = "DownFileJob"

    private var runJob: Job? = null
    private var scope: CoroutineScope? = null

    private var srcFile: String? = null
    private var dstFile: String? = null
    private var dstUri: Uri? = null

    private var mContext: WeakReference<Context>? = null

    private val STRUCT_SIZE = 128
    private val RECVBUF_SIZE = 1024

    private val mainHandler = Handler(Looper.getMainLooper())

    fun start(srcFile: String?, dstFile: String?) {
        if (isRunning) {
            d("is Running,not rerun")
            emitStatus(
                DownLoadFileStatus.DOWNLOAD_STATE_HAD_DOWNLOAD, 0, 0, 0,
                dstFile = dstFile, dstUri = null
            )
            return
        }
        if (srcFile.isNullOrEmpty() || dstFile.isNullOrEmpty()) {
            d("srcFile is NULL or dstFile is NULL srcFile=[$srcFile],dstFile=[$dstFile]")
            emitStatus(
                DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0,
                dstFile = dstFile, dstUri = null
            )
            return
        }
        this.dstFile = dstFile
        this.srcFile = srcFile
        this.dstUri = null
        d("start(srcFile=$srcFile, dstFile=$dstFile)")
        startInternal(srcFile, dstFile, null) { FileOutputStream(dstFile) }
    }

    fun start(context: Context?, srcFile: String?, dstUri: Uri?) {
        if (isRunning) {
            d("is Running,not rerun")
            emitStatus(
                DownLoadFileStatus.DOWNLOAD_STATE_HAD_DOWNLOAD, 0, 0, 0,
                dstFile = null, dstUri = dstUri
            )
            return
        }
        if (srcFile.isNullOrEmpty() || dstUri == null || context == null) {
            d("srcFile is NULL or dstUri is NULL srcFile=[$srcFile],dstUri=[$dstUri]")
            emitStatus(
                DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0,
                dstFile = null, dstUri = dstUri
            )
            return
        }
        this.dstUri = dstUri
        this.srcFile = srcFile
        this.dstFile = null
        mContext = WeakReference(context)
        d("start(context, srcFile=$srcFile, dstUri=$dstUri)")
        startInternal(srcFile, null, dstUri) {
            context.contentResolver.openOutputStream(dstUri)
        }
    }

    private fun startInternal(
        srcFile: String,
        dstFile: String?,
        dstUri: Uri?,
        outputFactory: () -> OutputStream?
    ) {
        isRunning = true
        val newScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scope = newScope
        runJob = newScope.launch {
            val recvBuf = ByteArray(RECVBUF_SIZE)
            val recvRDTCommand = ByteArray(STRUCT_SIZE)
            val sendRDTCommand = ByteArray(STRUCT_SIZE)

            var rdtId = -1
            var total = 0L
            var readTotal = 0L
            var errorEmitted = false

            try {
                d("start: waiting connection, SID=${avChannel?.SID}, avIndex=${avChannel?.mAvIndex}")
                while (isRunning && isActive && !isConnected()) delay(100)
                if (!isRunning || !isActive) {
                    d("start: aborted before connected")
                    return@launch
                }
                d("start: connected, SID=${avChannel?.SID}, avIndex=${avChannel?.mAvIndex}")

                val sid = avChannel?.SID ?: -1
                if (sid < 0) {
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0, dstFile, dstUri)
                    errorEmitted = true
                    return@launch
                }

                rdtId = RDTAPIs.RDT_Create(sid, DOWNLOAD_WAIT_TIME, 3)
                d("RDT_Create rdtId=$rdtId srcFile=$srcFile")
                if (rdtId < 0) {
                    if(rdtId == RDTAPIs.RDT_ER_CHANNEL_OCCUPIED){
                        val rdtCreateExitResult = RDTAPIs.RDT_Create_Exit(sid,3)
                        d("RDT_Create_Exit rdtCreateExitResult=$rdtCreateExitResult")
                    }
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0, dstFile, dstUri)
                    errorEmitted = true
                    return@launch
                }

                // ---- 2. 发 FILE_NAME ----
                val srcFileArray = srcFile.toByteArray()
                sendRDTCommand[0] = RDCTRLDEFs.RDT_COMMAND_FILE_NAME
                val copyLen = minOf(srcFileArray.size, STRUCT_SIZE - 1)
                System.arraycopy(srcFileArray, 0, sendRDTCommand, 1, copyLen)
                var ret = RDTAPIs.RDT_Write(rdtId, sendRDTCommand, STRUCT_SIZE)
                d("send FILE_NAME srcFile=$srcFile ret=$ret")
                if (ret < 0 || !isRunning || !isActive) {
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0, dstFile, dstUri)
                    errorEmitted = true
                    return@launch
                }

                // ---- 3. 读 FILE_SIZE ----
                ret = RDTAPIs.RDT_Read(rdtId, recvBuf, RECVBUF_SIZE, DOWNLOAD_WAIT_TIME)
                d("recv FILE_SIZE ret=$ret")
                if (ret < 0 || !isRunning || !isActive) {
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0, dstFile, dstUri)
                    errorEmitted = true
                    return@launch
                }
                System.arraycopy(recvBuf, 0, recvRDTCommand, 0, STRUCT_SIZE)
                if (recvRDTCommand[0] != RDCTRLDEFs.RDT_COMMAND_FILE_SIZE) {
                    d("recv cmd mismatch, abort")
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0, dstFile, dstUri)
                    errorEmitted = true
                    return@launch
                }

                total = parseFileSize(recvRDTCommand)
                d("parseFileSize total=$total")
                if (total <= 0) {
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_ERROR, 0, 0, 0, dstFile, dstUri)
                    errorEmitted = true
                    return@launch
                }

                // ---- 4. 发 FILE_START ----
                val startArray = RDCTRLDEFs.parseContent(
                    RDCTRLDEFs.RDT_COMMAND_FILE_START,
                    "Start".toByteArray()
                )
                ret = RDTAPIs.RDT_Write(rdtId, startArray, STRUCT_SIZE)
                d("send FILE_START ret=$ret")
                if (ret < 0 || !isRunning || !isActive) {
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_ERROR, total, 0, 0, dstFile, dstUri)
                    errorEmitted = true
                    return@launch
                }

                if (RDTAPIs.RDT_Status_Check(rdtId, St_RDT_Status()) < 0 ||
                    !isRunning || !isActive
                ) {
                    d("RDT_Status_Check failed, abort")
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_ERROR, total, 0, 0, dstFile, dstUri)
                    errorEmitted = true
                    return@launch
                }

                // ---- 5. 循环收数据写文件 ----
                val out = outputFactory()
                if (out == null) {
                    d("outputFactory null, abort")
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_ERROR, total, 0, 0, dstFile, dstUri)
                    errorEmitted = true
                    return@launch
                }
                out.use { fos ->
                    emitStatus(DownLoadFileStatus.DOWNLOAD_STATE_START, total, 0, 0, dstFile, dstUri)
                    var lastEmittedProgress = 0
                    var consecutiveTimeout = 0
                    while (isRunning && isActive && readTotal < total) {
                        val want = minOf(total - readTotal, RECVBUF_SIZE.toLong()).toInt()
                        ret = RDTAPIs.RDT_Read(rdtId, recvBuf, want, DOWNLOAD_WAIT_TIME)

                        if (ret == RDTAPIs.RDT_ER_TIMEOUT) {
                            consecutiveTimeout++
                            if (consecutiveTimeout >= MAX_CONSECUTIVE_TIMEOUT) {
                                d("RDT_Read timeout x$consecutiveTimeout, abort")
                                break
                            }
                            continue
                        }
                        if (ret < 0) {
                            d("RDT_Read failed ret=$ret, abort")
                            break
                        }
                        consecutiveTimeout = 0
                        readTotal += ret
                        fos.write(recvBuf, 0, ret)

                        val progress = progressOf(readTotal, total)
                        if (progress - lastEmittedProgress >= PROGRESS_STEP || progress >= 100) {
                            lastEmittedProgress = progress
                            emitStatus(
                                DownLoadFileStatus.DOWNLOAD_STATE_SENDING,
                                total, readTotal, progress,
                                dstFile, dstUri
                            )
                        }
                    }

                    // ---- 6. 发 FILE_STOP ----
                    val stopArray = RDCTRLDEFs.parseContent(
                        RDCTRLDEFs.RDT_COMMAND_FILE_STOP,
                        "Stop".toByteArray()
                    )
                    d("send FILE_STOP")
                    runCatching { RDTAPIs.RDT_Write(rdtId, stopArray, STRUCT_SIZE) }
                }

                // ---- 7. 最终状态 ----
                if (isActive) {
                    if (isRunning && readTotal >= total) {
                        emitStatus(
                            DownLoadFileStatus.DOWNLOAD_STATE_FINISH,
                            total, readTotal, 100, dstFile, dstUri
                        )
                    } else if (!isRunning) {
                        emitStatus(
                            DownLoadFileStatus.DOWNLOAD_STATE_CANCEL,
                            total, readTotal, progressOf(readTotal, total), dstFile, dstUri
                        )
                    } else {
                        emitStatus(
                            DownLoadFileStatus.DOWNLOAD_STATE_ERROR,
                            total, readTotal, progressOf(readTotal, total), dstFile, dstUri
                        )
                        errorEmitted = true
                    }
                }
            } catch (e: CancellationException) {
                d("down cancelled")
                throw e
            } catch (e: Exception) {
                e("down file error=${e.message}")
                if (!errorEmitted) {
                    emitStatus(
                        DownLoadFileStatus.DOWNLOAD_STATE_ERROR,
                        total, readTotal, progressOf(readTotal, total), dstFile, dstUri
                    )
                    errorEmitted = true
                }
            } finally {
                d("finally: rdtId=$rdtId, readTotal=$readTotal, total=$total")
                if (rdtId >= 0) {
//                    delay(100)
                    runCatching {
                        val abortResult = RDTAPIs.RDT_Abort(rdtId)
                        val destroyResult = RDTAPIs.RDT_Destroy(rdtId)
                        e("RDT_Destroy destroyResult=${destroyResult} abortResult=$abortResult")
//                        e("RDT_Destroy destroyResult=${destroyResult}")
                    }.onFailure {
                        e("RDT_Destroy failed rdtId=$rdtId err=${it.message}")
                    }
                    d("RDT_Destroy rdtId=$rdtId")
                }
                this@DownFileJob.srcFile = null
                this@DownFileJob.dstFile = null
                this@DownFileJob.dstUri = null
                isRunning = false
                if (isActive) {
                    emitStatus(
                        DownLoadFileStatus.DOWNLOAD_STATE_CLOSED,
                        total, readTotal, progressOf(readTotal, total), dstFile, dstUri
                    )
                }
            }
        }
    }

    private fun parseFileSize(cmd: ByteArray): Long {
        val sizeArray = ByteArray(8)
        System.arraycopy(cmd, 1, sizeArray, 0, 8)
        val str = sizeArray.getUtfString()
        return str.toLongOrNull() ?: 0L
    }

    fun stop() {
        isRunning = false
        scope?.cancel()
        scope = null
        runJob = null
        d("down stop---------")
    }

    private fun isConnected(): Boolean {
        val ch = avChannel ?: return false
        return ch.SID >= 0 && ch.mAvIndex >= 0 && ch.SID != IOTC_CONNECT_ING
    }

    private fun emitStatus(
        status: DownLoadFileStatus,
        total: Long,
        downloadTotal: Long,
        progress: Int,
        dstFile: String?,
        dstUri: Uri?
    ) {
        mainHandler.post {
            iavChannelStatus?.onAVChanneldownloadFileStatus(
                status,
                total.toInt(),
                downloadTotal.toInt(),
                progress,
                dstFile,
                dstUri
            )
        }
    }

    private fun progressOf(done: Long, total: Long): Int =
        if (total > 0) ((done * 100) / total).toInt().coerceIn(0, 100) else 0

    private fun d(msg: String) = Liotc.d(TAG, "$msg   uid[${avChannel?.uid}]")
    private fun i(msg: String) = Liotc.i(TAG, "$msg   uid[${avChannel?.uid}]")
    private fun e(msg: String) = Liotc.e(TAG, "$msg   uid[${avChannel?.uid}]")
}

// ---------------------------------------------------------------------------
// 字节数组工具
// ---------------------------------------------------------------------------

fun ByteArray.getUtfString(emptyIfNoTerminator: Boolean = false): String {
    var size = -1
    for (i in indices) {
        if (this[i].toInt() == 0) {
            size = i
            break
        }
    }
    if (size < 0) {
        return if (emptyIfNoTerminator) {
            ""
        } else {
            try {
                String(this, Charsets.UTF_8).nonValidXMLCharacters()
            } catch (e: Exception) {
                e.printStackTrace()
                ""
            }
        }
    }
    if (size == 0) return ""
    return try {
        String(this, 0, size, Charsets.UTF_8).nonValidXMLCharacters()
    } catch (e: Exception) {
        e.printStackTrace()
        ""
    }
}

@Deprecated(
    message = "Use getUtfString(emptyIfNoTerminator = true)",
    replaceWith = ReplaceWith("getUtfString(true)")
)
fun ByteArray.getUtfString2(): String = getUtfString(emptyIfNoTerminator = true)

@Deprecated(
    message = "Use getUtfString()",
    replaceWith = ReplaceWith("getUtfString()")
)
fun ByteArray.getString(): String = getUtfString()

fun String?.nonValidXMLCharacters(): String {
    if (this.isNullOrEmpty()) return ""
    val sb = StringBuilder(length)
    this.forEach { c ->
        val code = c.code
        if (code == 0x9 || code == 0xA || code == 0xD ||
            code in 0x20..0xD7FF ||
            code in 0xE000..0xFFFD
        ) {
            sb.append(c)
        }
    }
    return sb.toString()
}