package com.keke.catrtc

import org.junit.Assert.*
import org.junit.Test

class RetransmissionBudgetTest {
    private val budget = AudioBudget(CatAudioProfile.MUSIC_STEREO)
    private fun report(n: Int) = UplinkReport("sender", n * 1_000_000.0, n.toLong(), 0.0, 5)

    @Test fun retransmitWindowsCanLowerWithoutNewRtcpButNeverRecoverAlone() {
        assertNull(budget.observe(null, 100.0, 18.0))
        assertEquals("strained", budget.observe(null, 100.0, 25.0))
        assertEquals("poor", budget.observe(null, 100.0, 25.0))
        for (i in 1..8) assertEquals("poor", budget.observe(report(i), 100.0, 8.0))
        repeat(8) { assertNull(budget.observe(report(8), 100.0, 0.0)) }
        assertFalse(budget.freshFeedback)
        for (i in 9..13) assertEquals("poor", budget.observe(report(i), 100.0, 7.99))
        assertEquals("strained", budget.observe(report(14), 100.0, 0.0))
        for (i in 15..21) assertEquals("strained", budget.observe(report(i), 100.0, 8.0))
        for (i in 22..26) assertEquals("strained", budget.observe(report(i)))
        assertEquals("good", budget.observe(report(27)))
    }

    @Test fun tinyOrInvalidWindowsCannotDrivePressure() {
        repeat(3) { assertNull(budget.observe(null, 15.99, 15.0)) }
        assertNull(budget.observe(null, 16.0, 4.0))
        assertNull(budget.observe(null, 16.0, 17.0))
        assertNull(budget.observe(null, 16.0, 4.0))
        assertNull(budget.observe(null, null, 4.0))
        assertEquals(128, budget.kbps)
        assertEquals("good", budget.observe(report(1), 16.0, 4.0))
        assertEquals("poor", budget.observe(report(1), 16.0, 4.0))
        assertFalse(budget.freshFeedback)
        assertEquals(64, budget.kbps)
    }
}
