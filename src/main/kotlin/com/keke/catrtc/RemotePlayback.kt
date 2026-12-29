package com.keke.catrtc

import org.json.JSONObject

/** A decoder measurement and independent local listening settings for one remote user. */
data class CatRemoteAudioSample(
    val uid: String,
    val decodedFrames: Long,
    val audioLevel: Int?,
    val muted: Boolean,
    val volume: Int,
    val rxChannels: Int? = null
) {
    internal fun toJson() = JSONObject()
        .put("uid", uid).put("decoded_frames", decodedFrames).put("audio_level", audioLevel)
        .put("muted", muted).put("volume", volume).put("rx_channels", rxChannels)
}

/** Keyed by stable participant identity. One instance per room session, not per track. */
internal class RemotePlayback {
    private data class Choice(val muted: Boolean = false, val volume: Int = 100)
    private val choices = mutableMapOf<String, Choice>()
    var allMuted = false
    var interrupted = false

    fun update(uid: String, muted: Boolean? = null, volume: Int? = null) {
        require(uid.isNotBlank() && (volume == null || volume in 0..100))
        val old = choices[uid] ?: Choice()
        val choice = Choice(muted ?: old.muted, volume ?: old.volume)
        if (!choice.muted && choice.volume == 100) choices.remove(uid)
        else choices[uid] = choice
    }

    fun muted(uid: String) = allMuted || choices[uid]?.muted == true
    fun volume(uid: String) = choices[uid]?.volume ?: 100
    fun gain(uid: String) = if (interrupted || muted(uid)) 0.0 else volume(uid) / 100.0

    fun snapshot(readings: Map<String, List<PcmMeter.Reading>>) = readings.map { (uid, tracks) ->
        CatRemoteAudioSample(uid, tracks.sumOf { it.frames }, tracks.mapNotNull { it.level }.maxOrNull(),
            muted(uid), volume(uid), tracks.mapNotNull { it.channels }.distinct().singleOrNull())
    }
}

/**
 * One per remote publication, owned on main. LiveKit mute events do not mute
 * WebRTC's actual output. Keep NetEq draining at zero gain during a hard mute.
 * Each open interval gets a new PCM sink so a late callback from the previous
 * interval can never supply the next interval's peak or channel count.
 */
internal class RemotePublicationAudio(
    val uid: String,
    private val firstFrame: () -> Unit,
    private val setGain: (Double) -> Unit,
    private val attach: (PcmMeter) -> Unit,
    private val detach: (PcmMeter) -> Unit
) {
    private var meter: PcmMeter? = null

    fun apply(playback: RemotePlayback, publicationMuted: Boolean = meter == null) {
        if (publicationMuted) {
            setGain(0.0)
            close()
        } else {
            if (meter == null) {
                val fresh = PcmMeter(firstFrame)
                meter = fresh
                attach(fresh)
            }
            setGain(playback.gain(uid))
        }
    }

    fun close() {
        val old = meter ?: return
        meter = null
        detach(old)
    }

    fun take() = meter?.take() ?: PcmMeter.Reading(null, null, 0)
}
