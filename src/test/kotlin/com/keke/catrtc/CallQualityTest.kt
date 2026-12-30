package com.keke.catrtc

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.util.UUID

class CallQualityTest {
    private fun sample() = CatMediaSample(CatRole.AUDIENCE, true, null, null, null, null, null, null, null,
        "MODE_NORMAL", null, null, null, null, 0, null)

    @Test fun initialJoinAndFirstSilentDecoderFrameStayFixedAcrossMediaRecovery() {
        var now = 50_000L
        val q = CallQuality { now }
        now += 81
        assertEquals(81L, q.joined())
        val join = q.next()
        assertEquals(4, UUID.fromString(join.callId).version())
        assertEquals(1L, join.sequence)
        assertNull(join.firstAudioMs)
        assertEquals(0L, join.reconnectCount)
        now += 8_000
        val decoder = PcmMeter(q.decoder())
        decoder.sink.onData(ByteBuffer.allocate(0),16,48000,2,0,0)
        assertNull(q.next().firstAudioMs)
        decoder.sink.onData(ByteBuffer.allocate(1920),16,48000,2,480,0)
        now += 2_000
        decoder.sink.onData(ByteBuffer.allocate(1920),16,48000,2,480,0)
        q.reconnecting()
        q.reconnecting()
        assertEquals(0L,q.next().reconnectCount)
        q.recovered()
        q.recovered()
        assertEquals(81L, q.joined())
        val after = q.next()
        assertEquals(4L, after.sequence)
        assertEquals(join.callId, after.callId)
        assertEquals(8081L, after.firstAudioMs)
        assertEquals(1L, after.reconnectCount)
        assertNotEquals(join.callId, CallQuality { now }.id)
    }

    @Test fun discardLateCallbacksAndOnlyCountCompletedReplacement() {
        var now = 0L
        val q = CallQuality { now }
        q.joined()
        val old = q.decoder()
        q.reconnecting()
        q.reconnecting(replacing = true)
        now = 776
        old()
        assertNull(q.next().firstAudioMs)
        q.recovered()
        now = 1024
        q.decoder()()
        val result = q.next()
        assertEquals(1024L, result.firstAudioMs)
        assertEquals(1L, result.reconnectCount)
    }

    @Test fun delayedReportsKeepTheOriginalConnectionAcrossRoomReplacement() {
        val q = CallQuality { 35L }
        q.joined()
        fun observed(sid: String) = sample().apply { callProgress = q.next(participantSid = sid) }
        val join = observed("PA_first")
        val before = observed("PA_first")
        q.reconnecting(replacing = true)
        q.recovered()
        val after = observed("PA_next")
        val leave = q.next(participantSid = "PA_next")
        // Delayed serialization is the same path as a queued retry. Leave has no media sample.
        val rows = listOf(join.toJson(), before.toJson(), after.toJson(),
            org.json.JSONObject().also { leave.write(it) })
        assertEquals("PA_first", before.participantSid)
        assertEquals(listOf("PA_first", "PA_first", "PA_next", "PA_next"),
            rows.map { it.getString("participant_sid") })
        assertEquals(listOf(q.id), rows.map { it.getString("call_id") }.distinct())
        assertEquals(listOf(1, 2, 3, 4), rows.map { it.getInt("sample_seq") })
        assertFalse(observed("").toJson().has("participant_sid"))
        assertFalse(observed(" ").toJson().has("participant_sid"))
        assertFalse(org.json.JSONObject().also { q.next().write(it) }.has("participant_sid"))
    }

    @Test fun jsonOmitsUnknownValuesAndSupportsMeasuredZero() {
        val m = sample()
        val unknown = m.toJson()
        for (key in listOf("call_id","sample_seq","join_ms","first_audio_ms","reconnect_count","emitted_samples"))
            assertFalse(unknown.has(key))
        val q = CallQuality { 20L }
        q.joined()
        q.decoder()()
        m.callProgress = q.next()
        m.emittedSamples = 0L
        val json = m.toJson()
        assertEquals(q.id, json.getString("call_id"))
        assertEquals(1L, json.getLong("sample_seq"))
        for (key in listOf("join_ms","first_audio_ms","reconnect_count","emitted_samples"))
            assertEquals(0L, json.getLong(key))
    }

    @Test fun emittedAndConcealedUseIndependentMeasuredCountersOverTheSameStreams() {
        val emitted = ConcealmentWindow()
        val concealed = ConcealmentWindow()
        fun advance(e: Long?, c: Long?) = emitted.sample(mapOf("inbound" to e)) to
            concealed.sample(mapOf("inbound" to c))
        assertEquals(null to null, advance(1000L,20L))
        assertEquals(9000L to 4L,advance(10000L,24L))
        assertEquals(null to 0L,advance(null,24L))
        assertEquals(null to null,advance(12L,0L))
        assertNull(emitted.sample(mapOf("new" to 23L)))
        assertEquals(0L,emitted.sample(mapOf("new" to 23L)))
    }
}
