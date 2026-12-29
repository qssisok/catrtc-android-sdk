package com.keke.catrtc

import android.media.AudioDeviceInfo as Device
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class CaptureGuardTest {
    private val studio = CatRtcSessionConfig("catrtc", "r", "u", "t", null, null, null,
        CatAudioProfile.STUDIO_DIRECT, device3APolicy = CatDevice3APolicy("off", 0))
    private val usb = CardRoute(Device.TYPE_USB_DEVICE, Device.TYPE_USB_DEVICE)
    private val phone = CardRoute(Device.TYPE_BUILTIN_MIC, Device.TYPE_BUILTIN_SPEAKER)
    private val direct = CardRequest("direct")
    private fun sample() = CatMediaSample(CatRole.BROADCASTER, false, null, null, null, null, null,
        null, null, "MODE_NORMAL", null, null, null, null, 0L, null)
    private fun tone(hz: Double, amplitude: Int = 16000) =
        FloatArray(480) { (amplitude * sin(2 * PI * it * hz / 48000)).toFloat() }

    @Test fun actualRouteAndFallbackOverrideLegacyStudioDefaults() {
        val auto = CardRequest()
        assertTrue(usb.plan(auto, studio).direct)
        assertFalse(usb.plan(auto, studio.copy(audioProfile = CatAudioProfile.MUSIC_STEREO)).direct)
        assertFalse(usb.copy(input = Device.TYPE_USB_HEADSET).plan(auto, studio).direct)
        assertTrue(usb.copy(input = Device.TYPE_USB_HEADSET).plan(direct, studio).direct)
        for (route in listOf(phone, CardRoute(), usb.copy(input = null),
            usb.copy(input = Device.TYPE_BUILTIN_MIC), usb.copy(output = Device.TYPE_BUILTIN_SPEAKER),
            usb.copy(output = Device.TYPE_BLUETOOTH_A2DP))) {
            val p = route.plan(direct, studio)
            assertFalse(p.direct)
            assertTrue(p.aec && p.ns && !p.agc)
        }
        val off = CardRequest("processed", Software3A(false, false, true))
        assertTrue(phone.plan(off, studio).aec)
        val isolated = usb.plan(off, studio)
        assertTrue(!isolated.direct && !isolated.aec && !isolated.ns && isolated.agc)
    }

    @Test fun periodicInstrumentProtectedAndFeedbackNotchedOnlyOnSpeaker() {
        val guard = CatCaptureGuard()
        repeat(25) {
            val input = tone(400.0)
            guard.process(input, true)
            assertArrayEquals(tone(400.0), input, 0f)
        }
        assertTrue(guard.musicDetected)
        assertFalse(guard.feedbackSuppressed)
        guard.reset()
        assertFalse(guard.musicDetected)
        repeat(25) { frame ->
            val input = tone(2400.0)
            guard.process(input, true)
            if (frame < 10) assertFalse(guard.feedbackSuppressed)
            if (frame >= 20) assertTrue(input.maxOf { abs(it) } < 120)
        }
        assertTrue(guard.feedbackSuppressed)
        val dry = tone(2400.0)
        guard.process(dry, false)
        assertArrayEquals(tone(2400.0), dry, 0f)
        assertFalse(guard.feedbackSuppressed)
    }

    @Test fun gainPreservesStereoRatioAndNeverAmplifiesDigitalSilence() {
        val gain = MicGain()
        val l = FloatArray(480) { 750f }
        val r = FloatArray(480) { -1500f }
        gain.apply(l, r, false)
        assertTrue(l.last() > 750)
        assertEquals(-2f * l.last(), r.last(), .001f)
        gain.reset()
        val clean = tone(400.0)
        gain.apply(clean, null, true)
        assertArrayEquals(tone(400.0), clean, 0f)
        val silent = FloatArray(480)
        gain.apply(silent, null, false)
        assertArrayEquals(FloatArray(480), silent, 0f)
    }

    @Test fun directBypassesEffectsAndMeasurementsRequireProcessedFrames() {
        val mixer = StageAudio({ _, _ -> }, {})
        val monitor = RoomSpeechMonitor(mixer)
        monitor.post.initializeAudioProcessing(48000, 2)
        monitor.start(false)
        mixer.gate(true, true)
        mixer.effect(CatVoiceEffect.DEEP)
        mixer.reverb(CatReverb.HALL)
        monitor.configure(usb.plan(direct, studio), false)
        val unknown = sample()
        monitor.cardActivity(unknown, true)
        assertFalse(unknown.toJson().has("sound_card_direct"))
        val bytes = ByteBuffer.allocateDirect(1920).order(ByteOrder.nativeOrder())
        repeat(960) { bytes.putShort(it*2, (it - 480).toShort()) }
        monitor.capture.onBuffer(bytes, 2, 2, 48000, 1920, 0)
        repeat(960) { assertEquals(it - 480, bytes.getShort(it*2).toInt()) }
        val measured = sample()
        monitor.cardActivity(measured, true)
        val wire = measured.toJson()
        assertTrue(wire.getBoolean("sound_card_direct"))
        assertTrue(wire.getBoolean("external_input"))
        assertEquals("direct", wire.getString("sound_card_mode"))
        for (key in listOf("ns_enabled", "aec_enabled", "agc_enabled")) assertFalse(wire.getBoolean(key))
        assertFalse(wire.has("feedback_suppressed"))
        assertEquals(CatVoiceEffect.ORIGINAL, mixer.take().voiceEffect)
        monitor.configure(phone.plan(direct, studio), false)
        assertEquals(CatVoiceEffect.DEEP, mixer.take().voiceEffect)
        monitor.stop()
        monitor.capture.onBuffer(bytes, 2, 2, 48000, 1920, 0)
        val muted = sample()
        monitor.cardActivity(muted, false)
        assertNull(muted.soundCardDirect)
    }
}
