package com.keke.catrtc

import livekit.org.webrtc.RTCStats
import org.junit.Assert.*
import org.junit.Test

class AdaptiveAudioTest {
    private fun report(n: Int, loss: Double? = 0.0, rtt: Int? = 5, id: String = "mic", count: Long? = n.toLong()) =
        UplinkReport(id, n * 1_000_000.0, count, loss, rtt)

    @Test fun feedbackRequiresCurrentMicrophoneAndPublication() {
        fun sender(ssrc: Long, active: Boolean = true, packets: Long = 9) =
            RTCStats(12_000_000L, "outbound-rtp", "out-$ssrc", mapOf(
                "kind" to "audio", "active" to active, "ssrc" to ssrc,
                "packetsSent" to packets, "remoteId" to "remote-$ssrc"))
        fun receiver(ssrc: Long, time: Long, local: Long = ssrc) =
            RTCStats(time, "remote-inbound-rtp", "remote-$ssrc", mapOf(
                "kind" to "audio", "ssrc" to ssrc, "localId" to "out-$local",
                "fractionLost" to 0.25, "roundTripTime" to 0.75))
        val start = 10_000_000.0
        val old = receiver(1, 1_000_000)
        val fresh = receiver(2, 11_000_000)
        // Both old and new SSRCs can appear active after leaving and retaking a seat.
        assertNull(currentSenderFeedback(listOf(sender(1), sender(2), old), start))
        assertNull(currentSenderFeedback(listOf(sender(2), old), start))
        assertNull(currentSenderFeedback(listOf(sender(2), receiver(1, 11_000_000)), start))
        assertNull(currentSenderFeedback(listOf(sender(2), receiver(2, 11_000_000, 1)), start))
        assertNull(currentSenderFeedback(listOf(sender(2, false), fresh), start))
        assertNull(currentSenderFeedback(listOf(sender(2, packets = 0), fresh), start))
        assertSame(fresh, currentSenderFeedback(listOf(sender(2), fresh, old), start))
        // Resuming music can reuse both sender and SSRC, including the old RTCP object.
        assertNull(currentSenderFeedback(listOf(sender(1), old), start))
        assertNull(currentSenderFeedback(listOf(sender(1), receiver(1, 10_000_000)), start))
    }

    @Test fun priorPublicationCannotChangeOrAgeTheNewBudget() {
        val b = AudioBudget(CatAudioProfile.MUSIC_STEREO, 10_000_000.0)
        assertNull(b.observe(report(1, 40.0, 700)))
        assertNull(b.observe(report(10, 5.0)))
        assertEquals(128, b.kbps)
        assertEquals("good", b.observe(report(11, 5.0)))
        assertEquals("strained", b.observe(report(12, 5.0)))
        assertEquals("poor", b.observe(report(13, 20.0)))
        assertNull(b.observe(report(2, 0.0, id = "prior")))
        assertEquals(64, b.kbps)
    }

    @Test fun profilesStepDownWithoutAlteringChannelCount() {
        for ((profile, caps) in mapOf(
            CatAudioProfile.VOICE_CHAT to listOf(48, 36, 24),
            CatAudioProfile.MUSIC_STEREO to listOf(128, 96, 64),
            CatAudioProfile.STUDIO_DIRECT to listOf(192, 144, 96)
        )) {
            val b = AudioBudget(profile)
            assertEquals(caps[0], b.kbps)
            assertEquals("good", b.observe(report(1, 3.0)))
            assertEquals("strained", b.observe(report(2, 3.0)))
            assertEquals(caps[1], b.kbps)
            assertEquals("poor", b.observe(report(3, 10.0)))
            assertEquals(caps[2], b.kbps)
            for (i in 4..8) assertEquals("poor", b.observe(report(i)))
            assertEquals("strained", b.observe(report(9)))
            assertEquals(caps[1], b.kbps)
            for (i in 10..14) assertEquals("strained", b.observe(report(i)))
            assertEquals("good", b.observe(report(15)))
            assertEquals(caps[0], b.kbps)
        }
    }

    @Test fun repeatedOldAndMissingFeedbackDoNotChangeTheBudget() {
        val b = AudioBudget(CatAudioProfile.MUSIC_STEREO)
        assertEquals("good", b.observe(report(10, 6.0)))
        assertNull(b.observe(report(10, 6.0)))
        assertNull(b.observe(report(11, 6.0, count=10)))
        assertNull(b.observe(report(9, 12.0)))
        assertNull(b.observe(null))
        assertNull(b.observe(report(12, null, null)))
        assertNull(b.observe(report(12, Double.NaN, -2)))
        assertEquals(128, b.kbps)
        assertEquals("strained", b.observe(report(13, 6.0)))
        assertEquals("poor", b.observe(report(14, null, 500)))
        for (i in 15..24) assertNull(b.observe(report(i, null, 20)))
        assertEquals(64, b.kbps)
        assertEquals("good", b.observe(report(25, id="new")))
        assertEquals(128, b.kbps)
    }

    @Test fun onlyConsecutiveReportsLowerOrRecoverTheTier() {
        val b = AudioBudget(CatAudioProfile.VOICE_CHAT)
        assertEquals("good", b.observe(report(1, null, 250)))
        assertEquals("good", b.observe(report(2)))
        assertEquals("good", b.observe(report(3, 2.99, 250)))
        assertEquals("strained", b.observe(report(4, 3.01, 249)))
        assertEquals("poor", b.observe(report(5, 0.0, 500)))
        for (i in 6..10) assertEquals("poor", b.observe(report(i)))
        assertEquals("poor", b.observe(report(11, 6.0)))
        assertEquals("poor", b.observe(report(12)))
        assertEquals(24, b.kbps)
    }

    @Test fun plcCountsAreNeverSummedAcrossMissingOrReplacedSources() {
        val meter = ConcealmentWindow()
        assertNull(meter.sample(emptyMap()))
        assertNull(meter.sample(mapOf("a" to 100L)))
        assertEquals(0L, meter.sample(mapOf("a" to 100L)))
        assertNull(meter.sample(mapOf("a" to 110L, "b" to 123L)))
        assertEquals(30L, meter.sample(mapOf("a" to 120L, "b" to 143L)))
        assertNull(meter.sample(mapOf("a" to 1L, "b" to 200L)))
        assertNull(meter.sample(mapOf("a" to 2L, "b" to null)))
        assertNull(meter.sample(mapOf("a" to 3L, "b" to 205L)))
        assertEquals(7L, meter.sample(mapOf("a" to 4L, "b" to 211L)))
        assertNull(meter.sample(emptyMap()))
    }

    @Test fun optionalFieldsKeepMeasuredZeroDistinctFromUnknown() {
        val s = CatMediaSample(CatRole.BROADCASTER, false, 50, 167.0, 110.0, 7.0, 0.0,
            73, 2, "MODE_NORMAL", "built_in_mic", "speaker", 48000, "wifi", 0L, null)
        val json = s.toJson()
        for (key in listOf("tx_target_kbps", "network_state", "ns_enabled", "concealed_samples")) assertFalse(json.has(key))
        s.txTargetKbps = 96
        s.networkState = "strained"
        s.nsEnabled = false
        s.concealedSamples = 0L
        val out = s.toJson()
        assertEquals(96, out.getInt("tx_target_kbps"))
        assertEquals(167.0, out.getDouble("tx_bitrate_kbps"), .001)
        assertEquals("strained", out.getString("network_state"))
        assertFalse(out.getBoolean("ns_enabled"))
        assertEquals(0L, out.getLong("concealed_samples"))
    }
}
