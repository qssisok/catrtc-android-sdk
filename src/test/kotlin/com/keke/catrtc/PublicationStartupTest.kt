package com.keke.catrtc

import com.keke.catrtc.PublicationStartup.Action
import livekit.org.webrtc.RTCStats
import org.junit.Assert.*
import org.junit.Test

class PublicationStartupTest {
    private val p = PublicationStartup()
    private fun sender(t: Long, count: Long, stream: Long = 1, active: Boolean = true, id: String = "audio") =
        RTCStats(t, "outbound-rtp", id, mapOf("kind" to "audio", "active" to active, "ssrc" to stream, "packetsSent" to count))

    @Test fun noFirstPacketStartsLimitedReauthorizationEvenWithLivePCM() {
        repeat(3) { attempt ->
            p.start(10, 500.0)
            repeat(4) { p.observe(null) }
            assertNull(p.next(5009))
            assertEquals(5000L, p.waiting(5010))
            assertEquals(if (attempt < 2) Action.REAUTHORIZE else Action.EXHAUSTED, p.next(5010))
            assertNull(p.next(5011))
            p.stop(resetRetries = false)
        }
    }

    @Test fun requireFreshCounterDeltaOnSameActiveSender() {
        p.start(0, 100.0)
        p.observe(sender(100, 50))
        p.observe(sender(110, 90))
        p.observe(sender(120, 90))
        p.observe(sender(120, 91))
        p.observe(sender(130, 120, active = false))
        p.observe(sender(140, 400, stream = 2))
        p.observe(sender(150, 480, stream = 2, id = "new"))
        p.observe(sender(160, 0, stream = 2, id = "new"))
        assertEquals(999L, p.waiting(999))
        p.observe(sender(170, 1, stream = 2, id = "new"))
        assertNull(p.waiting(1000))
    }

    @Test fun republishOnSameTrackCannotReusePriorPackets() {
        p.start(0, 100.0)
        p.observe(sender(110, 500))
        p.stop()
        p.start(250, 300.0)
        p.observe(sender(250, 502))
        p.observe(sender(310, 550))
        assertEquals(750L, p.waiting(1000))
        p.observe(sender(320, 551))
        assertNull(p.waiting(2000))
    }

    @Test fun releaseAndLatePacketsCancelPendingRepair() {
        p.start(10, 100.0)
        repeat(3) { p.observe(sender(110L + it, 100)) }
        assertEquals(Action.REAUTHORIZE, p.next(5010))
        p.observe(sender(150, 101))
        assertNull(p.waiting(5200))
        assertNull(p.next(10050))
        p.start(0, 100.0)
        p.stop()
        repeat(5) { p.observe(null) }
        assertNull(p.next(10050))
        assertNull(p.waiting(10050))
    }

    @Test fun schedulingDelayAloneDoesNotProveMissingPackets() {
        p.start(0, 100.0)
        p.observe(null)
        assertNull(p.next(90_000))
        p.observe(sender(120, 0))
        assertNull(p.next(91_000))
        p.observe(sender(130, 20))
        assertNull(p.next(92_000))
    }

    @Test fun telemetryOmitsMissingAndConfirmedWaits() {
        val sample = CatMediaSample(CatRole.BROADCASTER, false, 0, null, null, null, null,
            null, null, "MODE_NORMAL", null, null, 48000, null, 0, null)
        assertFalse(sample.toJson().has("publish_wait_ms"))
        sample.publishWaitMs = 5360L
        assertEquals(5360L, sample.toJson().getLong("publish_wait_ms"))
    }
}
