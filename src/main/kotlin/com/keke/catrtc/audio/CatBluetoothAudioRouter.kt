// CatBluetoothAudioRouter.kt
// 按 kb/05-clients-ios-android-windows.md 第二节第 1 & 3 部分实现：
// 1. 麦下听众 (AUDIENCE) 或麦上闭麦纯听时，严格保持 MODE_NORMAL + 蓝牙 A2DP 48kHz 高清立体声，绝不切入 8kHz/16kHz SCO 电话音质！
// 2. USB 外置声卡热插拔自动识别，插入后自动切换至 STUDIO_DIRECT (192kbps Stereo CBR, 3A 全关)。

package com.keke.catrtc.audio

import com.keke.catrtc.CatAudioProfile
import com.keke.catrtc.CatRole

enum class CatAndroidAudioMode {
    NORMAL_HIGH_FIDELITY_A2DP, // MODE_NORMAL, 不请求 BluetoothSco，满血 48kHz 立体声
    IN_COMMUNICATION_VOICE     // 仅上麦且开麦说话（且非 USB 声卡）时按需启用通话模式
}

data class CatBluetoothRouteDecision(
    val audioMode: CatAndroidAudioMode,
    val shouldStartBluetoothSco: Boolean,
    val autoOverrideProfile: CatAudioProfile?
)

object CatBluetoothAudioPolicy {

    /**
     * 纯函数状态机决策（支持本地 JUnit 100% 覆盖验证蓝牙 A2DP 保真铁律与 USB 声卡直通规则）。
     */
    fun evaluate(
        role: CatRole,
        isMicMuted: Boolean,
        hasBluetoothHeadset: Boolean,
        hasUsbSoundCard: Boolean,
        preferBuiltInMicWithA2dpMonitor: Boolean = false
    ): CatBluetoothRouteDecision {
        // 1. 插入专业 USB 声卡：强制切换 STUDIO_DIRECT 媒体直通模式，绝不切入通话模式或蓝牙 SCO
        if (hasUsbSoundCard) {
            return CatBluetoothRouteDecision(
                audioMode = CatAndroidAudioMode.NORMAL_HIGH_FIDELITY_A2DP,
                shouldStartBluetoothSco = false,
                autoOverrideProfile = CatAudioProfile.STUDIO_DIRECT
            )
        }

        // 2. 麦下听众 (AUDIENCE) 或 麦上但处于闭麦纯听状态：保持 MODE_NORMAL + A2DP 高清立体声！
        val isActivelySpeakingOnMic = (role == CatRole.BROADCASTER) && !isMicMuted
        if (!isActivelySpeakingOnMic) {
            return CatBluetoothRouteDecision(
                audioMode = CatAndroidAudioMode.NORMAL_HIGH_FIDELITY_A2DP,
                shouldStartBluetoothSco = false,
                autoOverrideProfile = null
            )
        }

        // 3. 麦上且打开麦克风说话：若开启“手机内置麦收音 + 蓝牙 A2DP 立体声监听”混合模式，同样无需掉入 SCO
        if (hasBluetoothHeadset && preferBuiltInMicWithA2dpMonitor) {
            return CatBluetoothRouteDecision(
                audioMode = CatAndroidAudioMode.NORMAL_HIGH_FIDELITY_A2DP,
                shouldStartBluetoothSco = false,
                autoOverrideProfile = null
            )
        }

        return CatBluetoothRouteDecision(
            audioMode = CatAndroidAudioMode.IN_COMMUNICATION_VOICE,
            shouldStartBluetoothSco = hasBluetoothHeadset,
            autoOverrideProfile = null
        )
    }
}
