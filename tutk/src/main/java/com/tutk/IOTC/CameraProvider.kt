package com.tutk.IOTC

import java.util.concurrent.ConcurrentHashMap

/**
 * @Author      : 佳可
 * @Email       : 18922251419@163.com
 * @Date        : on 2026-11-23 09:37.
 * @Description : Camera 提供者。按设备 UID 缓存并复用 Camera 实例，
 *                调用方只需传入设备 UID 与密码即可获取 Camera，
 *                无需再自行构建设备对象或处理连接细节。
 */
object CameraProvider {

    private val locks = ConcurrentHashMap<String, Any>()
    private val cameras = ConcurrentHashMap<String, Camera>()

    private fun lockFor(uid: String): Any {
        locks[uid]?.let { return it }
        val newLock = Any()
        return locks.putIfAbsent(uid, newLock) ?: newLock
    }

    /**
     * 获取 / 复用指定设备的 Camera。
     *
     * @param uid 设备 UID
     * @param password 设备密码
     * @param viewAccount 视图账号，默认 admin
     * @param newDevice 是否为新设备
     * @param isPcmAudioRecvSize800 是否使用 800 字节 PCM 音频接收，默认 true
     * @param reconnectTime 自动重连时间
     * @param autoStopRecordOnResolutionChange 录像时，如果视频尺寸发生了变化，是否自动结束录像
     *
     */
    fun getCamera(
        uid: String,
        password: String,
        viewAccount: String = "admin",
        newDevice: Boolean = false,
        isPcmAudioRecvSize800: Boolean = true,
        reconnectTime: Long = 0L,
        autoStopRecordOnResolutionChange: Boolean = true
    ): Camera {
        require(uid.isNotEmpty()) { "device uid must not be empty" }
        val lock = lockFor(uid)
        return synchronized(lock) {
            Liotc.d("CameraProvider", "getCamera uid=$uid")
            cameras[uid]?.also {
                // 密码可能被 resetPassword 改过，顺手同步
                if (password.isNotEmpty()) it.psw = password
            } ?: Camera(
                uid,
                password,
                viewAccount,
                newDevice,
                isPcmAudioRecvSize800
            ).apply {
                setReconnectTime(reconnectTime)
                setAutoStopRecordOnResolutionChange(autoStopRecordOnResolutionChange)
            }.also {
                Liotc.d("CameraProvider", "getCamera uid=$uid camera=$it")
                cameras[uid] = it
            }
        }
    }

    fun reconnectIfNeeded(
        uid: String,
        password: String,
        channel: Int = Camera.DEFAULT_AV_CHANNEL,
        account: String = "admin",
        delayTime: Long = 2000L,
        setTime: Boolean = true,
        force: Boolean = true
    ) {
        val cam = getCamera(uid, password)
        val lock = lockFor(uid)
        synchronized(lock) {
            if (!force && cam.isSessionConnected()) return
            cam.reconnect(channel, account, delayTime, setTime)
        }
    }

    /** 按 uid 整体释放：设备页退出、登出、切换账号时调用 */
    fun release(uid: String) {
        val lock = lockFor(uid)
        Liotc.d("CameraProvider", "release uid=$uid")
        synchronized(lock) {
            cameras.remove(uid)?.apply {
                disconnect()
                release()
            }
        }
    }

    fun releaseAll() {
        cameras.keys.toList().forEach { release(it) }
    }

    fun disconnect(uid: String?) {
        uid ?: return
        val lock = lockFor(uid)
        synchronized(lock) {
            cameras[uid]?.apply {
                disconnect()
            }
        }
    }

    fun disconnectAll() {
        cameras.keys.toList().forEach { disconnect(it) }
    }
}
