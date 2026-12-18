package com.keke.catrtc

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import io.livekit.android.room.Room
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import livekit.org.webrtc.AudioTrackSink
import livekit.org.webrtc.RTCStats
import livekit.org.webrtc.RTCStatsReport
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteOrder
import kotlin.math.log10
import kotlin.math.roundToInt

/** Null means no usable measurement during this interval. Never retains audio. */
data class CatMediaSample(
    val role: CatRole, val muted: Boolean, val audioLevel: Int?,
    val txKbps: Double?, val rxKbps: Double?, val txLossPct: Double?, val rxLossPct: Double?,
    val rttMs: Int?, val jitterMs: Int?, val audioMode: String, val input: String?,
    val route: String?, val sampleRateHz: Int?, val network: String?,
    val decodedFrames: Long, val decodedLevel: Int?
) {
    /** Pre-processing level for comparison with the actual uplink. Local diagnostics only. */
    var captureLevel: Int? = null
        internal set
    var aecEnabled: Boolean? = null
        internal set
    /** Number of 10 ms blocks protected in the last measurement interval. */
    var echoRecoveryCount: Int = 0
        internal set

    var remoteAudio: List<CatRemoteAudioSample> = emptyList()
        internal set
    /** WebRTC render reference before OS volume and physical output. */
    var renderLevel: Int? = null
        internal set
    var renderFrames: Long = 0
        internal set
    var playbackInterrupted: Boolean = false
        internal set

    internal fun toJson() = JSONObject().apply {
        put("role", if (role == CatRole.BROADCASTER) "broadcaster" else "audience")
        put("muted", muted)
        put("audio_level", audioLevel)
        put("capture_level", captureLevel)
        if (remoteAudio.isNotEmpty()) put("remote_audio", JSONArray().apply {
            remoteAudio.take(64).forEach { put(it.toJson()) }
        })
        put("aec_enabled", aecEnabled)
        put("tx_bitrate_kbps", txKbps)
        put("rx_bitrate_kbps", rxKbps)
        put("tx_loss_pct", txLossPct)
        put("rx_loss_pct", rxLossPct)
        put("rtt_ms", rttMs)
        put("jitter_ms", jitterMs)
        put("audio_session_mode", audioMode)
        put("audio_input", input)
        put("audio_route", route)
        put("sample_rate_hz", sampleRateHz)
        put("network_type", network)
    }
}

internal class RtpWindow {
    data class Counter(val us: Double, val bytes: Long?, val packets: Long?, val lost: Long?)
    private var previous = emptyMap<String, Counter>()
    fun sample(current: Map<String, Counter>): Pair<Double?, Double?> {
        var kbps: Double? = null
        var received = 0L
        var lost = 0L
        for ((key, n) in current) {
            val p = previous[key] ?: continue
            val dt = n.us - p.us
            if (dt <= 0 || dt >= 5_000_000 || !dt.isFinite()) continue
            if (n.bytes != null && p.bytes != null && n.bytes >= p.bytes)
                kbps = (kbps ?: 0.0) + (n.bytes - p.bytes) * 8000.0 / dt
            if (n.packets != null && p.packets != null && n.packets >= p.packets &&
                n.lost != null && p.lost != null && n.lost >= p.lost) {
                received += n.packets - p.packets
                lost += n.lost - p.lost
            }
        }
        previous = current
        return kbps to if (received + lost > 0) 100.0 * lost / (received + lost) else null
    }
}

internal class PcmMeter {
    data class Reading(val level: Int?, val rate: Int?, val frames: Long)
    private var rate: Int? = null
    private var frames = 0L
    private var peak: Int? = null

    val sink = AudioTrackSink { buffer, bits, sampleRate, channels, count, _ ->
        if (bits != 16 || channels < 1) return@AudioTrackSink
        val pcm = buffer.duplicate().order(ByteOrder.nativeOrder())
        val size = minOf(pcm.remaining() / 2, count * channels)
        if (size == 0) return@AudioTrackSink
        var energy = 0.0
        repeat(size) {
            val x = pcm.short / 32768.0
            energy += x * x
        }
        val db = 10 * log10(maxOf(1e-10, energy / size))
        val level = ((db + 60) * 100 / 60).roundToInt().coerceIn(0, 100)
        synchronized(this) {
            peak = maxOf(peak ?: 0, level)
            rate = sampleRate
            frames += size / channels
        }
    }
    @Synchronized fun take() = Reading(peak, rate, frames).also {
        peak = null
        frames = 0
        rate = null
    }
}

internal class CatMediaStatistics(context: Context) {
    val speech = RoomSpeechMonitor()
    val mic = PcmMeter()
    private val tx = RtpWindow()
    private val rx = RtpWindow()
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val network = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private suspend fun report(room: Room, upload: Boolean): List<RTCStats> {
        val result = CompletableDeferred<RTCStatsReport>()
        if (upload) room.getPublisherRTCStats { result.complete(it) }
        else room.getSubscriberRTCStats { result.complete(it) }
        return withTimeoutOrNull(700) { result.await() }?.statsMap?.values?.toList().orEmpty()
    }

    private fun RTCStats.n(k: String) = members[k] as? Number
    private fun RTCStats.audio() = (members["kind"] ?: members["mediaType"]) == "audio"
    private fun counters(stats: List<RTCStats>, outbound: Boolean): Map<String, RtpWindow.Counter> {
        val type = if (outbound) "outbound-rtp" else "inbound-rtp"
        return stats.filter { it.type == type && it.audio() }.associate {
            (it.id + "/" + it.members["ssrc"]) to RtpWindow.Counter(
                it.timestampUs, it.n(if (outbound) "bytesSent" else "bytesReceived")?.toLong(),
                it.n("packetsReceived")?.toLong(), it.n("packetsLost")?.toLong()
            )
        }
    }
    private fun ms(value: Number?) = value?.toDouble()?.takeIf { it >= 0 && it < 3600 }?.let { (it * 1000).roundToInt() }
    private fun route(type: Int?) = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built_in_mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth_a2dp"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth_sco"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET -> "usb_soundcard"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "headphones"
        else -> null
    }
    private fun connection() = runCatching {
        val caps = network.getNetworkCapabilities(network.activeNetwork)
        when {
            caps == null -> null
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
            else -> null
        }
    }.getOrNull()

    suspend fun sample(
        room: Room, role: CatRole, sending: Boolean, receiving: Boolean, media: Boolean,
        incoming: () -> Map<String, List<PcmMeter.Reading>> = { emptyMap() },
        playback: RemotePlayback = RemotePlayback()
    ) = coroutineScope {
        val outbound = async { if (sending) report(room, true) else emptyList() }
        val inbound = async { if (receiving) report(room, false) else emptyList() }
        val up = outbound.await()
        val down = inbound.await()
        val txRate = tx.sample(counters(up, true)).first
        val (rxRate, loss) = rx.sample(counters(down, false))
        val feedback = up.filter { it.type == "remote-inbound-rtp" && it.audio() }
        val selected = (up + down).mapNotNull { it.members["selectedCandidatePairId"] }.toSet()
        val rtt = (up + down).filter { it.type == "candidate-pair" && it.id in selected }
            .mapNotNull { ms(it.n("currentRoundTripTime")) }.maxOrNull()
            ?: feedback.mapNotNull { ms(it.n("roundTripTime")) }.maxOrNull()
        val jitter = down.filter { it.type == "inbound-rtp" && it.audio() }.mapNotNull { ms(it.n("jitter")) }.maxOrNull()
            ?: feedback.mapNotNull { ms(it.n("jitter")) }.maxOrNull()
        val txLoss = feedback.mapNotNull { it.n("fractionLost")?.toDouble() }.filter { it in 0.0..1.0 }.maxOrNull()
        val cap = mic.take()
        val sent = speech.take()
        val streams = incoming()
        val readings = streams.values.flatten()
        val decoded = PcmMeter.Reading(readings.mapNotNull { it.level }.maxOrNull(),
            readings.mapNotNull { it.rate }.maxOrNull(), readings.sumOf { it.frames })
        val rendered = speech.takeRender()
        val mode = when (val actual = audio.mode) {
            AudioManager.MODE_NORMAL -> "MODE_NORMAL"
            AudioManager.MODE_IN_COMMUNICATION -> "MODE_IN_COMMUNICATION"
            else -> "MODE_" + actual
        }
        val device = if (Build.VERSION.SDK_INT >= 33) runCatching {
            val usage = if (media) AudioAttributes.USAGE_MEDIA else AudioAttributes.USAGE_VOICE_COMMUNICATION
            audio.getAudioDevicesForAttributes(AudioAttributes.Builder().setUsage(usage).build()).firstOrNull()
        }.getOrNull() else null
        val input = if (sending) runCatching {
            audio.activeRecordingConfigurations.singleOrNull()?.audioDevice?.type
        }.getOrNull() else null
        CatMediaSample(role, !sending, (if (media) sent.level else cap.level).takeIf { sending }, txRate, rxRate, txLoss?.times(100),
            loss, rtt, jitter, mode, route(input), route(device?.type), cap.rate ?: decoded.rate,
            connection(), decoded.frames, decoded.level).also {
            it.remoteAudio = java.util.Collections.unmodifiableList(playback.snapshot(streams))
            it.playbackInterrupted = playback.interrupted
            it.renderFrames = rendered.frames
            it.renderLevel = rendered.level
            if (sending) {
                it.captureLevel = cap.level
                it.aecEnabled = sent.echo
                it.echoRecoveryCount = sent.correctedFrames
            }
        }
    }
}
