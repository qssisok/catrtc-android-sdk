package com.keke.catrtc

import com.keke.catrtc.network.RoomRecovery
import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RemotePlaybackTest {
    @Test fun publisherMuteStopsOutputAndCannotLeakRetiredPcmIntoFreshMeter() {
        val controls = RemotePlayback()
        controls.update("peer", volume = 37)
        var gain = -1.0
        val live = mutableListOf<PcmMeter>()
        val audio = RemotePublicationAudio("peer", {}, { gain = it }, { live.add(it) }, { live.remove(it) })
        fun sample() = controls.snapshot(mapOf("peer" to listOf(audio.take()))).single()
        fun frame(m: PcmMeter, amplitude: Short) {
            val buffer = ByteBuffer.allocate(1920).order(ByteOrder.nativeOrder())
            repeat(960) { buffer.putShort(amplitude) }
            buffer.rewind()
            m.sink.onData(buffer, 16, 48000, 2, 480, 0)
        }
        audio.apply(controls, true)
        assertTrue(live.isEmpty())
        assertEquals(0.0, gain, 0.0)
        audio.apply(controls, false)
        assertEquals(0.37, gain, 0.0)
        val old = live.single()
        frame(old, 8000)
        audio.apply(controls, true)
        controls.update("peer", volume = 55)
        audio.apply(controls)
        assertEquals(0.0, gain, 0.0)
        assertTrue(live.isEmpty())
        // A publisher mute must not be reported as a local playback mute.
        assertEquals(CatRemoteAudioSample("peer", 0, null, false, 55), sample())
        controls.allMuted = true
        assertEquals(CatRemoteAudioSample("peer", 0, null, true, 55), sample())
        audio.apply(controls, false)
        assertEquals(0.0, gain, 0.0)
        controls.allMuted = false
        audio.apply(controls)
        assertEquals(0.55, gain, 0.0)
        frame(old, 16000)
        frame(live.single(), 0)
        assertEquals(CatRemoteAudioSample("peer", 480, 0, false, 55, 2), sample())
        // Repeated updates must not reset a continuing music publication.
        frame(live.single(), 300)
        audio.apply(controls, false)
        val music = sample()
        assertTrue(music.audioLevel!! > 0)
        assertEquals(480L, music.decodedFrames)
        audio.close()
        audio.close()
        assertTrue(live.isEmpty())
    }

    @Test fun oneMutedPublicationDoesNotMuteAnotherTrackFromSameSender() {
        val controls = RemotePlayback()
        val idle = PcmMeter.Reading(null, null, 0)
        val active = PcmMeter.Reading(42, 48000, 480, 2)
        val sample = controls.snapshot(mapOf("a" to listOf(idle, active))).single()
        assertEquals(CatRemoteAudioSample("a", 480, 42, false, 100, 2), sample)
    }

    @Test fun volumeMuteAllAndInterruptionComposeWithoutResettingPersonalChoice() {
        val controls = RemotePlayback()
        val a = "a"
        val b = "b"
        controls.update(a, volume = 25)
        controls.update(b, muted = true)
        controls.interrupted = true
        assertEquals(0.0, controls.gain(a), 0.0)
        controls.interrupted = false
        controls.allMuted = true
        assertEquals(0.0, controls.gain(a), 0.0)
        controls.allMuted = false
        assertEquals(0.25, controls.gain(a), 0.0)
        assertEquals(0.0, controls.gain(b), 0.0)
        controls.update(a, muted = true)
        controls.update(a, volume = 45)
        assertEquals(0.0, controls.gain(a), 0.0)
        controls.update(a, muted = false)
        assertEquals(0.45, controls.gain(a), 0.0)
        assertEquals(1.0, RemotePlayback().gain(a), 0.0)
    }

    @Test fun repeatedSubscriptionsCombineRealDecoderValuesAndKeepLocalMuteSeparate() {
        val controls = RemotePlayback()
        controls.update("alice", volume = 20, muted = true)
        val upstream = mapOf(
            "alice" to listOf(PcmMeter.Reading(30, 48000, 1200), PcmMeter.Reading(55, 48000, 1300)),
            "bob" to listOf(PcmMeter.Reading(null, null, 0))
        )
        repeat(2) {
            val samples = controls.snapshot(upstream)
            assertEquals(CatRemoteAudioSample("alice", 2500, 55, true, 20), samples[0])
            assertEquals(CatRemoteAudioSample("bob", 0, null, false, 100), samples[1])
        }
    }

    @Test fun invalidSettingsNeverChangeExistingGain() {
        val controls = RemotePlayback()
        controls.update("a", volume = 63)
        assertThrows(IllegalArgumentException::class.java) { controls.update("", muted = true) }
        for (v in listOf(-1, 101)) {
            assertThrows(IllegalArgumentException::class.java) { controls.update("a", volume = v) }
        }
        assertEquals(.63, controls.gain("a"), 0.0)
    }

    @Test fun renderLevelIsObservedBeforePhysicalOutputAndDoesNotDependOnMic() {
        val monitor = RoomSpeechMonitor()
        assertNull(monitor.takeRender().level)
        monitor.render.initializeAudioProcessing(48000, 1)
        val raw = ByteBuffer.allocate(480 * 4).order(ByteOrder.nativeOrder())
        repeat(480) { raw.putFloat(16384f) }
        raw.rewind()
        monitor.render.processAudio(1, 480, raw)
        assertEquals(PcmMeter.Reading(90, null, 480), monitor.takeRender())
        assertEquals(0, raw.position())
        assertNull(monitor.take().level)
        assertNull(monitor.takeRender().level)
    }

    @Test fun telemetryIncludesCaptureAndPerUserDecoderButNoMissingAudioLevel() {
        val m = CatMediaSample(CatRole.BROADCASTER, false, 0, null, null, null, null,
            null, null, "MODE_NORMAL", null, null, null, null, 0, null)
        m.captureLevel = 0
        m.remoteAudio = (1..65).map { CatRemoteAudioSample("u$it", 10, if (it == 1) null else 0, true, 40) }
        val obj = m.toJson()
        assertEquals(0, obj.getInt("capture_level"))
        val data = obj.getJSONArray("remote_audio")
        assertEquals(64, data.length())
        assertFalse(data.getJSONObject(0).has("audio_level"))
        assertEquals(0, data.getJSONObject(1).getInt("audio_level"))
        assertEquals(10, data.getJSONObject(0).getInt("decoded_frames"))
        assertTrue(data.getJSONObject(0).getBoolean("muted"))
        assertEquals(40, data.getJSONObject(0).getInt("volume"))
    }

    @Test fun routerRejectsStaleOrWrongRoomResponsesAndDeduplicatesSwitches() {
        var joins = 0
        val engine = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader,
            arrayOf(ICatRtcEngine::class.java)) { _, method, args ->
            @Suppress("UNCHECKED_CAST")
            when (method.name) {
                "joinRoomAudio" -> { joins++; (args[1] as (Int) -> Unit)(0) }
                "leaveChannel" -> (args[0] as () -> Unit)()
                else -> error(method.name)
            }
        } as ICatRtcEngine
        val router = CatRtcDualEngineRouter(engine, engine)
        val cfg = CatRtcSessionConfig("catrtc", "42", "u", "token", "wss://example.com",
            null, null, routeVersion = 3)
        router.joinRoom(cfg) { assertEquals(0, it) }
        for (rejected in listOf(cfg.copy(provider = "agora"), cfg.copy(roomId = "43"),
            cfg.copy(routeVersion = 2), cfg.copy(uid = "b"), cfg.copy(provider = "unknown"))) {
            router.hotSwitchProvider(rejected, CatRole.AUDIENCE, true) { assertNotEquals(0, it) }
        }
        assertFalse(RoomRecovery.matches(cfg, cfg.copy(routeVersion = 2)))
        repeat(2) {
            router.hotSwitchProvider(cfg.copy(provider = "agora", routeVersion = 4), CatRole.AUDIENCE, true) {
                assertEquals(0, it)
            }
        }
        assertEquals(2, joins)
        assertEquals(4L, router.routeVersion)
        assertEquals("agora", router.activeProvider)
    }
}
