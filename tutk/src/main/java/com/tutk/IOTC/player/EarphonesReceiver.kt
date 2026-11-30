package com.tutk.IOTC.player

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import com.tutk.IOTC.Liotc
import com.tutk.IOTC.status.VoiceType

/** 耳机状态监听 */
class EarphonesReceiver(
    private val audioManager: AudioManager,
    var voiceType: VoiceType
) : BroadcastReceiver() {

    private val TAG = this::class.java.simpleName
    @Volatile private var isBluetoothEarPhone = false

    /**
     * Android 6.0+ 音频设备增删回调,由调用方通过
     * [AudioManager.registerAudioDeviceCallback] 注册。
     *
     * 相比蓝牙 ACL/连接广播,它在设备真正进入音频系统后才回调,
     * 能可靠覆盖"关闭蓝牙再打开自动重连"时 ACL 广播过早被跳过的场景,
     * 同时也能统一处理有线耳机/蓝牙的插拔。
     */
    val audioDeviceCallback: AudioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            Liotc.d(TAG, "audioDevices added=${addedDevices?.map { it.type }}")
            if (addedDevices?.any { it.type.isOutputAudioType() } == true) {
                reEvaluateRoute(ignoreBluetooth = false)
            }
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            Liotc.d(TAG, "audioDevices removed=${removedDevices?.map { it.type }}")
            if (removedDevices?.any { it.type.isOutputAudioType() } == true) {
                reEvaluateRoute(ignoreBluetooth = false)
            }
        }
    }

    private fun Int.isOutputAudioType(): Boolean = when (this) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_WIRED_HEADSET,
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> true
        else -> false
    }

    fun getIntentFilter(): IntentFilter = IntentFilter().apply {
        addAction(AudioManager.ACTION_HEADSET_PLUG)
        addAction(BluetoothDevice.ACTION_ACL_CONNECTED)
        addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
        // < Android 12 必须靠 SCO 状态广播确认路由真正建立
        addAction(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED)
        // 自动重连时 ACL 广播可能早于 A2DP/HFP 就绪,补 profile 级广播以保证可靠切回蓝牙
        addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED)
        addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED)
    }

    override fun onReceive(context: Context?, intent: Intent?) {
        Liotc.d(TAG, "onReceive action=${intent?.action}")
        when (intent?.action) {
            AudioManager.ACTION_HEADSET_PLUG -> {
                // 【修正】拔出有线时不能直接 useSpeaker()，要按优先级重新评估（可能还有蓝牙）
                if (hasWired()) {
                    useWiredEarPhone()
                } else {
                    reEvaluateRoute(ignoreBluetooth = false)
                }
            }

            BluetoothDevice.ACTION_ACL_CONNECTED -> {
                // ACL 建立不代表有音频输出能力，先确认设备表
                if (hasBluetoothAudio()) openBluetoothEarPhone()
            }

            BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                // 蓝牙断开后按优先级重新评估：可能还有有线耳机
                reEvaluateRoute(ignoreBluetooth = false)
            }

            BluetoothAdapter.ACTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, 0)
                Liotc.d(TAG, "state=$state isBluetoothEarPhone=$isBluetoothEarPhone")
                when (state) {
                    // 【修正】TURNING_OFF 就立即回退，避免蓝牙关闭瞬间路由悬空
                    BluetoothAdapter.STATE_TURNING_OFF,
                    BluetoothAdapter.STATE_OFF -> {
                        if (isBluetoothEarPhone) {
                            reEvaluateRoute(ignoreBluetooth = true)
                        }
                    }
                }
            }

            BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED,
            BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED -> {
                val state = intent.getIntExtra(
                    BluetoothProfile.EXTRA_STATE,
                    BluetoothProfile.STATE_DISCONNECTED
                )
                Liotc.d(TAG, "profile connection state=$state voiceType=$voiceType")
                when (state) {
                    BluetoothProfile.STATE_CONNECTED -> {
                        // 关闭蓝牙再打开自动重连时,ACL 广播早于设备就绪被跳过;
                        // profile 广播在 A2DP/HFP 真正连接后才到,这里直接切回蓝牙即可覆盖该场景
                        openBluetoothEarPhone()
                    }

                    BluetoothProfile.STATE_DISCONNECTED -> {
                        reEvaluateRoute(ignoreBluetooth = false)
                    }
                }
            }

            AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED -> {
                val state = intent.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -1)
                Liotc.d(TAG, "SCO state=$state")
                when (state) {
                    AudioManager.SCO_AUDIO_STATE_CONNECTED -> {
                        isBluetoothEarPhone = true
                        audioManager.isBluetoothScoOn = true
                        audioManager.isSpeakerphoneOn = false
                    }
                    AudioManager.SCO_AUDIO_STATE_DISCONNECTED -> {
                        if (!hasBluetoothAudio()) {
                            reEvaluateRoute(ignoreBluetooth = false)
                        }
                    }
                }
            }
        }
    }

    /**
     * 按 蓝牙 > 有线 > 扬声器 优先级重新选择路由
     * @param ignoreBluetooth true 表示蓝牙正在关闭/已关闭，跳过蓝牙判断（设备表可能有残留）
     */
    private fun reEvaluateRoute(ignoreBluetooth: Boolean) {
        when {
            !ignoreBluetooth && hasBluetoothAudio() -> openBluetoothEarPhone()
            hasWired() -> useWiredEarPhone()
            else -> useSpeaker()
        }
    }

    private fun hasBluetoothAudio(): Boolean {
        // 【修正】蓝牙适配器不可用时直接认为没有蓝牙音频设备，避免残留设备表误判
        val adapter = BluetoothAdapter.getDefaultAdapter()
        if (adapter == null || !adapter.isEnabled) return false
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                        it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
            }
        }
        return audioManager.isBluetoothA2dpOn
    }

    private fun hasWired(): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any {
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES
            }
        }
        return audioManager.isWiredHeadsetOn
    }

    private fun useSpeaker() {
        Liotc.d(TAG, "useSpeaker")
        isBluetoothEarPhone = false
        stopBluetoothRoute()
        if (voiceType == VoiceType.ONE_WAY_VOICE) {
            audioManager.mode = AudioManager.MODE_NORMAL
        }
        // 【修正】Android 12+ 主动指定扬声器，避免 clearCommunicationDevice 后路由悬空
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                val speaker = audioManager.getAvailableCommunicationDevices()
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                speaker?.let { audioManager.setCommunicationDevice(it) }
            }.onFailure { Liotc.d(TAG, "setSpeaker fail: ${it.message}") }
        }
        audioManager.isSpeakerphoneOn = true
    }

    private fun useWiredEarPhone() {
        Liotc.d(TAG, "useWiredEarPhone voiceType=$voiceType")
        isBluetoothEarPhone = false
        stopBluetoothRoute()

        // 【修正】双向语音显式进通信模式；单向监听走媒体模式
        audioManager.mode = if (voiceType == VoiceType.ONE_WAY_VOICE) {
            AudioManager.MODE_NORMAL
        } else {
            AudioManager.MODE_IN_COMMUNICATION
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                // 【修正】只有带麦的 WIRED_HEADSET 才是合法通信设备；
                // WIRED_HEADPHONES（不带麦）传给 setCommunicationDevice 会报 invalid device type
                val wiredHeadset = audioManager.getAvailableCommunicationDevices()
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET }
                if (wiredHeadset != null) {
                    audioManager.setCommunicationDevice(wiredHeadset)
                } else {
                    // 不带麦的耳机：清空通信设备，靠 isSpeakerphoneOn=false 让媒体路由到有线
                    audioManager.clearCommunicationDevice()
                }
            }.onFailure { Liotc.d(TAG, "setWired fail: ${it.message}") }
        }
        audioManager.isSpeakerphoneOn = false
    }

    private fun openBluetoothEarPhone() {
        Liotc.d(TAG, "openBluetoothEarPhone voiceType=$voiceType")
        isBluetoothEarPhone = true
        if (voiceType == VoiceType.ONE_WAY_VOICE) {
            // 【保留 A2DP】单向监听：走 A2DP 媒体输出，不进通信模式，系统自动选 A2DP
            // 不调 setCommunicationDevice（A2DP 不是通信设备），也不 startBluetoothSco
            audioManager.mode = AudioManager.MODE_NORMAL
            audioManager.isSpeakerphoneOn = false
            Liotc.d(TAG, "openBluetoothEarPhone -> A2DP media route")
        } else {
            // 双向语音：走 SCO 通信通道
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            audioManager.isSpeakerphoneOn = false
            startBluetoothRoute()
        }
    }

    private fun startBluetoothRoute() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // 【修正】通信场景只认 SCO；A2DP 会被 setCommunicationDevice 拒绝（invalid device type: 8）
                val scoDevice = audioManager.getAvailableCommunicationDevices()
                    .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                    ?: audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                        .firstOrNull { it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO }
                if (scoDevice != null) {
                    audioManager.setCommunicationDevice(scoDevice)
                } else {
                    // SCO 尚未出现（刚连接时可能延迟），走传统 SCO 流程，
                    // 等 ACTION_SCO_AUDIO_STATE_UPDATED 的 CONNECTED 再置 isBluetoothScoOn
                    audioManager.startBluetoothSco()
                }
            } else {
                audioManager.startBluetoothSco()
            }
        }.onFailure { Liotc.d(TAG, "startBluetoothRoute fail: ${it.message}") }
    }

    private fun stopBluetoothRoute() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                audioManager.stopBluetoothSco()
                audioManager.isBluetoothScoOn = false
            }
        }.onFailure { Liotc.d(TAG, "stopBluetoothRoute fail: ${it.message}") }
    }
}