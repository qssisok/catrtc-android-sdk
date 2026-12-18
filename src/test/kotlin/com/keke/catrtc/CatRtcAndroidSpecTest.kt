package com.keke.catrtc

import com.keke.catrtc.audio.Cat3APolicyController
import com.keke.catrtc.audio.CatAndroidAudioMode
import com.keke.catrtc.audio.CatBluetoothAudioPolicy
import com.keke.catrtc.audio.EffectiveAecBackend
import com.keke.catrtc.audio.EffectiveAiNsTier
import com.keke.catrtc.crypto.CatFrameCryptor
import com.keke.catrtc.crypto.CatOpusSdpRewriter
import com.keke.catrtc.network.CatLiveKitWebSocketTransport
import com.keke.catrtc.network.CatTokenExpiryScheduler
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class CatRtcAndroidSpecTest {

    @Test
    fun `audience and muted broadcaster preserve MODE_NORMAL and Bluetooth A2DP stereo`() {
        val audienceBt = CatBluetoothAudioPolicy.evaluate(
            role = CatRole.AUDIENCE,
            isMicMuted = true,
            hasBluetoothHeadset = true,
            hasUsbSoundCard = false
        )
        assertEquals(CatAndroidAudioMode.NORMAL_HIGH_FIDELITY_A2DP, audienceBt.audioMode)
        assertFalse(audienceBt.shouldStartBluetoothSco)

        val mutedBroadcasterBt = CatBluetoothAudioPolicy.evaluate(
            role = CatRole.BROADCASTER,
            isMicMuted = true,
            hasBluetoothHeadset = true,
            hasUsbSoundCard = false
        )
        assertEquals(CatAndroidAudioMode.NORMAL_HIGH_FIDELITY_A2DP, mutedBroadcasterBt.audioMode)
        assertFalse(mutedBroadcasterBt.shouldStartBluetoothSco)

        val usbSoundCard = CatBluetoothAudioPolicy.evaluate(
            role = CatRole.BROADCASTER,
            isMicMuted = false,
            hasBluetoothHeadset = false,
            hasUsbSoundCard = true
        )
        assertEquals(CatAudioProfile.STUDIO_DIRECT, usbSoundCard.autoOverrideProfile)
        assertFalse(usbSoundCard.shouldStartBluetoothSco)
    }

    @Test
    fun `cloud 3A policy degrades AI NS smoothly on low battery or over 6ms budget`() {
        val lowBatteryPlan = Cat3APolicyController.resolveRuntimePlan(
            profile = CatAudioProfile.MUSIC_STEREO,
            cloudPolicy = CatDevice3APolicy(aecMode = "force_sw_aec3", aiNsLevel = 1),
            isExternalHeadsetConnected = false,
            batteryPercent = 12,
            lastFrameDspCostMs = 2.5
        )
        assertEquals(EffectiveAecBackend.WEBRTC_SOFTWARE_AEC3, lowBatteryPlan.aecBackend)
        assertEquals(EffectiveAiNsTier.LIGHTWEIGHT_RNNOISE_FALLBACK, lowBatteryPlan.aiNsTier)

        val thermalPlan = Cat3APolicyController.resolveRuntimePlan(
            profile = CatAudioProfile.MUSIC_STEREO,
            cloudPolicy = CatDevice3APolicy(aecMode = "force_hw", aiNsLevel = 1),
            isExternalHeadsetConnected = true,
            batteryPercent = 80,
            lastFrameDspCostMs = 6.8
        )
        assertEquals(EffectiveAecBackend.DISABLED, thermalPlan.aecBackend)
        assertEquals(EffectiveAiNsTier.LIGHTWEIGHT_RNNOISE_FALLBACK, thermalPlan.aiNsTier)
    }

    @Test
    fun `AES-128-GCM PBKDF2 cryptor and Opus SDP rewriter match kb02 spec`() {
        val cryptor = CatFrameCryptor("sample-test-key1", "keke_rtc_salt_v1")
        val opusFrame = byteArrayOf(0x78, 0x01, 0x02, 0x03, 0x04, 0x05)
        val enc = cryptor.encryptOpusPayload(opusFrame, keyIndex = 0, unencryptedHeaderBytes = 1)
        val dec = cryptor.decryptOpusPayload(enc)
        assertArrayEquals(opusFrame, dec)

        val sdp = "v=0\r\nm=audio 9 UDP/TLS/RTP/SAVPF 111\r\na=rtpmap:111 opus/48000/2\r\na=fmtp:111 minptime=10"
        val rewritten = CatOpusSdpRewriter.rewriteSdp(sdp, CatAudioProfile.STUDIO_DIRECT)
        assertTrue(rewritten.contains("stereo=1;sprop-stereo=1;maxaveragebitrate=192000;cbr=1"))
    }

    @Test
    fun `JWT expiry parser, LiveKit URI builder and dual-engine hot switch work end to end`() {
        val hdr = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"alg\":\"HS256\"}".toByteArray())
        val payload = Base64.getUrlEncoder().withoutPadding().encodeToString("{\"sub\":\"1001\",\"exp\":1797498000}".toByteArray())
        val jwt = "$hdr.$payload.sig"
        assertEquals(1797498000L, CatTokenExpiryScheduler.parseJwtExpirationUnix(jwt))

        val uri = CatLiveKitWebSocketTransport.buildRtcUri("wss://rtc-hz.example.com", jwt)
        assertTrue(uri.toString().startsWith("wss://rtc-hz.example.com/rtc?access_token="))

        val router = CatRtcDualEngineRouter(CatRtcEngineImpl(transport = DefaultAndroidLoopbackTransport()), CatRtcEngineImpl(transport = DefaultAndroidLoopbackTransport()))
        var finalCode = -1
        router.joinRoom(
            CatRtcSessionConfig(
                provider = "catrtc",
                roomId = "880192",
                uid = "1001",
                token = jwt,
                wsUrl = "wss://rtc-hz.example.com",
                backupWsUrl = "wss://rtc-bj.example.com",
                agoraAppId = "example-app-id"
            )
        ) { _ ->
            router.hotSwitchProvider(
                CatRtcSessionConfig(
                    provider = "agora",
                    roomId = "880192",
                    uid = "1001",
                    token = "007agora",
                    wsUrl = "wss://agora.fallback",
                    backupWsUrl = null,
                    agoraAppId = "example-app-id"
                ),
                role = CatRole.BROADCASTER,
                micMuted = false
            ) { code -> finalCode = code }
        }
        assertEquals(0, finalCode)
        assertEquals("agora", router.activeProvider)
    }
}
