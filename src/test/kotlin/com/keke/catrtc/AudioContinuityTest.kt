package com.keke.catrtc

import com.keke.catrtc.AudioContinuity.Side.CAPTURE
import com.keke.catrtc.AudioContinuity.Side.PLAYOUT
import org.junit.Assert.*
import org.junit.Test

class AudioContinuityTest {
    private var now = 0L
    private val monitor = AudioContinuity { now }
    private val frame = monitor.source()
    private fun tick(capture: Boolean = true, playout: Boolean = false): AudioContinuity.Side? {
        now += 100
        return monitor.tick(capture, playout)
    }

    @Test fun disarmedLanesUnknownAndZeroAmplitudeStillAdvances() {
        repeat(60) { assertNull(tick(false)); frame(CAPTURE); frame(PLAYOUT) }
        val disabled = monitor.take()
        assertNull(disabled.captureGapMs)
        assertNull(disabled.playoutGapMs)
        assertEquals(0L, disabled.schedulerGapMs)
        tick()
        repeat(800) {
            now += 10
            frame(CAPTURE)
            if (it % 10 == 9) assertNull(monitor.tick(true, false))
        }
        assertEquals(10L, monitor.take().captureGapMs)
        assertEquals("healthy", monitor.take().health)
    }

    @Test fun recheckRequiresALiveCaptureAndHealthyScheduler() {
        tick()
        assertFalse(monitor.captureSteady())
        frame(CAPTURE)
        assertTrue(monitor.captureSteady())
        repeat(3) { tick() }
        assertFalse(monitor.captureSteady())
        frame(CAPTURE)
        assertTrue(monitor.captureSteady())
        now += 500
        frame(CAPTURE)
        assertFalse(monitor.captureSteady())
        monitor.disconnected()
        assertFalse(monitor.captureSteady())
    }

    @Test fun connectionSetupIsNotSchedulerLag() {
        now += 5_000
        monitor.start()
        tick()
        assertEquals(0L, monitor.take().schedulerGapMs)
    }

    @Test fun schedulerPauseCannotCauseDeviceReset() {
        tick(true, true)
        frame(CAPTURE)
        frame(PLAYOUT)
        now += 1_150
        assertNull(tick(true, true))
        val sample = monitor.take()
        assertEquals(1_150L, sample.schedulerGapMs)
        assertEquals(1_250L, sample.captureGapMs)
        assertEquals("scheduler_late", sample.health)
        repeat(9) { assertNull(tick(true, true)) }
        frame(CAPTURE)
        frame(PLAYOUT)
        assertNull(tick(true, true))
        assertEquals(0L, monitor.take().captureRestarts)
    }

    @Test fun revokedPermissionOrFrameDuringAuthorizationCancelsRepair() {
        tick()
        frame(CAPTURE)
        repeat(7) { assertNull(tick()) }
        assertEquals(CAPTURE, tick())
        frame(CAPTURE)
        assertFalse(monitor.beginRepair(CAPTURE))
        repeat(8) { assertNull(tick()) } // rate limited
        tick(false)
        assertFalse(monitor.beginRepair(CAPTURE))
        val sample = monitor.take()
        assertEquals(0L, sample.captureRestarts)
    }

    @Test fun onlyNewExpectedCallbacksCanConfirmRepair() {
        tick(false, true)
        frame(PLAYOUT)
        repeat(7) { assertNull(tick(false, true)) }
        assertEquals(PLAYOUT, tick(false, true))
        assertTrue(monitor.beginRepair(PLAYOUT))
        val replacement = monitor.source()
        assertEquals("playout_stalled", monitor.take().health)
        repeat(5) { tick(false, false) }
        replacement(PLAYOUT)
        assertEquals(0L, monitor.take().playoutRestarts)
        tick(false, true)
        frame(PLAYOUT)
        replacement(CAPTURE)
        assertEquals(0L, monitor.take().playoutRestarts)
        repeat(3) { replacement(PLAYOUT) }
        val confirmed = monitor.take()
        assertEquals("recovering", confirmed.health)
        assertEquals(1L, confirmed.playoutRestarts)
        assertEquals(0L, confirmed.captureRestarts)
        assertEquals("healthy", monitor.take().health)
    }

    @Test fun missingFirstFrameHasGraceAndNetworkRecoveryDoesNotCount() {
        tick()
        repeat(24) { assertNull(tick()) }
        assertEquals(CAPTURE, tick())
        assertTrue(monitor.beginRepair(CAPTURE))
        monitor.disconnected()
        val replacement = monitor.source()
        tick()
        replacement(CAPTURE)
        assertEquals(0L, monitor.take().captureRestarts)
    }

    @Test fun wireOmitsUnavailableGapsInsteadOfSynthesizingZeros() {
        tick(true)
        frame(CAPTURE)
        now += 10
        frame(CAPTURE)
        val sample = CatMediaSample(CatRole.BROADCASTER, false, 0, null, null, null, null,
            null, null, "MODE_NORMAL", null, null, 48000, null, 0, null)
        assertFalse(sample.toJson().has("audio_health"))
        sample.continuity = monitor.take()
        val json = sample.toJson()
        assertEquals(10, json.getInt("capture_gap_ms"))
        assertFalse(json.has("playout_gap_ms"))
        assertEquals(0, json.getInt("scheduler_gap_ms"))
        assertEquals(0, json.getInt("capture_restarts"))
        assertEquals(0, json.getInt("playout_restarts"))
        assertEquals("healthy", json.getString("audio_health"))
    }
}
