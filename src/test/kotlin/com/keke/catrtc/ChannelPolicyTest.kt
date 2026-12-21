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
