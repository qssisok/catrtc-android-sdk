package com.keke.catrtc

import kotlin.math.*

/** One instance per capture channel. PCM16 units, 48 kHz, 10 ms.
 * Estimate sustained periodic content independently of the neural speech filter.
 * Only notch a persistent, loud, nearly pure tone on an open speaker route.
 * No PCM is retained outside the processor or sent to telemetry.
 */
internal class CatCaptureGuard {
    var musicDetected = false
        private set
    var feedbackSuppressed = false
        private set
    private var periodic = 0
    private var streak = 0
    private var frequency = 0.0
    private var initial = 0.0
    private var active = false
    private var z1 = 0.0
    private var z2 = 0.0

    fun reset() {
        periodic = 0
        musicDetected = false
        clearTone()
    }

    private fun clearTone() {
        streak = 0
        active = false
        feedbackSuppressed = false
        z1 = 0.0
        z2 = 0.0
    }

    // Reject DC and search for a repeated waveform between 1 and 6 ms.
    private fun repeats(x: FloatArray): Boolean {
        var best = 0.0
        for (lag in 48..288 step 4) {
            var xy = 0.0
            var xx = 0.0
            var yy = 0.0
            for (i in lag until 476 step 4) {
                val d = x[i - lag + 4].toDouble() - x[i - lag]
                val e = x[i + 4].toDouble() - x[i]
                xy += d * e
                xx += d * d
                yy += e * e
            }
            if (xy > 0 && xx * yy > 0) best = max(best, xy * xy / (xx * yy))
        }
        return best > .72
    }

    fun process(samples: FloatArray, speaker: Boolean) {
        if (samples.size < 480) { reset(); return }
        var power = 0.0
        var dot = 0.0
        for (i in 1 until 479) {
            val v = samples[i].toDouble()
            power += v * v
            dot += v * (samples[i - 1] + samples[i + 1])
        }
        val level = power / 478
        periodic = (periodic + if (level > 1600 && repeats(samples)) 1 else -3).coerceIn(0, 16)
        musicDetected = periodic >= 12
        if (!speaker || level < 350.0 * 350) { clearTone(); return }
        // For a sine x[n+1]+x[n-1] = 2 cos(w) x[n]. Check spectral purity
        // independently with a single Goertzel bin at the estimated frequency.
        val c = (dot / (2 * power)).coerceIn(-1.0, 1.0)
        val hz = acos(c) * 48000 / (2 * PI)
        if (hz !in 850.0..7600.0) { clearTone(); return }
        var u = 0.0
        var v = 0.0
        for (i in 0 until 480) {
            val next = samples[i] + 2 * c * u - v
            v = u
            u = next
        }
        if (2 * (u * u + v * v - 2 * c * u * v) < .93 * 480 * power) {
            clearTone()
            return
        }
        if (streak == 0 || abs(hz - frequency) > 32) {
            clearTone()
            frequency = hz
            initial = level
        }
        streak = min(streak + 1, 100)
        if (streak >= 6 && level > 2500.0 * 2500 &&
            (level > initial * 2 || (streak >= 12 && level > 7500.0 * 7500))) active = true
        if (!active) return
        // Narrow notch, shared gain on both components of the microphone signal.
        val r = .994
        val k = 2 * cos(2 * PI * frequency / 48000)
        for (i in 0 until 480) {
            val x = samples[i].toDouble()
            val y = r * x + z1
            z1 = r * k * (y - x) + z2
            z2 = r * (x - r * y)
            samples[i] = y.coerceIn(-32768.0, 32767.0).toFloat()
        }
        feedbackSuppressed = true
        musicDetected = false
        periodic = 0
    }
}
