package com.keke.catrtc

import android.os.SystemClock
import org.json.JSONObject
import java.util.UUID

/** One timeline per explicit call. A transport replacement does not create a new call. */
internal data class CallProgress(
    val callId: String,
    val sequence: Long,
    val joinMs: Long?,
    val firstAudioMs: Long?,
    val reconnectCount: Long,
    val carrier: String? = null,
    val participantSid: String? = null
) {
    fun write(body: JSONObject) {
        body.put("call_id", callId)
        body.put("participant_sid", participantSid)
        body.put("sample_seq", sequence)
        body.put("join_ms", joinMs)
        body.put("first_audio_ms", firstAudioMs)
        body.put("reconnect_count", reconnectCount)
        body.put("carrier", carrier)
    }
}

internal class CallQuality(private val now: () -> Long = SystemClock::elapsedRealtime) {
    val id: String = UUID.randomUUID().toString()
    private val start = now()
    private var seq = 0L
    private var join: Long? = null
    @Volatile private var first: Long? = null
    private var reconnects = 0L
    private var reconnecting = false
    private var generation = 0L

    @Synchronized fun joined(): Long {
        val elapsed = join ?: (now() - start).coerceAtLeast(0)
        join = elapsed
        return elapsed
    }

    // A track may deliver one final callback after removeSink. Ignore callbacks
    // owned by a discarded transport. A silent decoded frame still counts.
    @Synchronized fun decoder(): () -> Unit {
        val source = generation
        return {
            if (first == null) synchronized(this) {
                if (generation == source && join != null && first == null)
                    first = (now() - start).coerceAtLeast(0)
            }
        }
    }

    @Synchronized fun reconnecting(replacing: Boolean = false) {
        if (replacing) ++generation
        reconnecting = true
    }

    @Synchronized fun recovered() {
        if (join != null && reconnecting) ++reconnects
        reconnecting = false
    }

    // Freeze the connection with the sample. A queued retry can outlive the Room.
    @Synchronized fun next(carrier: String? = null, participantSid: String? = null) =
        CallProgress(id, ++seq, join, first, reconnects, carrier, participantSid?.takeIf { it.isNotBlank() })
}
