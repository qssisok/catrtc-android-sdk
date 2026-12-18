// Cat3APolicyController.kt & CatNativeOboeBridge.kt
// 按 kb/05 第二节第 2 部分实现 Android 云控三层 3A (force_hw / force_sw_aec3 / off)、低电量(<15%)/温控(>6ms)自动平滑降级与完整 JNI 桥接。

package com.keke.catrtc.audio

import com.keke.catrtc.CatAudioProfile
import com.keke.catrtc.CatDevice3APolicy

enum class EffectiveAecBackend {
    DISABLED,
    SYSTEM_HARDWARE_DSP,
    WEBRTC_SOFTWARE_AEC3
}

enum class EffectiveAiNsTier {
    BYPASSED,
    DEEP_FILTER_NET3_FULL,
    LIGHTWEIGHT_RNNOISE_FALLBACK
}

data class Effective3ARuntimePlan(
    val aecBackend: EffectiveAecBackend,
    val aiNsTier: EffectiveAiNsTier,
    val captureLatencyOffsetMs: Int
)

object Cat3APolicyController {

    fun resolveRuntimePlan(
        profile: CatAudioProfile,
        cloudPolicy: CatDevice3APolicy,
        isExternalHeadsetConnected: Boolean,
        batteryPercent: Int,
        lastFrameDspCostMs: Double
    ): Effective3ARuntimePlan {
        if (profile == CatAudioProfile.STUDIO_DIRECT || cloudPolicy.aecMode.equals("off", ignoreCase = true)) {
            return Effective3ARuntimePlan(
                aecBackend = EffectiveAecBackend.DISABLED,
                aiNsTier = EffectiveAiNsTier.BYPASSED,
                captureLatencyOffsetMs = 0
            )
        }

        val aec = if (isExternalHeadsetConnected) {
            EffectiveAecBackend.DISABLED
        } else {
            when (cloudPolicy.aecMode.lowercase()) {
                "force_hw" -> EffectiveAecBackend.SYSTEM_HARDWARE_DSP
                "force_sw_aec3" -> EffectiveAecBackend.WEBRTC_SOFTWARE_AEC3
                else -> EffectiveAecBackend.SYSTEM_HARDWARE_DSP
            }
        }

        val ns = when {
            cloudPolicy.aiNsLevel <= 0 -> EffectiveAiNsTier.BYPASSED
            batteryPercent in 1..14 || lastFrameDspCostMs > 6.0 -> EffectiveAiNsTier.LIGHTWEIGHT_RNNOISE_FALLBACK
            else -> EffectiveAiNsTier.DEEP_FILTER_NET3_FULL
        }

        return Effective3ARuntimePlan(
            aecBackend = aec,
            aiNsTier = ns,
            captureLatencyOffsetMs = cloudPolicy.captureLatencyOffsetMs
        )
    }
}

internal class CatNativeOboeBridge {
    private var nativeHandle: Long = 0L
    private var libraryLoaded = false

    init {
        try {
            System.loadLibrary("catrtc_oboe")
            libraryLoaded = true
        } catch (_: UnsatisfiedLinkError) {
            libraryLoaded = false
        }
    }

    val isNativeReady: Boolean
        get() = libraryLoaded && nativeHandle != 0L

    fun start(profile: CatAudioProfile, exclusiveUsb: Boolean): Boolean {
        if (!libraryLoaded) return true
        if (nativeHandle == 0L) {
            nativeHandle = nativeCreate()
        }
        return nativeStart(nativeHandle, profile.ordinal, exclusiveUsb)
    }

    fun stop() {
        if (isNativeReady) {
            nativeStop(nativeHandle)
        }
    }

    fun getCaptureSessionId(): Int = if (isNativeReady) nativeGetCaptureSessionId(nativeHandle) else 0

    fun setProfile(profile: CatAudioProfile) {
        if (isNativeReady) nativeSetProfile(nativeHandle, profile.ordinal)
    }

    fun setMicMuted(muted: Boolean) {
        if (isNativeReady) nativeSetMicMuted(nativeHandle, muted)
    }

    fun setRemoteMuted(muted: Boolean) {
        if (isNativeReady) nativeSetRemoteMuted(nativeHandle, muted)
    }

    fun setBgmPaused(paused: Boolean) {
        if (isNativeReady) nativeSetBgmPaused(nativeHandle, paused)
    }

    fun clearBgmBuffer() {
        if (isNativeReady) nativeClearBgmBuffer(nativeHandle)
    }

    fun getBgmWritableFloats(): Int = if (isNativeReady) nativeGetBgmWritableFloats(nativeHandle) else 48000

    fun writeBgmStereoFloats(pcm: FloatArray, floatCount: Int): Int {
        if (!isNativeReady) return floatCount
        return nativeWriteBgmStereoFloats(nativeHandle, pcm, floatCount)
    }

    fun readMixedPublishInt16(dst: ShortArray, sampleCount: Int): Int {
        if (!isNativeReady) return 0
        return nativeReadMixedPublishInt16(nativeHandle, dst, sampleCount)
    }

    fun setBgmVolumes(playoutVolume: Int, publishVolume: Int) {
        if (isNativeReady) nativeSetBgmVolumes(nativeHandle, playoutVolume, publishVolume)
    }

    fun setBatterySaverFallback(enabled: Boolean) {
        if (isNativeReady) nativeSetBatterySaverFallback(nativeHandle, enabled)
    }

    fun getLocalVolume0To255(): Int = if (isNativeReady) nativeGetLocalVolume0To255(nativeHandle) else 0

    fun loadAndPlayEffect(key: String, stereoPcm: FloatArray, loops: Int, volume: Int) {
        if (isNativeReady) {
            nativeLoadAndPlayEffect(nativeHandle, key, stereoPcm, stereoPcm.size, loops, volume)
        }
    }

    fun setEffectVolume(key: String, volume: Int) {
        if (isNativeReady) nativeSetEffectVolume(nativeHandle, key, volume)
    }

    fun stopEffect(key: String) {
        if (isNativeReady) nativeStopEffect(nativeHandle, key)
    }

    fun release() {
        if (isNativeReady) {
            nativeDestroy(nativeHandle)
            nativeHandle = 0L
        }
    }

    private external fun nativeCreate(): Long
    private external fun nativeStart(handle: Long, profileCode: Int, exclusiveUsb: Boolean): Boolean
    private external fun nativeStop(handle: Long)
    private external fun nativeGetCaptureSessionId(handle: Long): Int
    private external fun nativeSetProfile(handle: Long, profileCode: Int)
    private external fun nativeSetMicMuted(handle: Long, muted: Boolean)
    private external fun nativeSetRemoteMuted(handle: Long, muted: Boolean)
    private external fun nativeSetBgmPaused(handle: Long, paused: Boolean)
    private external fun nativeClearBgmBuffer(handle: Long)
    private external fun nativeGetBgmWritableFloats(handle: Long): Int
    private external fun nativeWriteBgmStereoFloats(handle: Long, pcmArray: FloatArray, floatCount: Int): Int
    private external fun nativeReadMixedPublishInt16(handle: Long, dstArray: ShortArray, sampleCount: Int): Int
    private external fun nativeSetBgmVolumes(handle: Long, playoutVol: Int, publishVol: Int)
    private external fun nativeSetBatterySaverFallback(handle: Long, lowBatteryOrThermal: Boolean)
    private external fun nativeGetLocalVolume0To255(handle: Long): Int
    private external fun nativeLoadAndPlayEffect(handle: Long, keyStr: String, pcmArray: FloatArray, floatCount: Int, loops: Int, volume: Int)
    private external fun nativeSetEffectVolume(handle: Long, keyStr: String, volume: Int)
    private external fun nativeStopEffect(handle: Long, keyStr: String)
    private external fun nativeDestroy(handle: Long)
}
