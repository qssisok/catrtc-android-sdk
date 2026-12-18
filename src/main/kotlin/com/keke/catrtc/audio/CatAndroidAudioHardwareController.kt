// CatAndroidAudioHardwareController.kt
// 绑定 Android 系统 AudioManager / BatteryManager / AcousticEchoCanceler：
// 1. 实时监听 USB 外置声卡、蓝牙 A2DP/SCO、有线耳机插拔事件；
// 2. 严格执行麦下听众 / 麦上闭麦保持 MODE_NORMAL + A2DP 高清立体声、开麦才按需切 SCO；
// 3. 按云控下发策略开关系统硬件 DSP AcousticEchoCanceler。

package com.keke.catrtc.audio

import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.audiofx.AcousticEchoCanceler
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.keke.catrtc.CatAudioProfile
import com.keke.catrtc.CatDevice3APolicy
import com.keke.catrtc.CatRole

class CatAndroidAudioHardwareController(
    context: Context?,
    private val onUsbSoundCardAutoProfile: ((CatAudioProfile) -> Unit)? = null
) {
    private val appContext: Context? = context?.applicationContext
    private val audioManager: AudioManager? = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val batteryManager: BatteryManager? = appContext?.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager

    private var hwEchoCanceler: AcousticEchoCanceler? = null
    private var deviceCallback: AudioDeviceCallback? = null
    private var role: CatRole = CatRole.AUDIENCE
    private var micMuted: Boolean = true
    private var preferSpeakerphone: Boolean = true
    private var bluetoothScoStarted: Boolean = false

    var hasUsbSoundCard: Boolean = false
        private set
    var hasBluetoothHeadset: Boolean = false
        private set
    var hasWiredHeadset: Boolean = false
        private set

    val isExternalHeadsetConnected: Boolean
        get() = hasUsbSoundCard || hasBluetoothHeadset || hasWiredHeadset

    fun startObserving() {
        val am = audioManager ?: return
        refreshConnectedDevices(am)
        if (deviceCallback != null) return

        val cb = object : AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
                refreshConnectedDevices(am)
                applyRoutingPolicy()
            }

            override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
                refreshConnectedDevices(am)
                applyRoutingPolicy()
            }
        }
        deviceCallback = cb
        am.registerAudioDeviceCallback(cb, Handler(Looper.getMainLooper()))
    }

    fun stopObserving() {
        val am = audioManager
        deviceCallback?.let { am?.unregisterAudioDeviceCallback(it) }
        deviceCallback = null
        releaseHardwareAec()
        if (bluetoothScoStarted) {
            @Suppress("DEPRECATION")
            am?.stopBluetoothSco()
            am?.isBluetoothScoOn = false
            bluetoothScoStarted = false
        }
        am?.mode = AudioManager.MODE_NORMAL
    }

    fun updateRoleAndMicState(newRole: CatRole, isMicMuted: Boolean) {
        this.role = newRole
        this.micMuted = isMicMuted
        applyRoutingPolicy()
    }

    fun setSpeakerphoneEnabled(isSpeaker: Boolean) {
        this.preferSpeakerphone = isSpeaker
        val am = audioManager ?: return
        if (!isExternalHeadsetConnected) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val targetType = if (isSpeaker) AudioDeviceInfo.TYPE_BUILTIN_SPEAKER else AudioDeviceInfo.TYPE_BUILTIN_EARPIECE
                val target = am.availableCommunicationDevices.firstOrNull { it.type == targetType }
                if (target != null) {
                    am.setCommunicationDevice(target)
                }
            } else {
                @Suppress("DEPRECATION")
                am.isSpeakerphoneOn = isSpeaker
            }
        }
    }

    fun bindHardwareAecSession(audioSessionId: Int, profile: CatAudioProfile, policy: CatDevice3APolicy): Effective3ARuntimePlan {
        val plan = Cat3APolicyController.resolveRuntimePlan(
            profile = profile,
            cloudPolicy = policy,
            isExternalHeadsetConnected = isExternalHeadsetConnected,
            batteryPercent = readBatteryPercent(),
            lastFrameDspCostMs = 0.0
        )
        releaseHardwareAec()
        if (audioSessionId > 0 && AcousticEchoCanceler.isAvailable()) {
            try {
                hwEchoCanceler = AcousticEchoCanceler.create(audioSessionId)?.apply {
                    enabled = (plan.aecBackend == EffectiveAecBackend.SYSTEM_HARDWARE_DSP)
                }
            } catch (_: Throwable) {
                hwEchoCanceler = null
            }
        }
        return plan
    }

    fun readBatteryPercent(): Int {
        return batteryManager?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: 100
    }

    private fun applyRoutingPolicy() {
        val am = audioManager ?: return
        val decision = CatBluetoothAudioPolicy.evaluate(
            role = role,
            isMicMuted = micMuted,
            hasBluetoothHeadset = hasBluetoothHeadset,
            hasUsbSoundCard = hasUsbSoundCard
        )

        decision.autoOverrideProfile?.let { onUsbSoundCardAutoProfile?.invoke(it) }

        when (decision.audioMode) {
            CatAndroidAudioMode.NORMAL_HIGH_FIDELITY_A2DP -> {
                if (bluetoothScoStarted) {
                    @Suppress("DEPRECATION")
                    am.stopBluetoothSco()
                    am.isBluetoothScoOn = false
                    bluetoothScoStarted = false
                }
                am.mode = AudioManager.MODE_NORMAL
            }
            CatAndroidAudioMode.IN_COMMUNICATION_VOICE -> {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
                if (decision.shouldStartBluetoothSco && !bluetoothScoStarted) {
                    @Suppress("DEPRECATION")
                    am.startBluetoothSco()
                    am.isBluetoothScoOn = true
                    bluetoothScoStarted = true
                }
            }
        }
        setSpeakerphoneEnabled(preferSpeakerphone)
    }

    private fun refreshConnectedDevices(am: AudioManager) {
        val outputs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        var usb = false
        var bt = false
        var wired = false
        for (dev in outputs) {
            when (dev.type) {
                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                AudioDeviceInfo.TYPE_USB_ACCESSORY -> usb = true
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER -> bt = true
                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET -> wired = true
            }
        }
        hasUsbSoundCard = usb
        hasBluetoothHeadset = bt
        hasWiredHeadset = wired
    }

    private fun releaseHardwareAec() {
        try {
            hwEchoCanceler?.release()
        } catch (_: Throwable) {}
        hwEchoCanceler = null
    }
}
