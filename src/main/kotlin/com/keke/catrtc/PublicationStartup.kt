package com.keke.catrtc

import livekit.org.webrtc.RTCStats

/** Main-thread state for one call. A published track and a working recorder do not prove RTP started. */
internal class PublicationStartup {
    enum class Action { REAUTHORIZE, EXHAUSTED }

    private var startedMs: Long? = null
    private var startedUs = 0.0
    private var previous: RTCStats? = null
    private var retries = 0
    private var retryAfter = 0L
    private var observations = 0

    fun start(nowMs: Long, epochUs: Double) {
        startedMs = nowMs
        startedUs = epochUs
        previous = null
        observations = 0
        retryAfter = nowMs + TIMEOUT_MS
    }

    fun stop(resetRetries: Boolean = true) {
        startedMs = null
        previous = null
        if (resetRetries) retries = 0
    }

    fun waiting(nowMs: Long): Long? = startedMs?.let { (nowMs - it).coerceAtLeast(0) }

    // The sender and its cumulative counters can survive mute/unmute. Only a delta from
    // this publication, on one scoped audio sender, confirms that packets are flowing.
    fun observe(sender: RTCStats?) {
        if (startedMs == null) return
        observations++
        if (sender == null || !sender.timestampUs.isFinite() || sender.timestampUs <= startedUs ||
            sender.type != "outbound-rtp" || sender.members["active"] == false ||
            (sender.members["kind"] ?: sender.members["mediaType"]) != "audio") return
        val ssrc = (sender.members["ssrc"] as? Number)?.toLong() ?: return
        val count = (sender.members["packetsSent"] as? Number)?.toLong() ?: return
        if (count < 0) return
        val last = previous
        if (last != null && sender.timestampUs <= last.timestampUs) return
        previous = sender
        if (last != null && sender.id == last.id && (last.members["ssrc"] as? Number)?.toLong() == ssrc &&
            count > (last.members["packetsSent"] as Number).toLong()) stop()
    }

    fun next(nowMs: Long): Action? {
        if (startedMs == null || observations < 3 || nowMs < retryAfter) return null
        retryAfter = nowMs + TIMEOUT_MS
        if (retries >= 2) return Action.EXHAUSTED
        retries++
        return Action.REAUTHORIZE
    }

    private companion object { const val TIMEOUT_MS = 5_000L }
}
