package com.keke.catrtc

import org.junit.Assert.*
import org.junit.Test

class NetworkMeasurementsTest {
    private fun row(n: Long, delay: Double?, target: Double?, reports: Long?) =
        ReceiveWindow.Counters(n, delay, target, reports)

    @Test fun weightedNetEqDelayIsADeltaAcrossAllReceivers() {
        val window = ReceiveWindow()
        assertEquals(ReceiveWindow.Reading(null, null, null),
            window.sample(mapOf("A" to row(300, 20.0, 40.0, 10), "B" to row(100, 12.0, 5.0, 0))))
        // A emits 100 samples with 10 ms delay, B emits 300 with 50 ms delay.
        assertEquals(ReceiveWindow.Reading(40, 33, 6L),
            window.sample(mapOf("B" to row(400, 27.0, 17.0, 5), "A" to row(400, 21.0, 41.0, 11))))
        assertEquals(ReceiveWindow.Reading(null, null, 0L),
            window.sample(mapOf("A" to row(400, 21.0, 41.0, 11), "B" to row(400, 27.0, 17.0, 5))))
        assertEquals(ReceiveWindow.Reading(null, null, null),
            window.sample(mapOf("C" to row(700, 110.0, 140.0, 0))))
        assertEquals(ReceiveWindow.Reading(0, 0, 0L),
            window.sample(mapOf("C" to row(800, 110.0, 140.0, 0))))
    }

    @Test fun resetAndUnsupportedCountersAreNotZeroMeasurements() {
        val window = ReceiveWindow()
        fun next(n: Long, d: Double, t: Double?, k: Long?) = window.sample(mapOf("stream" to row(n,d,t,k)))
        next(100, 15.0, null, 9)
        assertEquals(ReceiveWindow.Reading(10, null, 1L), next(200, 16.0, null, 10))
        assertEquals(ReceiveWindow.Reading(null, null, null), next(1, 0.0, 0.0, 0))
        assertEquals(ReceiveWindow.Reading(null, 20, null), next(101, Double.NaN, 2.0, null))
        assertEquals(ReceiveWindow.Reading(null, null, null), next(201, 1.0, 0.0, 1))
        assertEquals(ReceiveWindow.Reading(null, null, null), window.sample(emptyMap()))
    }

    @Test fun retransmissionRateUsesOnlyMeasuredBytesAndExpiresWithTheSender() {
        val w = RetransmitWindow()
        assertNull(w.sample("tx", 1_000_000.0, 1000))
        assertEquals(16.0, w.sample("tx", 1_500_000.0, 2000)!!, .001)
        assertEquals(0.0, w.sample("tx", 2_500_000.0, 2000)!!, .001)
        assertNull(w.sample("tx", 3_500_000.0, 1))
        assertNull(w.sample("other", 4_000_000.0, 15000))
        assertNull(w.sample("other", 5_000_000.0, null))
        assertNull(w.sample("other", 6_000_000.0, 15001))
        assertNull(w.sample("other", 12_000_000.0, 15002))
        assertNull(w.sample("other", 0.0, 15003))
    }

    @Test fun wireKeepsRealFalseAndZeroAndOmitsUnsupportedMeasurements() {
        val s = CatMediaSample(CatRole.BROADCASTER, false, 50, 145.0, 142.0, null, null, 7, 2,
            "MODE_NORMAL", "built_in_mic", "speaker", 48000, "wifi", 0L, null)
        val keys = listOf("jitter_buffer_ms", "jitter_target_ms", "tx_retransmit_kbps", "rx_nack_count", "neural_ns_enabled")
        assertTrue(keys.none { s.toJson().has(it) })
        s.jitterBufferMs = 29
        s.jitterTargetMs = 37
        s.txRetransmitKbps = 0.0
        s.rxNackCount = 0
        s.neuralNsEnabled = false
        val json = s.toJson()
        assertEquals(29,json.getInt(keys[0]))
        assertEquals(37,json.getInt(keys[1]))
        assertEquals(0.0,json.getDouble(keys[2]),.001)
        assertEquals(0L,json.getLong(keys[3]))
        assertFalse(json.getBoolean(keys[4]))
    }
}
