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

    fun observe(report: UplinkReport?): String? {
        if (report == null || !report.timestampUs.isFinite() || report.timestampUs <= startedUs) return null
        val loss = report.lossPct?.takeIf { it in 0.0..100.0 }
        val rtt = report.rttMs?.takeIf { it >= 0 }
        if (loss == null && rtt == null) return null
        val prior = last
        if (prior != null && prior.stream == report.stream) {
            if (report.timestampUs <= prior.timestampUs) return null
            // On builds where a poll has its own timestamp, the monotonic
            // round-trip count also guards against repeated receiver reports.
            if (report.measurements != null && prior.measurements != null &&
                report.measurements > 0 && report.measurements == prior.measurements) return null
            if (report.timestampUs - prior.timestampUs > 10_000_000.0) {
                strained = 0
                healthy = 0
            }
        } else {
            level = 0
            strained = 0
            healthy = 0
        }
        last = report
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
                if (++healthy >= 6) {
                    level = maxOf(0, level - 1)
                    healthy = 0
                }
            }
            // A low RTT alone is not evidence of zero loss.
            else -> return null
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
