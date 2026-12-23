package com.keke.catrtc

import livekit.org.webrtc.RTCStats

/** Main-thread state for one call. A published track and a working recorder do not prove RTP started. */
internal class PublicationStartup {
    enum class Action { VERIFY_RESEAT, REAUTHORIZE, EXHAUSTED }

    private var startedMs: Long? = null
    private var startedUs = 0.0
    private var previous: RTCStats? = null
    private var retries = 0
    private var retryAfter = 0L
    private var observations = 0

    private var reseat = false
    private var pendingWindows = 0
    private var verificationRequested = false

    fun start(nowMs: Long, epochUs: Double, reseated: Boolean = false) {
        reseat = reseated
        pendingWindows = 0
        verificationRequested = false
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
        // Even one non-zero sender sample rules out the accelerated no-RTP path.
        if (count > 0) reseat = false
        val last = previous
        if (last != null && sender.timestampUs <= last.timestampUs) return
        previous = sender
        if (last != null && sender.id == last.id && (last.members["ssrc"] as? Number)?.toLong() == ssrc &&
            count > (last.members["packetsSent"] as Number).toLong()) stop()
    }

    fun shouldCheck(reading: SenderReading, sample: CatMediaSample): Boolean =
        startedMs != null && reseat && retries == 0 && reading.noPacketsSince(startedUs) &&
            !sample.muted && sample.captureLevel != null && sample.audioHealth == "healthy" &&
            (sample.captureGapMs ?: Long.MAX_VALUE) in 0L..249L && sample.network != null &&
            (sample.rttMs?.let { it in 0..499 } != false) && (sample.networkState == null || sample.networkState == "good")

    /** A fresh ticket is insufficient. Require a fresh, independent probe of the old sender. */
    fun confirmReseat(reading: SenderReading, stillPending: Boolean): Boolean {
        if (!reseat || !verificationRequested || startedMs == null || pendingWindows < 2 ||
            !stillPending || !reading.noPacketsSince(startedUs) || retries != 0) return false
        retries++
        return true
    }

    fun next(nowMs: Long, pendingOffer: Boolean = false, allowRepair: Boolean = true): Action? {
        val started = startedMs ?: return null
        pendingWindows = if (pendingOffer) pendingWindows + 1 else 0
        if (!allowRepair) return null
        if (reseat && !verificationRequested && retries == 0 && observations >= 2 && pendingWindows >= 2 &&
            nowMs - started >= 1_500 && nowMs < retryAfter) {
            verificationRequested = true
            return Action.VERIFY_RESEAT
        }
        if (observations < 3 || nowMs < retryAfter) return null
        retryAfter = nowMs + TIMEOUT_MS
        if (retries >= 2) return Action.EXHAUSTED
        retries++
        return Action.REAUTHORIZE
    }

    private companion object { const val TIMEOUT_MS = 5_000L }
}
