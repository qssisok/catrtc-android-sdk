package com.keke.catrtc

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.*
import org.junit.Test

class ChannelPolicyTest {
    @Test fun fallbackRequiresEvidenceAndARequestForStereo() {
        assertNull(channelFallback(1, "server", 1, 1))
        assertNull(channelFallback(2, null, null, null))
        assertNull(channelFallback(2, null, 1, null))
        assertNull(channelFallback(2, null, 2, 2))
        assertEquals("server", channelFallback(2, "server", 1, 1))
        assertEquals("capture", channelFallback(2, "capture", null, null))
        assertEquals("capture", channelFallback(2, null, 1, 1))
        assertEquals("negotiation", channelFallback(2, null, 1, 2))
    }

    @Test fun decoderChannelsAreIndependentOfTheSenderAndPhysicalEndpoint() {
        val sample = CatMediaSample(CatRole.AUDIENCE, true, null, null, null, null, null,
            null, null, "MODE_NORMAL", null, "speaker", null, null, 0L, null)
        assertFalse(sample.toJson().has("playout_channels"))
        sample.requestedChannels = 2
        sample.playoutChannels = 1
        sample.channelFallback = "server"
        val meter = PcmMeter()
        val buf = ByteBuffer.allocate(1920)
        meter.sink.onData(buf, 16, 48000, 2, 480, 0)
        sample.remoteAudio = RemotePlayback().snapshot(mapOf(
            "a" to listOf(meter.take()),
            "b" to listOf(meter.take()),
            "c" to listOf(PcmMeter.Reading(1, 48000, 480, 1), PcmMeter.Reading(2, 48000, 480, 2))
        ))
        val json = sample.toJson()
        assertEquals(2, json.getInt("requested_channels"))
        assertEquals(1, json.getInt("playout_channels"))
        assertFalse(json.has("tx_channels"))
        assertEquals("server", json.getString("channel_fallback"))
        val remotes = json.getJSONArray("remote_audio")
        assertEquals(2, remotes.getJSONObject(0).getInt("rx_channels"))
        assertFalse(remotes.getJSONObject(1).has("rx_channels"))
        assertFalse(remotes.getJSONObject(2).has("rx_channels"))
    }

    @Test fun sustainedCaptureLossDoesNotLeaveTheReferencePermanentlyBehind() {
        for (gap in listOf(4, 8, 10, 12, 30)) {
            val q = RenderQueue { 0L }
            val out = ShortArray(960)
            repeat(gap) { i -> q.offer(ShortArray(960) { i.toShort() }) }
            // AudioRecord resumes at the same cadence as AudioTrack. A plain FIFO
            // never drains, leaving the reference older than the acoustic delay.
            repeat(24) { i ->
                val id = gap + i
                q.offer(ShortArray(960) { id.toShort() })
                assertTrue(q.take(out))
                if (i >= 11) assertEquals("gap=$gap", id, out[0].toInt())
            }
            assertFalse(q.take(out))
        }
    }

    @Test fun newPlaybackDoesNotRefreshExpiredReferenceBlocks() {
        var now = 0L
        val q = RenderQueue { now }
        val out = ShortArray(960)
        q.offer(ShortArray(960) { 7 })
        now += 120_000_001L
        q.offer(ShortArray(960) { 11 })
        assertTrue(q.take(out))
        assertEquals(11, out[0].toInt())
        now += 1
        q.offer(out)
        now += 120_000_001L
        assertFalse(q.take(out))
    }

    @Test fun captureGapAdvancesOnlyPastOlderReferencesAndKeepsTheLatestBurst() {
        var now = 0L
        val q = RenderQueue { now }
        val out = ShortArray(960)
        val start = 1_000_000_000L
        q.offer(out)
        assertTrue(q.take(out, start))
        for (id in 1..11) {
            now += 10_000_000L
            q.offer(ShortArray(960) { id.toShort() })
        }
        q.offer(ShortArray(960) { 12 })
        assertTrue(q.take(out, start + now))
        assertEquals(11, out[0].toInt())
        assertTrue(q.take(out, start + now + 10_000_000L))
        assertEquals(12, out[0].toInt())
        assertFalse(q.take(out))
    }

    @Test fun clockJumpAloneCannotSkipNewPlaybackOrCrossAMute() {
        var now = 0L
        val q = RenderQueue { now }
        val out = ShortArray(960)
        q.offer(out)
        assertTrue(q.take(out, 1L))
        for (id in 1..6) q.offer(ShortArray(960) { id.toShort() })
        assertTrue(q.take(out, 100_000_001L))
        assertEquals(1, out[0].toInt())
        q.clear()
        for (id in 7..11) {
            now += 10_000_000L
            q.offer(ShortArray(960) { id.toShort() })
        }
        assertTrue(q.take(out, 300_000_001L))
        assertEquals(7, out[0].toInt())
    }

    @Test fun shortBurstsDrainInOrderAndPathResetForgetsEarlierBacklog() {
        val q = RenderQueue { 0L }
        val out = ShortArray(960)
        repeat(11) { q.offer(out); q.offer(out); assertTrue(q.take(out)) }
        q.clear()
        repeat(4) { burst ->
            repeat(12) { i -> q.offer(ShortArray(960) { (burst * 12 + i).toShort() }) }
            repeat(12) { i ->
                assertTrue(q.take(out))
                assertEquals(burst * 12 + i, out[0].toInt())
            }
        }
        assertFalse(q.take(out))
    }

    @Test fun playoutReferencePreservesStereoWithoutReusingOldFrames() {
        val queue = RenderQueue()
        val pcm = ByteBuffer.allocate(1920).order(ByteOrder.LITTLE_ENDIAN)
        repeat(480) { pcm.putShort(-30720).putShort(12345) }
        queue.offer(pcm.array(), 2)
        val result = ShortArray(960)
        assertTrue(queue.take(result))
        assertEquals(-30720, result[0].toInt())
        assertEquals(12345, result[1].toInt())
        assertFalse(queue.take(result))
        queue.offer(pcm.array().copyOf(960), 1)
        assertTrue(queue.take(result))
        assertEquals(result[0], result[1])
        assertEquals(result[2], result[3])
        queue.offer(pcm.array().copyOf(900), 1)
        assertFalse(queue.take(result))
        repeat(20) { queue.offer(ShortArray(960) { _ -> it.toShort() }) }
        assertTrue(queue.take(result))
        assertEquals(8, result[0].toInt())
        queue.clear()
        assertFalse(queue.take(result))
    }

    @Test fun unsupportedStereoFrameCannotBypassTheMixerDuringVocalMute() {
        val mixer = StageAudio({ _, _ -> }, {})
        mixer.gate(true, false)
        val tap = RoomSpeechMonitor(mixer)
        tap.post.initializeAudioProcessing(48000, 2)
        val buffer = ByteBuffer.allocateDirect(1920)
        repeat(1920) { buffer.put(it, 77) }
        tap.capture.onBuffer(buffer, 2, 2, 44100, 1764, 42L)
        assertTrue((0 until 1764).all { buffer.get(it) == 0.toByte() })
        assertNull(mixer.take().txChannels)
    }
}
