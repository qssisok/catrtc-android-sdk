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

    private val absent = SenderReading(emptyList())
    private fun sample(muted: Boolean = false, network: String? = "wifi", rtt: Int? = null,
                       health: String = "healthy", captureGap: Long? = 40) =
        CatMediaSample(CatRole.BROADCASTER, muted, 0, null, null, null, null, rtt, null,
            "MODE_NORMAL", null, null, 48000, network, 0, null).also {
            it.continuity = AudioContinuity.Sample(captureGap, 70, 1, 0, 0, health)
            it.captureLevel = 0 // amplitude must have no bearing on lack of packets
        }

    private fun checkWindow(ms: Long, pending: Boolean = true, reading: SenderReading = absent,
                            frame: CatMediaSample = sample()): Action? {
        val eligible = p.shouldCheck(reading, frame)
        p.observe(reading.sender)
        return p.next(ms, eligible && pending)
    }

    @Test fun previousStalledWindowsRequirePostGrantConfirmation() {
        p.start(0, 100.0, true)
        assertNull(checkWindow(518))
        assertEquals(Action.VERIFY_RESEAT, checkWindow(1525))
        assertFalse(p.confirmReseat(absent, false))
        assertFalse(p.confirmReseat(SenderReading(null), true))
        assertFalse(p.confirmReseat(SenderReading(listOf(sender(120, 1))), true))
        assertTrue(p.confirmReseat(absent, true))
        assertFalse(p.confirmReseat(absent, true))
        p.stop(resetRetries = false)
        p.start(2_000, 300.0)
        repeat(3) { assertNull(checkWindow(2_100L + it * 1000)) }
        assertEquals(Action.REAUTHORIZE, checkWindow(7_000))
        p.stop(resetRetries = false)
        p.start(8_000, 600.0)
        repeat(3) { assertNull(checkWindow(8_100L + it * 1000)) }
        assertEquals(Action.EXHAUSTED, checkWindow(13_000))
    }

    @Test fun stopAndReplacementInvalidateLateTicketAndCannotShortenTheNextStart() {
        p.start(0, 100.0, true)
        assertNull(checkWindow(510))
        assertEquals(Action.VERIFY_RESEAT, checkWindow(1510))
        p.stop()
        assertFalse(p.confirmReseat(absent, true))
        p.start(1515, 200.0)
        assertFalse(p.confirmReseat(absent, true))
        assertNull(checkWindow(2015))
        assertNull(checkWindow(3015))
    }

    @Test fun packetsOrAStableWindowWhileFetchingASeatTicketCancelTheRejoin() {
        p.start(0, 100.0, true)
        assertNull(checkWindow(510))
        assertEquals(Action.VERIFY_RESEAT, checkWindow(1510))
        assertNull(checkWindow(2510, pending = false))
        assertFalse(p.confirmReseat(absent, true))
        assertNull(checkWindow(3510))
        assertNull(checkWindow(4510, reading = SenderReading(listOf(sender(120, 2)))))
        assertFalse(p.confirmReseat(absent, true))
    }

    @Test fun firstMicNormalMuteActiveSenderAndResolvedOfferStayOnSameConnection() {
        p.start(0, 100.0)
        assertNull(checkWindow(518))
        assertNull(checkWindow(1525))
        p.start(0, 100.0, true)
        assertNull(checkWindow(518))
        assertNull(checkWindow(1525, pending = false))
        assertNull(checkWindow(2525, reading = SenderReading(listOf(sender(120, 24)))))
        assertNull(checkWindow(3525))
        assertNull(checkWindow(4525))
        assertNull(checkWindow(5000, reading = SenderReading(listOf(sender(140, 55)))))
        assertNull(p.waiting(5100))
    }

    @Test fun missingStatsDelayedPcmAndDisconnectedWindowsNeverAccelerateRecovery() {
        p.start(0, 100.0, true)
        assertFalse(p.shouldCheck(SenderReading(null), sample()))
        assertFalse(p.shouldCheck(SenderReading(listOf(sender(90, 0))), sample()))
        assertFalse(p.shouldCheck(SenderReading(listOf(sender(120, 0), sender(120, 0, 2))), sample()))
        assertFalse(p.shouldCheck(SenderReading(listOf(sender(120, 12))), sample()))
        assertTrue(p.shouldCheck(SenderReading(listOf(sender(120, 0))), sample()))
        for (frame in listOf(sample(true), sample(network = null), sample(rtt = 500),
            sample(health = "scheduler_late"), sample(captureGap = null), sample(captureGap = 331),
            sample().also { it.networkState = "poor" }, sample().also { it.captureLevel = null })) {
            assertFalse(p.shouldCheck(absent, frame))
        }
        assertNull(checkWindow(490))
        assertNull(checkWindow(1499))
        assertNull(checkWindow(2500, reading = SenderReading(null)))
        assertNull(checkWindow(3500))
        assertEquals(Action.VERIFY_RESEAT, checkWindow(4500))
        assertEquals(Action.REAUTHORIZE, checkWindow(5500))
    }

    @Test fun telemetryOmitsMissingAndConfirmedWaits() {
        val sample = CatMediaSample(CatRole.BROADCASTER, false, 0, null, null, null, null,
            null, null, "MODE_NORMAL", null, null, 48000, null, 0, null)
        assertFalse(sample.toJson().has("publish_wait_ms"))
        sample.publishWaitMs = 5360L
        assertEquals(5360L, sample.toJson().getLong("publish_wait_ms"))
    }
}
