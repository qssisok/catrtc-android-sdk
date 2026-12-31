package com.keke.catrtc

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

class RoomSpeechMonitorTest {
    // LiveKit delivers 10 ms of float PCM to each processor and PCM16 to AudioTrackSink.
    private val monitor = RoomSpeechMonitor().apply {
        render.initializeAudioProcessing(32000, 1)
        post.initializeAudioProcessing(48000, 1)
        start(useAec = true)
    }

    private fun tone(t: Double) = 7200 * sin(2 * PI * 660 * t)
    private fun echo(t: Double) = tone(t - 0.0373) * 0.25
    private fun speech(t: Double) = 1850 * sin(2 * PI * 290 * t) + 950 * cos(2 * PI * 1390 * t)

    // The sender replays 6.6 cycles every 10 ms. Shift the playout boundary
    // into the middle of a processor block so the phase jump is observable.
    private fun repeatedTone(t: Double): Double {
        val cycle = (t + 0.00413) / 0.01
        return tone((cycle - floor(cycle)) * 0.01)
    }
    private fun repeatedEcho(t: Double) = repeatedTone(t - 0.0373) * 0.25

    private fun voicedGlide(t: Double): Double {
        val phase = 2 * PI * (138 * t + 21 * t * t)
        val envelope = 0.85 + 0.15 * sin(2 * PI * 3.7 * t)
        return envelope * (1800 * sin(phase) + 1250 * sin(2 * phase) + 600 * cos(8 * phase))
    }

    private fun render(frame: Int, signal: (Double) -> Double = ::tone) {
        val pcm = ByteBuffer.allocateDirect(320 * 4).order(ByteOrder.nativeOrder())
        repeat(320) { pcm.putFloat(it * 4, signal(frame * 0.01 + it / 32000.0).toFloat()) }
        monitor.render.processAudio(2, 320, pcm)
    }

    private fun capture(frame: Int, signal: (Double) -> Double) {
        val pcm = ByteBuffer.allocate(480 * 2).order(ByteOrder.nativeOrder())
        repeat(480) { pcm.putShort(it * 2, signal(frame * 0.01 + it / 48000.0).roundToInt().toShort()) }
        monitor.input.onData(pcm, 16, 48000, 1, 480, frame * 10L)
        assertEquals(0, pcm.position())
    }

    private fun post(samples: FloatArray = FloatArray(480)): FloatArray {
        val pcm = ByteBuffer.allocateDirect(8 + 480 * 4).order(ByteOrder.nativeOrder())
        pcm.position(8)
        pcm.asFloatBuffer().put(samples)
        pcm.order(ByteOrder.BIG_ENDIAN)
        monitor.post.processAudio(3, 480, pcm)
        assertEquals(ByteOrder.BIG_ENDIAN, pcm.order())
        assertEquals(8, pcm.position())
        return FloatArray(480).also { pcm.order(ByteOrder.nativeOrder()).asFloatBuffer().get(it) }
    }

    private fun doubleTalk(frame: Int): FloatArray {
        render(frame)
        capture(frame) { t -> speech(t) + echo(t) }
        return post()
    }

    @Test
    fun repeatedUnmutePreservesHistoryButMuteAndAecChangeClearIt() {
        repeat(40) { doubleTalk(it) }
        monitor.start(useAec = true)
        assertTrue(monitor.take().correctedFrames > 0)

        repeat(40) { doubleTalk(it) }
        monitor.start(useAec = false)
        assertNull(monitor.take().level)
        monitor.start(useAec = true)
        repeat(40) { doubleTalk(it) }
        monitor.stop()
        monitor.start(useAec = true)
        assertEquals(0, monitor.take().correctedFrames)
        assertArrayEquals(FloatArray(480), post(), 0f)
    }

    @Test
    fun sustainedSuppressionRecoversNearSpeechAndRejectsBothPhasesOfTheRenderTone() {
        repeat(5) { assertArrayEquals(FloatArray(480), doubleTalk(it), 0f) }
        repeat(40) { doubleTalk(it + 5) }
        val result = doubleTalk(45)
        var energy = 0.0
        var near = 0.0
        var match = 0.0
        var sine = 0.0
        var cosine = 0.0
        for (i in result.indices) {
            val t = 0.45 + i / 48000.0
            val y = result[i].toDouble()
            energy += y * y
            near += speech(t) * speech(t)
            match += speech(t) * y
            sine += sin(2 * PI * 660 * t) * y
            cosine += cos(2 * PI * 660 * t) * y
        }
        assertTrue("near speech must remain audible", energy > near * 0.4)
        assertTrue("waveform correlation", match > 0.97 * sqrt(energy * near))
        assertTrue("render leakage", 2 * (sine * sine + cosine * cosine) < 0.001 * energy * 480)
        val reading = monitor.take()
        assertTrue(reading.correctedFrames > 0)
        assertTrue(requireNotNull(reading.level) > 0)
        assertEquals(true, reading.echo)
        assertNull(monitor.take().level)
        assertEquals(0, monitor.take().correctedFrames)
    }

    @Test
    fun delayedPureEchoDoesNotReopenTheMicEvenAfterARecovery() {
        repeat(40) { doubleTalk(it) }
        assertTrue(monitor.take().correctedFrames > 0)
        repeat(48) { frame ->
            render(frame)
            capture(frame) { t -> tone(t - 0.0373 - frame * 0.0002) * 0.25 }
            assertArrayEquals(FloatArray(480), post(), 0f)
        }
        val sample = monitor.take()
        assertEquals(0, sample.correctedFrames)
        assertEquals(0, requireNotNull(sample.level))
    }

    @Test
    fun repeatingTenMillisecondBlockWithPhaseJumpDoesNotLeakDelayedEcho() {
        repeat(100) { frame ->
            render(frame, ::repeatedTone)
            capture(frame, ::repeatedEcho)
            assertArrayEquals(FloatArray(480), post(), 0f)
        }
        val reading = monitor.take()
        assertEquals(0, reading.correctedFrames)
        assertEquals(0, requireNotNull(reading.level))
    }

    @Test
    fun movingEchoPathDoesNotTriggerRecovery() {
        repeat(100) { frame ->
            render(frame, ::repeatedTone)
            capture(frame) { t -> repeatedEcho(t - frame * 2.0 / 48000) }
            assertArrayEquals(FloatArray(480), post(), 0f)
        }
        assertEquals(0, monitor.take().correctedFrames)
    }

    @Test
    fun repeatingTenMillisecondBlockWithPhaseJumpRecoversNonPeriodicNearSpeech() {
        var energy = 0.0
        var nearEnergy = 0.0
        var echoEnergy = 0.0
        var match = 0.0
        var leakage = 0.0
        repeat(100) { frame ->
            render(frame, ::repeatedTone)
            capture(frame) { t -> repeatedEcho(t) + voicedGlide(t) }
            val result = post()
            if (frame < 40) return@repeat // Allow the echo estimate to settle.
            for (i in result.indices) {
                val t = frame * 0.01 + i / 48000.0
                val near = voicedGlide(t)
                val echo = repeatedEcho(t)
                val y = result[i].toDouble()
                energy += y * y
                nearEnergy += near * near
                echoEnergy += echo * echo
                match += y * near
                leakage += y * echo
            }
        }
        assertTrue("sustained near speech", energy > 0.15 * nearEnergy)
        assertTrue("near speech correlation", match > 0.55 * sqrt(energy * nearEnergy))
        assertTrue("delayed echo leakage", leakage * leakage < 0.02 * energy * echoEnergy)
        assertTrue(monitor.take().correctedFrames > 0)
    }

    @Test
    fun noReferenceBroadbandPlaybackAndDisabledAecCannotTriggerRecovery() {
        repeat(40) { frame ->
            capture(frame, ::speech)
            assertArrayEquals(FloatArray(480), post(), 0f)
        }
        repeat(40) { frame ->
            render(frame) { t -> tone(t) + 5800 * sin(2 * PI * 1720 * t) }
            capture(frame, ::speech)
            assertArrayEquals(FloatArray(480), post(), 0f)
        }
        assertEquals(0, monitor.take().correctedFrames)
        monitor.start(useAec = false)
        repeat(40) { assertArrayEquals(FloatArray(480), doubleTalk(it), 0f) }
        assertEquals(false, monitor.take().echo)
    }

    @Test
    fun healthyPostAecSpeechIsBitExactIncludingAfterRecovery() {
        repeat(40) { doubleTalk(it) }
        assertTrue(monitor.take().correctedFrames > 0)
        repeat(20) { frame ->
            render(frame)
            capture(frame) { t -> speech(t) + echo(t) }
            val healthy = FloatArray(480) { speech(frame * 0.01 + it / 48000.0).toFloat() }
            assertArrayEquals(healthy, post(healthy), 0f)
        }
        assertEquals(0, monitor.take().correctedFrames)
    }

    @Test
    fun captureIsConsumedOnceAndMuteClearsPendingDataAndEvidence() {
        repeat(40) { doubleTalk(it) }
        assertTrue(monitor.take().correctedFrames > 0)
        assertArrayEquals(FloatArray(480), post(), 0f)
        repeat(40) { doubleTalk(it) }
        capture(40, ::speech)
        monitor.stop()
        repeat(20) { assertArrayEquals(FloatArray(480), doubleTalk(it), 0f) }
        val stopped = monitor.take()
        assertNull(stopped.level)
        assertNull(stopped.echo)
        assertEquals(0, stopped.correctedFrames)
        monitor.start(useAec = true)
        repeat(30) { frame ->
            render(frame)
            assertArrayEquals(FloatArray(480), post(), 0f)
        }
        assertArrayEquals(FloatArray(480), doubleTalk(30), 0f)
        assertEquals(0, monitor.take().correctedFrames)
    }
}
