// CatRtcEngineImpl.kt
// Android ICatRtcEngine 全功能实现与 CatRtcDualEngineRouter 双引擎无缝热降级路由器。
// 串联：CatAndroidAudioHardwareController (USB声卡/蓝牙A2DP状态机/硬件AEC) + CatNativeOboeBridge (C++17 Oboe 低延迟双总线混音) +
// CatBgmMediaCodecPlayer (48kHz 伴奏流式解码与 Seek) + CatFrameCryptor (AES-128-GCM E2EE) + 200ms 音量光圈与 120s Token 续期提醒。

package com.keke.catrtc

import android.content.Context
import com.keke.catrtc.audio.Cat3APolicyController
import com.keke.catrtc.audio.CatAndroidAudioHardwareController
import com.keke.catrtc.audio.CatBgmMediaCodecPlayer
import com.keke.catrtc.audio.CatNativeOboeBridge
import com.keke.catrtc.audio.EffectiveAiNsTier
import com.keke.catrtc.crypto.CatFrameCryptor
import com.keke.catrtc.network.CatGatewayClient
import com.keke.catrtc.network.CatTokenExpiryScheduler
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

object CatErrorCode {
    const val OK = 0
    const val UNSUPPORTED = -4
    const val ENGINE_UNINITIALIZED = -1
    const val PUBLISH_UNAUTHORIZED = -5
    const val MIC_PERMISSION_DENIED = 1001
    const val AUDIO_DEVICE_BUSY = 1002
    const val WS_SIGNAL_TIMEOUT = 2001
    const val ICE_MEDIA_FAILED = 2002
    const val TOKEN_EXPIRED = 2003
}

interface CatAndroidSignalTransport {
    fun connect(wsUrl: String, token: String, profile: CatAudioProfile, cryptor: CatFrameCryptor?): Boolean
    fun disconnect()
    fun updateToken(token: String)
    fun setMicPublishEnabled(enabled: Boolean)
}

class DefaultAndroidLoopbackTransport : CatAndroidSignalTransport {
    override fun connect(wsUrl: String, token: String, profile: CatAudioProfile, cryptor: CatFrameCryptor?): Boolean {
        return wsUrl.isNotBlank() && token.isNotBlank()
    }
    override fun disconnect() {}
    override fun updateToken(token: String) {}
    override fun setMicPublishEnabled(enabled: Boolean) {}
}

class CatRtcEngineImpl(
    context: Context? = null,
    transport: CatAndroidSignalTransport? = null,
    private val gatewayClient: CatGatewayClient? = null
) : ICatRtcEngine {

    /** Optional per-second real media snapshot, delivered on the main thread. */
    @Volatile var onMediaSample: ((CatMediaSample) -> Unit)? = null
    private val online = if (transport == null) com.keke.catrtc.network.CatRoomTransport(
        requireNotNull(context) { "Android context required for RTC" }.applicationContext,
        gatewayClient, { listener }, { onMediaSample?.invoke(it) }
    ) else null
    private val transport by lazy { requireNotNull(transport) }
    private val oboeBridge by lazy { CatNativeOboeBridge() }
    private val bgmPlayer by lazy { CatBgmMediaCodecPlayer(oboeBridge) }
    private val hwController = CatAndroidAudioHardwareController(context) { usbAutoProfile ->
        setAudioProfile(usbAutoProfile)
    }
    private val tokenScheduler = CatTokenExpiryScheduler()
    private val speakerTimerExecutor = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "CatRTC-SpeakerMeter").apply { isDaemon = true }
    }
    private var speakerMeterTask: ScheduledFuture<*>? = null
    private val localEffects = ConcurrentHashMap<String, Int>()

    @Volatile private var listener: CatRtcEventListener? = null
    @Volatile private var sessionConfig: CatRtcSessionConfig? = null
    @Volatile private var frameCryptor: CatFrameCryptor? = null
    @Volatile private var currentRole: CatRole = CatRole.AUDIENCE
    @Volatile private var currentProfile: CatAudioProfile = CatAudioProfile.MUSIC_STEREO
    @Volatile private var isJoined: Boolean = false
    @Volatile private var isMicMuted: Boolean = true
    @Volatile private var bgmPlayoutVol: Int = 80
    @Volatile private var bgmPublishVol: Int = 80
    @Volatile private var consecutiveFailures: Int = 0

    var onServerTriggeredAgoraFallback: ((CatRtcSessionConfig) -> Unit)? = null

    override fun setEventListener(listener: CatRtcEventListener?) {
        this.listener = listener
    }

    override fun joinAudio(config: CatRtcSessionConfig, callback: (Int) -> Unit) {
        joinInternal(config, is1v1 = true, callback = callback)
    }

    override fun joinRoomAudio(config: CatRtcSessionConfig, callback: (Int) -> Unit) {
        joinInternal(config, is1v1 = false, callback = callback)
    }

    private fun joinInternal(config: CatRtcSessionConfig, is1v1: Boolean, callback: (Int) -> Unit) {
        online?.let { it.join(config, !is1v1, callback); return }
        if (config.roomId.isBlank() || config.token.isBlank()) {
            callback(CatErrorCode.TOKEN_EXPIRED)
            return
        }
        val t0 = System.currentTimeMillis()
        sessionConfig = config
        currentProfile = config.audioProfile
        currentRole = if (is1v1) CatRole.BROADCASTER else CatRole.AUDIENCE
        isMicMuted = !is1v1

        frameCryptor = if (!config.encryptionKey.isNullOrEmpty()) {
            CatFrameCryptor(config.encryptionKey, config.encryptionSalt ?: "keke_rtc_salt_v1")
        } else {
            null
        }

        hwController.startObserving()
        if (hwController.hasUsbSoundCard) {
            currentProfile = CatAudioProfile.STUDIO_DIRECT
        }
        hwController.updateRoleAndMicState(currentRole, isMicMuted)
        hwController.setSpeakerphoneEnabled(!is1v1)

        if (!oboeBridge.start(currentProfile, exclusiveUsb = currentProfile == CatAudioProfile.STUDIO_DIRECT)) {
            callback(CatErrorCode.AUDIO_DEVICE_BUSY)
            return
        }
        oboeBridge.setMicMuted(isMicMuted)
        oboeBridge.setBgmVolumes(bgmPlayoutVol, bgmPublishVol)

        val plan = hwController.bindHardwareAecSession(
            audioSessionId = oboeBridge.getCaptureSessionId(),
            profile = currentProfile,
            policy = config.device3APolicy
        )
        oboeBridge.setBatterySaverFallback(plan.aiNsTier == EffectiveAiNsTier.LIGHTWEIGHT_RNNOISE_FALLBACK)

        // 连接主 WS，若超时失败自动尝试备机 backupWsUrl；连续 2 次失败上报 /v2/rtc/fallback
        val primaryUrl = config.wsUrl ?: ""
        val backupUrl = config.backupWsUrl ?: ""
        var connected = transport.connect(primaryUrl, config.token, currentProfile, frameCryptor)
        if (!connected && backupUrl.isNotBlank() && backupUrl != primaryUrl) {
            connected = transport.connect(backupUrl, config.token, currentProfile, frameCryptor)
        }

        if (!connected) {
            oboeBridge.stop()
            consecutiveFailures++
            listener?.onConnectionFatalError(CatErrorCode.WS_SIGNAL_TIMEOUT, "ws_connect_failed")
            if (consecutiveFailures >= 2 && gatewayClient != null) {
                Thread {
                    runCatching {
                        gatewayClient?.reportFallback(config.uid, config.roomId, CatErrorCode.WS_SIGNAL_TIMEOUT, "ws_connect_failed_twice")
                    }.getOrNull()?.let { fb ->
                        if (fb.triggered && fb.newSession != null) {
                            onServerTriggeredAgoraFallback?.invoke(fb.newSession)
                        }
                    }
                }.start()
            }
            callback(CatErrorCode.WS_SIGNAL_TIMEOUT)
            return
        }

        consecutiveFailures = 0
        isJoined = true
        transport.setMicPublishEnabled(!isMicMuted)
        scheduleTokenReminder(config.token)
        start200MsActiveSpeakerMeter()

        val elapsed = (System.currentTimeMillis() - t0).toInt()
        listener?.onJoinedRoom(config.roomId, config.uid, elapsed)
        callback(CatErrorCode.OK)
    }

    override fun refreshAuthInfo(token: String) {
        online?.let { it.updateToken(token); return }
        sessionConfig = sessionConfig?.copy(token = token)
        transport.updateToken(token)
        scheduleTokenReminder(token)
    }

    override fun leaveChannel(callback: (() -> Unit)?) {
        online?.let { it.leave(callback); return }
        isJoined = false
        currentRole = CatRole.AUDIENCE
        isMicMuted = true
        tokenScheduler.cancel()
        stop200MsActiveSpeakerMeter()
        bgmPlayer.stop()
        localEffects.keys.forEach { oboeBridge.stopEffect(it) }
        localEffects.clear()
        transport.disconnect()
        oboeBridge.stop()
        hwController.stopObserving()
        callback?.invoke()
    }

    override fun setRoleType(role: CatRole, callback: (Boolean) -> Unit) {
        online?.let { it.role(role, callback); return }
        if (!isJoined) {
            callback(false)
            return
        }
        currentRole = role
        if (role == CatRole.AUDIENCE) {
            isMicMuted = true
            oboeBridge.setMicMuted(true)
            transport.setMicPublishEnabled(false)
            bgmPlayer.stop()
        }
        // 切换上下麦角色后立即联动更新蓝牙 A2DP 保真 / 通话路由
        hwController.updateRoleAndMicState(currentRole, isMicMuted)
        callback(true)
    }

    override fun setAudioProfile(profile: CatAudioProfile): Boolean {
        if (online != null) return false // negotiated with the room session
        currentProfile = profile
        oboeBridge.setProfile(profile)
        val policy = sessionConfig?.device3APolicy ?: CatDevice3APolicy()
        val plan = hwController.bindHardwareAecSession(oboeBridge.getCaptureSessionId(), profile, policy)
        oboeBridge.setBatterySaverFallback(plan.aiNsTier == EffectiveAiNsTier.LIGHTWEIGHT_RNNOISE_FALLBACK)
        return true
    }

    override fun setMuteLocalAudioStream(mute: Boolean) {
        online?.let { it.mute(mute); return }
        isMicMuted = mute || currentRole != CatRole.BROADCASTER
        oboeBridge.setMicMuted(isMicMuted)
        transport.setMicPublishEnabled(!isMicMuted)
        hwController.updateRoleAndMicState(currentRole, isMicMuted)
    }

    override fun setMuteLocalMicIgnoreMusic(mute: Boolean): Int {
        online?.let { it.mute(mute); return CatErrorCode.OK }
        if (!isJoined) return CatErrorCode.ENGINE_UNINITIALIZED
        isMicMuted = mute
        oboeBridge.setMicMuted(mute)
        hwController.updateRoleAndMicState(currentRole, isMicMuted)
        return CatErrorCode.OK
    }

    override fun setMuteAllRemoteAudioStreams(mute: Boolean) {
        online?.let { it.muteRemote(mute); return }
        oboeBridge.setRemoteMuted(mute)
    }

    override fun changeSpeaker(isSpeaker: Boolean) {
        if (online != null) return // system media routing
        hwController.setSpeakerphoneEnabled(isSpeaker)
    }

    fun notifyDeviceEnvironmentChanged(batteryPercent: Int, isExternalHeadset: Boolean, lastDspMs: Double = 0.0) {
        val policy = sessionConfig?.device3APolicy ?: CatDevice3APolicy()
        val plan = Cat3APolicyController.resolveRuntimePlan(
            profile = currentProfile,
            cloudPolicy = policy,
            isExternalHeadsetConnected = isExternalHeadset,
            batteryPercent = batteryPercent,
            lastFrameDspCostMs = lastDspMs
        )
        oboeBridge.setBatterySaverFallback(plan.aiNsTier == EffectiveAiNsTier.LIGHTWEIGHT_RNNOISE_FALLBACK)
    }

    override fun playBackgroundMusic(urlOrPath: String, loopCount: Int, callback: ((Int) -> Unit)?) {
        if (online != null) { callback?.invoke(CatErrorCode.UNSUPPORTED); return }
        if (!isJoined) {
            callback?.invoke(CatErrorCode.ENGINE_UNINITIALIZED)
            return
        }
        if (currentRole != CatRole.BROADCASTER) {
            callback?.invoke(CatErrorCode.PUBLISH_UNAUTHORIZED)
            return
        }
        val code = bgmPlayer.start(urlOrPath, loopCount)
        callback?.invoke(code)
    }

    override fun pauseAudioMixing() {
        if (isJoined) bgmPlayer.pause()
    }

    override fun resumeAudioMixing() {
        if (isJoined && currentRole == CatRole.BROADCASTER) bgmPlayer.resume()
    }

    override fun stopAudioMixing() {
        if (online != null) return
        bgmPlayer.stop()
    }

    override fun adjustAudioMixingPlayoutVolume(volume: Int) {
        if (online != null) return
        bgmPlayoutVol = volume.coerceIn(0, 100)
        oboeBridge.setBgmVolumes(bgmPlayoutVol, bgmPublishVol)
    }

    override fun adjustAudioMixingPublishVolume(volume: Int) {
        if (online != null) return
        bgmPublishVol = volume.coerceIn(0, 100)
        oboeBridge.setBgmVolumes(bgmPlayoutVol, bgmPublishVol)
    }

    override fun getAudioMixingCurrentPositionMs(): Int = if (online == null) bgmPlayer.getPositionMs() else 0

    override fun setAudioMixingPositionMs(positionMs: Int) {
        if (isJoined) bgmPlayer.seekToMs(positionMs)
    }

    override fun playEffect(key: String, filePath: String, loops: Int, volume: Int): Boolean {
        if (!isJoined || key.isBlank() || filePath.isBlank()) return false
        val clampedVol = volume.coerceIn(0, 100)
        val decoded = bgmPlayer.decodeShortEffectTo48kStereo(filePath) ?: return false
        localEffects[key] = clampedVol
        oboeBridge.loadAndPlayEffect(key, decoded, loops, clampedVol)
        return true
    }

    override fun setEffectVolume(key: String, volume: Int) {
        val clamped = volume.coerceIn(0, 100)
        if (localEffects.containsKey(key)) {
            localEffects[key] = clamped
            oboeBridge.setEffectVolume(key, clamped)
        }
    }

    override fun stopEffect(key: String) {
        localEffects.remove(key)
        oboeBridge.stopEffect(key)
    }

    private fun scheduleTokenReminder(jwt: String) {
        tokenScheduler.schedule(jwt) {
            if (isJoined) {
                listener?.onTokenPrivilegeWillExpire()
            }
        }
    }

    private fun start200MsActiveSpeakerMeter() {
        stop200MsActiveSpeakerMeter()
        speakerMeterTask = speakerTimerExecutor.scheduleAtFixedRate({
            if (!isJoined) return@scheduleAtFixedRate
            val uid = sessionConfig?.uid ?: return@scheduleAtFixedRate
            if (currentRole == CatRole.BROADCASTER && !isMicMuted) {
                val vol = oboeBridge.getLocalVolume0To255()
                if (vol > 0) {
                    listener?.onActiveSpeakersVolume(listOf(CatSpeakerVolume(uid, vol)))
                }
            }
        }, 200L, 200L, TimeUnit.MILLISECONDS)
    }

    private fun stop200MsActiveSpeakerMeter() {
        speakerMeterTask?.cancel(false)
        speakerMeterTask = null
    }
}

/**
 * Android 双引擎透明路由器：根据服务端下发 provider ("catrtc" | "agora") 自动切换引擎，并支持 <1.5s 无感热降级。
 */
class CatRtcDualEngineRouter(
    private val catEngine: ICatRtcEngine,
    private val agoraEngine: ICatRtcEngine
) {
    var activeProvider: String = "catrtc"
        private set

    val currentEngine: ICatRtcEngine
        get() = if (activeProvider == "catrtc") catEngine else agoraEngine

    fun joinRoom(config: CatRtcSessionConfig, callback: (Int) -> Unit) {
        if (activeProvider != config.provider) {
            val prev = currentEngine
            activeProvider = config.provider
            prev.leaveChannel {
                currentEngine.joinRoomAudio(config, callback)
            }
            return
        }
        currentEngine.joinRoomAudio(config, callback)
    }

    fun hotSwitchProvider(newConfig: CatRtcSessionConfig, role: CatRole, micMuted: Boolean, callback: ((Int) -> Unit)? = null) {
        val old = currentEngine
        activeProvider = newConfig.provider
        val next = currentEngine
        old.leaveChannel {
            next.joinRoomAudio(newConfig) { code ->
                if (code == CatErrorCode.OK && role == CatRole.BROADCASTER) {
                    next.setRoleType(CatRole.BROADCASTER) { ok ->
                        if (ok) next.setMuteLocalAudioStream(micMuted)
                        callback?.invoke(code)
                    }
                } else {
                    callback?.invoke(code)
                }
            }
        }
    }
}
