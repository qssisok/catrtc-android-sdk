// ICatRtcEngine.kt
// com.keke.catrtc (Android) — 权威接口契约定义见 kb/03-protocol-and-sdk-contract.md
// 底层实现要求见 kb/05-clients-ios-android-windows.md (Oboe AAudio + 云控三层 3A + 蓝牙 A2DP 保真状态机)

package com.keke.catrtc

enum class CatAudioProfile(val wireValue: String) {
    VOICE_CHAT("voice_chat"),       // 48kHz 1ch, 48kbps VOIP, DTX=on
    MUSIC_STEREO("music_stereo"),   // 48kHz 2ch, 128kbps AUDIO, 人声/伴奏双轨分离混音
    STUDIO_DIRECT("studio_direct")  // 48kHz 2ch, 192kbps AUDIO CBR, 按活动输入及输出决定直通
}

enum class CatRole(val value: Int) {
    BROADCASTER(1),
    AUDIENCE(2)
}

data class CatDevice3APolicy(
    val aecMode: String = "auto", // "auto" | "force_hw" | "force_sw_aec3" | "off"
    val aiNsLevel: Int = 1,
    val captureLatencyOffsetMs: Int = 0
)

data class CatRtcSessionConfig(
    val provider: String,
    val roomId: String,
    val uid: String,
    val token: String,
    val wsUrl: String?,
    val backupWsUrl: String?,
    val agoraAppId: String?,
    val audioProfile: CatAudioProfile = CatAudioProfile.MUSIC_STEREO,
    val encryptionKey: String? = null,
    val encryptionSalt: String? = null,
    val device3APolicy: CatDevice3APolicy = CatDevice3APolicy(),
    val routeVersion: Long = 0L,
    val stereoSupported: Boolean = false,
    val region: String? = null,
    val nodeId: String? = null,
    val appId: String? = null,
    val mediaRoomId: String? = null
) {
    internal val signalRoom: String get() = mediaRoomId ?: roomId
}

data class CatSpeakerVolume(val uid: String, val volume: Int)

interface CatRtcEventListener {
    fun onJoinedRoom(channelId: String, uid: String, elapsedMs: Int)
    fun onRemoteUserJoined(uid: String)
    fun onRemoteUserLeft(uid: String, reason: Int)
    fun onRemoteAudioMuted(uid: String, muted: Boolean)
    fun onActiveSpeakersVolume(speakers: List<CatSpeakerVolume>)
    fun onTokenPrivilegeWillExpire()
    fun onConnectionFatalError(errorCode: Int, detail: String)
}

interface ICatRtcEngine {
    fun setEventListener(listener: CatRtcEventListener?)

    fun joinAudio(config: CatRtcSessionConfig, callback: (Int) -> Unit)
    fun joinRoomAudio(config: CatRtcSessionConfig, callback: (Int) -> Unit)
    fun refreshAuthInfo(token: String)
    fun leaveChannel(callback: (() -> Unit)? = null)

    fun setRoleType(role: CatRole, callback: (Boolean) -> Unit)
    fun setAudioProfile(profile: CatAudioProfile): Boolean
    fun setSoundCardMode(mode: String): Boolean = false
    fun setAudio3A(aec: Boolean, ans: Boolean, agc: Boolean): Boolean = false

    fun setMuteLocalAudioStream(mute: Boolean)
    fun setMuteLocalMicIgnoreMusic(mute: Boolean): Int
    fun setMuteAllRemoteAudioStreams(mute: Boolean)
    fun changeSpeaker(isSpeaker: Boolean)

    // 双轨分离伴奏混音 (BGM 绕过 DeepFilterNet3 与 AEC)
    fun playBackgroundMusic(urlOrPath: String, loopCount: Int, callback: ((Int) -> Unit)? = null)
    fun pauseAudioMixing()
    fun resumeAudioMixing()
    fun stopAudioMixing()
    fun adjustAudioMixingPlayoutVolume(volume: Int)
    fun adjustAudioMixingPublishVolume(volume: Int)
    fun getAudioMixingCurrentPositionMs(): Int
    fun setAudioMixingPositionMs(positionMs: Int)

    // 本地音效 (SudGIP 小游戏音效, publish=false)
    fun playEffect(key: String, filePath: String, loops: Int, volume: Int): Boolean
    fun setEffectVolume(key: String, volume: Int)
    fun stopEffect(key: String)
}
