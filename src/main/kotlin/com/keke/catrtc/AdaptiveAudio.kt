package com.keke.catrtc

/** Only remote-inbound RTP stats for our currently active audio sender. */
internal data class UplinkReport(
    val stream: String, val timestampUs: Double, val measurements: Long?,
    val lossPct: Double?, val rttMs: Int?
)

internal val CatAudioProfile.ceilingKbps: Int
    get() = when (this) {
        CatAudioProfile.VOICE_CHAT -> 48
        CatAudioProfile.MUSIC_STEREO -> 128
        CatAudioProfile.STUDIO_DIRECT -> 192
    }

/** One controller per publication. Polling the same RTCP report is not new evidence. */
internal class AudioBudget(
    private val profile: CatAudioProfile,
    val startedUs: Double = 0.0
) {
    val retransmissions = RetransmitWindow()
    private var last: UplinkReport? = null
    private var level = 0
    private var strained = 0
    private var healthy = 0
    val kbps get() = profile.ceilingKbps * (4 - level) / 4

    private var moderateRtx = 0
    private var severeRtx = 0
    private var guarded = false
    var freshFeedback = false
        private set

    private fun accept(report: UplinkReport): Boolean {
        if (!report.timestampUs.isFinite() || report.timestampUs <= startedUs) return false
        if (report.lossPct?.let { it in 0.0..100.0 } != true && (report.rttMs ?: -1) < 0) return false
        val prior = last
        if (prior != null && prior.stream == report.stream) {
            if (report.timestampUs <= prior.timestampUs) return false
            if (report.measurements != null && prior.measurements != null &&
                report.measurements > 0 && report.measurements <= prior.measurements) return false
            if (report.timestampUs - prior.timestampUs > 10_000_000.0) {
                strained = 0
                healthy = 0
            }
        } else if (prior != null) {
            level = 0
            strained = 0
            healthy = 0
            moderateRtx = 0
            severeRtx = 0
            guarded = false
        }
        last = report
        return true
    }

    fun observe(report: UplinkReport?, txKbps: Double? = null, retransmitKbps: Double? = null,
                senderIceRttMs: Int? = null): String? {
        freshFeedback = report != null && accept(report)
        // Both byte deltas must belong to the same active outbound SSRC and time window.
        // They can advance even when the remote RTCP report is unchanged.
        val ratio = if (txKbps != null && txKbps.isFinite() && txKbps >= 16 &&
            retransmitKbps != null && retransmitKbps in 0.0..txKbps) retransmitKbps / txKbps else null
        moderateRtx = if (ratio != null && ratio >= 0.18) moderateRtx + 1 else 0
        severeRtx = if (ratio != null && ratio >= 0.25) severeRtx + 1 else 0
        val pressure = when {
            ratio != null && ratio >= 0.4 -> 2
            txKbps != null && txKbps.isFinite() && txKbps > 0 && senderIceRttMs != null && senderIceRttMs >= 500 -> 2
            severeRtx >= 2 -> 2
            moderateRtx >= 2 -> 1
            else -> 0
        }
        if (pressure > 0) {
            guarded = true
            level = maxOf(level, pressure)
        }
        val hold = guarded && ratio != null && ratio >= 0.08
        if (hold || pressure > 0) healthy = 0
        val loss = report?.lossPct?.takeIf { freshFeedback && it in 0.0..100.0 }
        val rtt = report?.rttMs?.takeIf { freshFeedback && it >= 0 }
        when {
            (loss ?: -1.0) >= 10.0 || (rtt ?: -1) >= 500 -> {
                level = 2
                strained = 0
                healthy = 0
            }
            (loss ?: -1.0) >= 3.0 || (rtt ?: -1) >= 250 -> {
                healthy = 0
                if (++strained >= 2) level = maxOf(1, level)
            }
            loss != null -> {
                strained = 0
                if (!hold && pressure == 0 && ++healthy >= 6) {
                    level = maxOf(0, level - 1)
                    if (level == 0) guarded = false
                    healthy = 0
                }
            }
            // A low RTT alone is not evidence of zero loss.
            pressure == 0 -> return null
        }
        return when (level) { 0 -> "good"; 1 -> "strained"; else -> "poor" }
    }
}

/** Aggregate actual inbound PLC sample deltas. Reject partial/reset windows. */
internal class ConcealmentWindow {
    private var previous = emptyMap<String, Long?>()
    fun sample(current: Map<String, Long?>): Long? {
        val before = previous
        previous = current
        if (current.isEmpty() || before.keys != current.keys) return null
        var sum = 0L
        for ((stream, total) in current) {
            val prior = before[stream] ?: return null
            if (total == null || total < prior || prior < 0 || total - prior > Long.MAX_VALUE - sum) return null
            sum += total - prior
        }
        return sum
    }
}
