package com.keke.catrtc

import com.keke.catrtc.network.stereoMusicInput
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*
import org.junit.Assert.*
import org.junit.Test

class StageAudioTest {
    private var local: ShortArray? = null
    private var monitored = false
    private var ended = 0
    private val mixer = StageAudio({ samples, ear -> local = samples.copyOf(); monitored = ear }, { ended++ })
    private fun song(rate: Int = 48000, ms: Int = 100, bits: Int = 16): PcmSong {
        val frames = rate * ms / 1000
        val wav = ByteBuffer.allocate(44 + 4 * frames).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(wav.capacity() - 8).put("WAVEfmt ".toByteArray())
        wav.putInt(16).putShort(1).putShort(2).putInt(rate).putInt(rate * 4)
            .putShort(4).putShort(bits.toShort()).put("data".toByteArray()).putInt(frames * 4)
        repeat(frames) { i ->
            for (hz in 440..880 step 440) wav.putShort((10000 * sin(2 * PI * i * hz / rate)).roundToInt().toShort())
        }
        val file = File.createTempFile("stereo", ".wav")
        try {
            file.writeBytes(wav.array())
            return PcmSong.read(file.path)
        } finally { file.delete() }
    }

    private fun post(planes: Int = 1, signal: (Int) -> Float = { 0f }): FloatArray {
        val pcm = ByteBuffer.allocate(480 * 4 * planes).order(ByteOrder.nativeOrder())
        val data = pcm.asFloatBuffer()
        repeat(data.capacity()) { data.put(it, signal(it)) }
        mixer.post(pcm, 480, planes)
        return FloatArray(data.capacity()) { data[it] }
    }

    @Test fun musicStereoOnlyAppliesToRequestedRoomProfiles() {
        for (profile in listOf(CatAudioProfile.MUSIC_STEREO, CatAudioProfile.STUDIO_DIRECT)) {
            assertTrue(stereoMusicInput(true, profile, true))
            assertFalse(stereoMusicInput(true, profile, false))
            assertFalse(stereoMusicInput(false, profile, true))
        }
        assertFalse(stereoMusicInput(true, CatAudioProfile.VOICE_CHAT, true))
    }

    @Test fun monoCaptureAddsMusicOnlyAfterAecAndKeepsLocalStereo() {
        val tap = RoomSpeechMonitor(mixer)
        tap.post.initializeAudioProcessing(48000, 1)
        tap.start(true)
        mixer.gate(true, true)
        mixer.start(song(), -1)
        val raw = ByteBuffer.allocateDirect(960).order(ByteOrder.nativeOrder())
        repeat(480) { raw.putShort(2 * it, 16000) }
        tap.capture.onBuffer(raw, 2, 1, 48000, 960, 7L)
        assertEquals(0, mixer.position())
        assertTrue((0 until 480).all { raw.getShort(it * 2).toInt() == 16000 })
        val processed = ByteBuffer.allocateDirect(1920).order(ByteOrder.nativeOrder())
        repeat(480) { processed.putFloat(4 * it, 2000f) }
        tap.post.processAudio(3, 480, processed)
        val localStereo = requireNotNull(local)
        assertTrue(abs(localStereo[50] - localStereo[51]) > 1000)
        for (i in 0 until 480) {
            val music = (localStereo[i * 2] + localStereo[i * 2 + 1]) * .5f
            assertEquals(2000f + music, processed.getFloat(4 * i), 1f)
        }
        assertEquals(1, mixer.take().txChannels)
        assertEquals(true, tap.take().echo)
    }

    @Test fun stereoAndMonoHaveIndependentLocalAndPublishedGains() {
        mixer.gate(true, false)
        mixer.start(song(), -1)
        mixer.playout(80)
        mixer.publish(40)
        val stereo = post(2) { 9000f }
        val out = requireNotNull(local)
        for (i in 0 until 480) {
            assertEquals(out[i * 2] / 2f, stereo[i], 1f)
            assertEquals(out[i * 2 + 1] / 2f, stereo[i + 480], 1f)
        }
        assertTrue(abs(stereo[25] - stereo[505]) > 1000)
        assertEquals(2, mixer.take().txChannels)
        mixer.seek(0)
        val mono = post()
        for (i in 0 until 480) assertEquals((stereo[i] + stereo[480 + i]) / 2, mono[i], .01f)
        assertTrue(mixer.take().bgmPublishing)
        assertFalse(mixer.take().bgmPublishing)
        mixer.publish(0)
        assertTrue(post().all { it == 0f })
        assertFalse(mixer.take().bgmPublishing)
        assertTrue(requireNotNull(local).any { it.toInt() != 0 })
        mixer.publish(80)
        local = null
        mixer.playout(0)
        assertTrue(post().any { it != 0f })
        assertNull(local)
    }

    @Test fun normalVoiceIsTransparentAndEarNeverEntersUplink() {
        mixer.gate(true, true)
        mixer.monitor(true)
        mixer.monitorVolume(50)
        val original = post { 32000f }
        assertTrue(original.all { it == 32000f })
        assertTrue(monitored)
        assertEquals(16000.0, requireNotNull(local)[0].toDouble(), 1.0)
        mixer.gate(true, false)
        assertFalse(mixer.take().earMonitoring)
        assertTrue(post { 32767f }.all { it == 0f })
        mixer.gate(false, false)
        assertTrue(post { 32767f }.all { it == 0f })
        assertNull(mixer.take().txChannels)
    }

    @Test fun seekPauseLoopAndLocalMuteClock() {
        mixer.gate(true, false)
        mixer.start(song(44100), 2)
        repeat(2) { post() }
        assertEquals(20, mixer.position())
        mixer.pause(true)
        assertTrue(post { 8000f }.all { it == 0f })
        assertEquals(20, mixer.position())
        assertEquals("paused", mixer.take().bgmState)
        mixer.seek(80)
        mixer.pause(false)
        repeat(3) { post() }
        assertEquals(10, mixer.position())
        mixer.gate(false, false)
        repeat(10) { mixer.localTick() }
        assertEquals(1, ended)
        assertFalse(mixer.take().bgmPublishing)
        assertEquals("stopped", mixer.take().bgmState)
    }

    @Test fun voiceEffectsMovePitchAndMuteClearsTail() {
        mixer.gate(true, true)
        fun cycles(effect: CatVoiceEffect): Int {
            mixer.effect(effect)
            var count = 0
            var old = 0f
            repeat(110) { block ->
                val values = post { (3000 * sin(2 * PI * 400 * it / 48000)).toFloat() }
                if (block >= 10) values.forEach { v -> if (old < 0 && v >= 0) count++; old = v }
            }
            return count
        }
        assertTrue(cycles(CatVoiceEffect.BRIGHT) in 460..490)
        assertTrue(cycles(CatVoiceEffect.DEEP) in 320..350)
        mixer.effect(CatVoiceEffect.ORIGINAL)
        for (r in listOf(CatReverb.ROOM, CatReverb.HALL)) {
            mixer.reverb(r)
            post { if (it == 0) 9000f else 0f }
            post()
            post()
            assertTrue(post().any { abs(it) > 500 })
            mixer.gate(true, false)
            repeat(4) { assertTrue(post().all { it == 0f }) }
            mixer.gate(true, true)
            repeat(5) { assertTrue(post().all { it == 0f }) }
        }
    }

    @Test fun limiterAndFormatValidation() {
        assertEquals(.8f, limited(.8f))
        assertTrue(limited(1.95f) in .85f..0.99f)
        assertEquals(limited(1.95f), -limited(-1.95f))
        assertThrows(IllegalArgumentException::class.java) { song(bits = 8) }
    }

    @Test fun telemetryUsesConsumedFramesOnly() {
        val tap = RoomSpeechMonitor(mixer).post
        tap.initializeAudioProcessing(48000, 1)
        mixer.gate(true, false)
        mixer.start(song(), -1)
        val sample = CatMediaSample(CatRole.BROADCASTER, true, null, null, null, null, null,
            null, null, "MODE_NORMAL", null, "speaker", null, null, 0L, null)
        sample.music = mixer.take()
        assertFalse(sample.toJson().has("tx_channels"))
        tap.processAudio(3, 480, ByteBuffer.allocateDirect(1920))
        sample.music = mixer.take()
        val json = sample.toJson()
        assertTrue(json.getBoolean("bgm_playing"))
        assertTrue(json.getBoolean("muted"))
        assertTrue(json.getBoolean("bgm_publishing"))
        assertFalse(json.has("capture_level"))
        assertEquals(1, json.getInt("tx_channels"))
        assertEquals(10, json.getInt("bgm_position_ms"))
    }

    @Test fun stereoPcmCallbackPreservesBothRawChannelsAndRejectsPartialPostWrite() {
        val tap = RoomSpeechMonitor(mixer)
        tap.post.initializeAudioProcessing(48000, 2)
        tap.start(true)
        mixer.gate(true, true)
        val bytes = ByteBuffer.allocateDirect(1920).order(ByteOrder.nativeOrder())
        repeat(480) {
            bytes.putShort(it * 4, 8100)
            bytes.putShort(it * 4 + 2, -1234)
        }
        bytes.position(1920)
        bytes.order(ByteOrder.BIG_ENDIAN)
        assertEquals(7L, tap.capture.onBuffer(bytes, 2, 2, 48000, 1920, 7L))
        assertEquals(ByteOrder.BIG_ENDIAN, bytes.order())
        assertEquals(1920, bytes.position())
        bytes.order(ByteOrder.nativeOrder())
        repeat(480) {
            assertEquals(8100, bytes.getShort(it * 4).toInt())
            assertEquals(-1234, bytes.getShort(it * 4 + 2).toInt())
        }
        assertEquals(2, mixer.take().txChannels)
        assertEquals(480L, tap.raw.take().frames)
        mixer.start(song(), -1)
        tap.post.processAudio(3, 480, ByteBuffer.allocateDirect(1920))
        assertEquals(0, mixer.position())
        tap.capture.onBuffer(bytes, 2, 2, 48000, 1920, 8L)
        assertEquals(10, mixer.position())
    }

    @Test fun stereoMuteCannotLeakEitherInputChannelEvenIfCaptureContainsVoice() {
        val tap = RoomSpeechMonitor(mixer)
        tap.post.initializeAudioProcessing(48000, 2)
        val bytes = ByteBuffer.allocateDirect(1920).order(ByteOrder.nativeOrder())
        mixer.gate(true, true)
        mixer.effect(CatVoiceEffect.DEEP)
        mixer.reverb(CatReverb.HALL)
        fun inject() {
            repeat(480) {
                bytes.putShort(it * 4, 29000)
                bytes.putShort(it * 4 + 2, -11000)
            }
            tap.capture.onBuffer(bytes, 2, 2, 48000, 1920, 7L)
        }
        repeat(10) { inject() }
        mixer.gate(true, false)
        inject()
        assertTrue((0 until 960).all { bytes.getShort(2 * it).toInt() == 0 })
        mixer.start(song(), -1)
        inject()
        repeat(480) {
            val l = 8000 * sin(2 * PI * it * 440 / 48000)
            val r = 8000 * sin(2 * PI * it * 880 / 48000)
            assertEquals(l, bytes.getShort(it * 4).toDouble(), 1.0)
            assertEquals(r, bytes.getShort(it * 4 + 2).toDouble(), 1.0)
        }
        mixer.gate(false, false)
        inject()
        assertTrue((0 until 960).all { bytes.getShort(2 * it).toInt() == 0 })
    }

    @Test fun musicOnlyRequiresAuthorizedSendingAndNoVocalOrMonitor() {
        mixer.start(song(), -1)
        assertFalse(mixer.onlyMusic())
        mixer.gate(true, true)
        mixer.monitor(true)
        assertFalse(mixer.onlyMusic())
        mixer.gate(true, false)
        assertTrue(mixer.onlyMusic())
        assertFalse(mixer.take().earMonitoring)
        mixer.pause(true)
        assertFalse(mixer.onlyMusic())
        mixer.pause(false)
        assertTrue(mixer.onlyMusic())
        mixer.interrupt(true)
        assertFalse(mixer.onlyMusic())
        mixer.interrupt(false)
        mixer.publish(0)
        assertFalse(mixer.onlyMusic())
        mixer.publish(80)
        assertTrue(mixer.onlyMusic())
        mixer.gate(false, false)
        assertFalse(mixer.onlyMusic())
        mixer.gate(true, false)
        assertTrue(mixer.onlyMusic())
        mixer.stop()
        assertFalse(mixer.onlyMusic())
    }

    @Test fun effectsStayLocalAndStopAtExactLoopBoundary() {
        val local = LocalEffects()
        assertTrue(local.play("gift", song(ms = 10), 2, 100))
        val block = ShortArray(960)
        local.mix(block)
        assertTrue(block.any { it.toInt() != 0 })
        assertTrue(local.active())
        local.volume("gift", 0)
        block.fill(0)
        local.mix(block)
        assertFalse(local.active())
        assertTrue(block.all { it.toInt() == 0 })
        assertTrue(local.play("gift", song(), -1, 100))
        mixer.gate(true, true)
        assertTrue(post(2).all { it == 0f })
        assertTrue(local.stop("gift"))
        assertFalse(local.active())
    }
}
