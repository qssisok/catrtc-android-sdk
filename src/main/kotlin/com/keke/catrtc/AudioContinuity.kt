package com.keke.catrtc

/** Session-local monotonic progress. Never looks at audio amplitudes or packet loss. */
internal class AudioContinuity(private val clock: () -> Long) {
    enum class Side { CAPTURE, PLAYOUT }
    data class Sample(
        val captureGapMs: Long?, val playoutGapMs: Long?, val schedulerGapMs: Long?,
        val captureRestarts: Long, val playoutRestarts: Long, val health: String
    )

    companion object {
        const val PERIOD_MS = 100L
        private const val LATE_MS = 250L
        private const val STALL_MS = 750L
        private const val STARTUP_MS = 2_500L
        private const val RETRY_MS = 15_000L
    }

    private class Lane {
        var since: Long? = null
        var last: Long? = null
        var peak: Long? = null
        var restarts = 0L
        fun arm(expected: Boolean, now: Long) {
            if (!expected) {
                since = null
                last = null
                peak = null
            } else if (since == null) since = now
        }
        fun age(now: Long) = (last ?: since)?.let { now - it }
        fun frame(now: Long) {
            if (since == null) return
            peak = maxOf(peak ?: 0, age(now) ?: 0)
            last = now
        }
        fun take(now: Long): Long? = age(now)?.let { maxOf(it, peak ?: 0) }.also { peak = null }
        fun stalled(now: Long) = (age(now) ?: 0) >= if (last == null) STARTUP_MS else STALL_MS
    }

    private val capture = Lane()
    private val playout = Lane()
    private fun lane(side: Side) = if (side == Side.CAPTURE) capture else playout
    private var generation = 0L
    private var beat = clock()
    private var lateness: Long? = null
    private var stableAfter = beat
    private var retryAfter = beat
    private var pending: Side? = null
    private var pendingUntil = beat
    private var recovered = false
    private var incident: Side? = null
    private var incidentGap: Long? = null

    /** The timer starts when the room is ready. Initial signaling latency is not scheduler lag. */
    @Synchronized fun start() {
        beat = clock()
    }

    /** A retired ADM cannot confirm a replacement's first frame. */
    @Synchronized fun source(): (Side) -> Unit {
        val bound = ++generation
        return { side -> frame(bound, side) }
    }

    @Synchronized private fun frame(bound: Long, side: Side) {
        if (bound != generation) return
        val now = clock()
        val lane = lane(side)
        lane.frame(now)
        if (pending == side && lane.since != null && now < pendingUntil) {
            pending = null
            lane.restarts++
            recovered = true
        }
    }

    private fun late(now: Long) = (now - beat - PERIOD_MS).coerceAtLeast(0)

    /** Called on main after a worker delay. Do not queue pings behind a blocked looper. */
    @Synchronized fun tick(expectCapture: Boolean, expectPlayout: Boolean): Side? {
        val now = clock()
        val overrun = late(now)
        beat = now
        lateness = maxOf(lateness ?: 0, overrun)
        if (overrun >= LATE_MS) stableAfter = now + 1_000
        pending?.let { side ->
            val expected = if (side == Side.CAPTURE) expectCapture else expectPlayout
            if (!expected && lane(side).since != null) pending = null
        }
        capture.arm(expectCapture, now)
        playout.arm(expectPlayout, now)
        if (pending != null && now >= pendingUntil) pending = null
        if (now < stableAfter || pending != null) return null
        val side = when {
            capture.stalled(now) -> Side.CAPTURE
            playout.stalled(now) -> Side.PLAYOUT
            else -> return null
        }
        incident = side
        incidentGap = lane(side).age(now)
        if (now < retryAfter) return null
        retryAfter = now + RETRY_MS
        return side
    }

    /** Recheck progress after fetching a grant. A late frame or a delayed scheduler cancels repair. */
    @Synchronized fun beginRepair(side: Side): Boolean {
        val now = clock()
        if (pending != null || now < stableAfter || late(now) >= LATE_MS || !lane(side).stalled(now)) return false
        ++generation
        capture.arm(false, now)
        playout.arm(false, now)
        pending = side
        pendingUntil = now + 15_000
        return true
    }

    /** Network reconnections must not confirm or inflate a local repair. */
    @Synchronized fun disconnected() {
        pending = null
        val now = clock()
        capture.arm(false, now)
        playout.arm(false, now)
    }

    /** Check the actual last capture callback again after a potentially slow ticket request. */
    @Synchronized fun captureSteady(): Boolean {
        val now = clock()
        return pending == null && now >= stableAfter && late(now) < LATE_MS &&
            capture.last?.let { now - it in 0 until LATE_MS } == true
    }

    @Synchronized fun take(): Sample {
        val now = clock()
        val lag = lateness?.let { maxOf(it, late(now)) }
        val problem = incident
        val state = when {
            lag != null && lag >= LATE_MS -> "scheduler_late"
            problem == Side.CAPTURE -> "capture_stalled"
            problem == Side.PLAYOUT -> "playout_stalled"
            pending != null || recovered -> "recovering"
            else -> "healthy"
        }
        fun gap(side: Side): Long? {
            val current = lane(side).take(now)
            return if (problem == side) maxOf(current ?: 0, incidentGap ?: 0) else current
        }
        val sample = Sample(gap(Side.CAPTURE), gap(Side.PLAYOUT), lag,
            capture.restarts, playout.restarts, state)
        incident = null
        incidentGap = null
        lateness = null
        recovered = recovered && state != "recovering"
        return sample
    }
}
