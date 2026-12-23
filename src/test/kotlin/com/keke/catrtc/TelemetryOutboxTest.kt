package com.keke.catrtc

import com.keke.catrtc.network.TelemetryOutbox
import java.io.IOException
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

class TelemetryOutboxTest {
    @Test fun orderedRetryDoesNotDropTheFollowingSamples() = runBlocking {
        var now = 0L
        val box = TelemetryOutbox(this, { now }, { now += it })
        val attempts = mutableListOf<TelemetryOutbox.Delivery>()
        val started = CompletableDeferred<Unit>()
        val online = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        box.submit {
            attempts += it
            started.complete(Unit)
            online.await()
            when (it.attempt) {
                1 -> throw IOException()
                2 -> throw TelemetryOutbox.HttpFailure(503)
                3 -> throw TelemetryOutbox.HttpFailure(429)
            }
        }
        withTimeout(2000) { started.await() }
        box.submit { attempts += it; throw TelemetryOutbox.HttpFailure(403) }
        box.submit { attempts += it; done.complete(Unit) }
        online.complete(Unit)
        box.finish()
        withTimeout(2000) { done.await() }
        assertEquals(listOf(1,2,3,4,1,1), attempts.map { it.attempt })
        assertEquals(1, attempts.take(4).map { it.sampledAtMs }.distinct().size)
        assertFalse(attempts.first().replayed)
        assertTrue(attempts.drop(1).all { it.replayed })
    }

    @Test fun stalledTransportExpiresOnlyOldData() = runBlocking {
        var now = 0L
        val box = TelemetryOutbox(this, { now }, { now += it })
        val gate = CompletableDeferred<Unit>()
        val waiting = CompletableDeferred<Unit>()
        val done = CompletableDeferred<Unit>()
        var old = 0
        box.submit { old++; waiting.complete(Unit); gate.await(); throw IOException() }
        withTimeout(2000) { waiting.await() }
        box.submit { old++ }
        now += 46_000
        box.submit { done.complete(Unit) }
        box.finish()
        gate.complete(Unit)
        withTimeout(2000) { done.await() }
        assertEquals(1, old)
    }

    @Test fun extremeSenderPressureDoesNotChangeTheProfileOrRecoverOnRttAlone() {
        val b = AudioBudget(CatAudioProfile.MUSIC_STEREO)
        assertNull(b.observe(null, 0.0, null, 510))
        assertEquals("poor", b.observe(null, 128.0, null, 510))
        assertEquals(64, b.kbps)
        repeat(12) { b.observe(UplinkReport("mic", 1e6*(it+1), null, null, 5)) }
        assertEquals(64, b.kbps)
        val c = AudioBudget(CatAudioProfile.STUDIO_DIRECT)
        assertEquals("poor", c.observe(null, 100.0, 40.0))
        assertEquals(96, c.kbps)
    }
}
