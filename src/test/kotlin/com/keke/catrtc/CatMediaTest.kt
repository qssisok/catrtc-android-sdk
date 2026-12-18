package com.keke.catrtc

import com.keke.catrtc.RtpWindow.Counter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class CatMediaTest {
    private val unavailable = Pair<Double?, Double?>(null, null)

    @Test
    fun `stream rates use independent elapsed times and loss is weighted by packets`() {
        val window = RtpWindow()
        assertEquals(unavailable, window.sample(mapOf(
            "a" to Counter(1_000_000.0, 500, 100, 4),
            "b" to Counter(1_500_000.0, 200, 400, 2)
        )))

        // A: 1000 bytes/s, 19 received and 1 lost. B: 500 bytes/0.5s, 80 received.
        val (rate, loss) = window.sample(mapOf(
            "a" to Counter(2_000_000.0, 1500, 119, 5),
            "b" to Counter(2_000_000.0, 700, 480, 2),
            "new" to Counter(2_000_000.0, 100_000, 999, 999)
        ))
        assertEquals(16.0, requireNotNull(rate), 0.0001)
        assertEquals(1.0, requireNotNull(loss), 0.0001)
    }

    @Test
    fun `unchanged bytes mean zero but a missing report or republished track requires a baseline`() {
        val window = RtpWindow()
        val start = Counter(1_000_000.0, 1300, null, null)
        fun sample(id: String, seconds: Int) =
            window.sample(mapOf(id to start.copy(us = seconds * 1_000_000.0)))
        assertEquals(unavailable, sample("mic/1", 1))
        assertEquals(0.0 to null, sample("mic/1", 2))
        assertEquals(unavailable, window.sample(emptyMap()))
        assertEquals(unavailable, sample("mic/1", 3))
        assertEquals(unavailable, sample("mic/2", 4))
        assertEquals(0.0 to null, sample("mic/2", 5))
    }

    @Test
    fun `stale timestamps and counter resets do not create spikes`() {
        val window = RtpWindow()
        fun sample(t: Double, bytes: Long, packets: Long, lost: Long) =
            window.sample(mapOf("remote" to Counter(t, bytes, packets, lost)))
        assertEquals(unavailable, sample(1e6, 600, 3, 1))
        assertEquals(unavailable, sample(1e6, 650, 4, 1))
        assertEquals(unavailable, sample(6e6, 9999, 100, 2))
        assertEquals(unavailable, sample(7e6, 0, 0, 0))
        assertEquals(8.0 to 0.0, sample(8e6, 1000, 10, 0))
    }

    @Test
    fun `PCM meter preserves the original buffer and clears the previous interval`() {
        val meter = PcmMeter()
        assertNull(meter.take().level)
        val pcm = ByteBuffer.allocateDirect(10).order(ByteOrder.nativeOrder())
        pcm.position(2)
        repeat(4) { pcm.putShort(16384) }
        pcm.position(2)
        meter.sink.onData(pcm, 16, 48000, 2, 2, 0L)
        assertEquals(2, pcm.position())
        val silence = ByteBuffer.allocate(8)
        meter.sink.onData(silence, 16, 48000, 2, 2, 1L)
        val active = meter.take()
        assertEquals(4L, active.frames)
        assertEquals(90, requireNotNull(active.level))
        assertEquals(48000, requireNotNull(active.rate))
        meter.sink.onData(silence, 16, 48000, 2, 2, 2L)
        assertEquals(0, requireNotNull(meter.take().level))
        val empty = meter.take()
        assertEquals(0L, empty.frames)
        assertNull(empty.rate)
        assertNull(empty.level)
    }

    @Test
    fun `muted broadcaster remains on seat and incoming PCM does not count as microphone activity`() {
        val listening = CatMediaSample(
            role = CatRole.AUDIENCE, muted = true, audioLevel = null,
            txKbps = null, rxKbps = 23.5, txLossPct = null, rxLossPct = 0.0,
            rttMs = 0, jitterMs = null, audioMode = "MODE_NORMAL", input = null,
            route = "speaker", sampleRateHz = 48000, network = null,
            decodedFrames = 48000, decodedLevel = 45
        )
        val listener = listening.toJson()
        assertEquals("audience", listener.getString("role"))
        assertTrue(listener.getBoolean("muted"))
        assertEquals("MODE_NORMAL", listener.getString("audio_session_mode"))
        assertEquals(23.5, listener.getDouble("rx_bitrate_kbps"), 0.0)
        assertEquals(0.0, listener.getDouble("rx_loss_pct"), 0.0)
        assertEquals(0, listener.getInt("rtt_ms"))
        for (field in listOf("audio_level", "tx_bitrate_kbps", "tx_loss_pct", "jitter_ms",
                "audio_input", "network_type", "aec_enabled")) {
            assertFalse(field, listener.has(field))
        }

        val seated = listening.copy(role = CatRole.BROADCASTER)
        assertEquals("broadcaster", seated.toJson().getString("role"))
        assertTrue(seated.toJson().getBoolean("muted"))
        val silent = seated.copy(muted = false, txKbps = 0.0, audioLevel = 0).toJson()
        assertFalse(silent.getBoolean("muted"))
        assertEquals(0, silent.getInt("audio_level"))
        assertEquals(0.0, silent.getDouble("tx_bitrate_kbps"), 0.0)
    }
}
