package com.keke.catrtc

import kotlin.math.roundToInt

/** Each NetEq cumulative delay is seconds summed across emitted audio samples. */
internal class ReceiveWindow {
    data class Counters(
        val emitted: Long?, val delay: Double?, val target: Double?, val nacks: Long?
    )
    data class Reading(val bufferMs: Int?, val targetMs: Int?, val nacks: Long?)

    private var previous = emptyMap<String, Counters>()
    fun sample(now: Map<String, Counters>): Reading {
        val prior = previous
        previous = now
        if (now.isEmpty() || now.keys != prior.keys) return Reading(null, null, null)
        var count = 0L
        var delay = 0.0
        var target = 0.0
        var nacks: Long? = 0L
        for ((id, end) in now) {
            val start = prior.getValue(id)
            val reports = delta(start.nacks, end.nacks)
            nacks = if (reports != null && nacks != null && reports <= Long.MAX_VALUE - nacks)
                nacks + reports else null
            val emitted = delta(start.emitted, end.emitted)
            if (emitted == null || emitted > Long.MAX_VALUE - count) {
                // Never average only the subset of receivers with live counters.
                delay = Double.NaN
                target = Double.NaN
            } else if (emitted > 0) {
                count += emitted
                delay += duration(start.delay, end.delay)
                target += duration(start.target, end.target)
            }
        }
        fun mean(seconds: Double): Int? = (1000.0 * seconds / count)
            .takeIf { count > 0 && it.isFinite() && it in 0.0..Int.MAX_VALUE.toDouble() }?.roundToInt()
        return Reading(mean(delay), mean(target), nacks)
    }

    private fun duration(start: Double?, end: Double?): Double =
        if (start != null && end != null && start.isFinite() && end.isFinite() &&
            start >= 0 && end >= start) end - start else Double.NaN

    private fun delta(start: Long?, end: Long?): Long? =
        if (start != null && end != null && start >= 0 && end >= start) end - start else null
}

/** Publishes no estimate when WebRTC has no counted retransmitted bytes. */
internal class RetransmitWindow {
    private data class Point(val stream: String, val us: Double, val bytes: Long)
    private var previous: Point? = null

    fun sample(stream: String?, us: Double?, bytes: Long?): Double? {
        val last = previous
        previous = if (stream != null && us != null && us.isFinite() && us > 0 &&
            bytes != null && bytes >= 0) Point(stream, us, bytes) else null
        val point = previous ?: return null
        if (last == null || last.stream != point.stream || point.bytes < last.bytes) return null
        val dt = point.us - last.us
        if (dt <= 0 || dt >= 5_000_000) return null
        return ((point.bytes - last.bytes) * 8_000.0 / dt).takeIf { it.isFinite() }
    }
}
