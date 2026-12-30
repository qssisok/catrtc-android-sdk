package com.keke.catrtc

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import io.livekit.android.room.Room
import io.livekit.android.room.track.LocalAudioTrack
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
    internal var callProgress: CallProgress? = null
    internal var continuity: AudioContinuity.Sample? = null
    /** Elapsed time while waiting for fresh sender RTP, omitted once packet progress is confirmed. */
    var publishWaitMs: Long? = null
        internal set
    val captureGapMs: Long? get() = continuity?.captureGapMs
    /** ADM render PCM before operating-system volume, not proof of audible output. */
    val playoutGapMs: Long? get() = continuity?.playoutGapMs
    val schedulerGapMs: Long? get() = continuity?.schedulerGapMs
    val captureRestarts: Long? get() = continuity?.captureRestarts
    val playoutRestarts: Long? get() = continuity?.playoutRestarts
    val audioHealth: String? get() = continuity?.health
    val carrier: String? get() = callProgress?.carrier
    val participantSid: String? get() = callProgress?.participantSid
    val callId: String? get() = callProgress?.callId
    val sampleSeq: Long? get() = callProgress?.sequence
    val joinMs: Long? get() = callProgress?.joinMs
    val firstAudioMs: Long? get() = callProgress?.firstAudioMs
    val reconnectCount: Long? get() = callProgress?.reconnectCount

    /** Subscriber jitterBufferEmittedCount delta for the same receivers as concealedSamples. */
    var emittedSamples: Long? = null
        internal set
    /** Pre-processing level for comparison with the actual uplink. Local diagnostics only. */
    var captureLevel: Int? = null
        internal set
    var soundCardMode: String? = null
        internal set
    var soundCardDirect: Boolean? = null
        internal set
    var externalInput: Boolean? = null
        internal set
    var agcEnabled: Boolean? = null
        internal set
    var musicDetected: Boolean? = null
        internal set
    var feedbackSuppressed: Boolean? = null
        internal set
    var aecEnabled: Boolean? = null
        internal set
    /** Number of 10 ms blocks protected in the last measurement interval. */
    var echoRecoveryCount: Int = 0
        internal set

    /** Opus encoder cap read back from the active RTP sender. Not wire throughput. */
    var txTargetKbps: Int? = null
        internal set
    /** Uplink state from fresh RTCP feedback or measured retransmission pressure. */
    var networkState: String? = null
        internal set
    var nsEnabled: Boolean? = null
        internal set
    /** Aggregate interval delta from subscriber inbound-rtp.concealedSamples. */
    var concealedSamples: Long? = null
        internal set

    /** Weighted observed and target NetEq playout delay this interval, in milliseconds. */
    var jitterBufferMs: Int? = null
        internal set
    var jitterTargetMs: Int? = null
        internal set
    /** Measured retransmitted RTP payload, excluding primary traffic. */
    var txRetransmitKbps: Double? = null
        internal set
    /** Count of sent feedback reports, not packets recovered. */
    var rxNackCount: Long? = null
        internal set
    /** True only after microphone samples actually went through the neural model. */
    var neuralNsEnabled: Boolean? = null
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

    var requestedChannels: Int? = null
        internal set
    var channelFallback: String? = null
        internal set
    var playoutChannels: Int? = null
        internal set
    /** Local diagnostic count, 48 kHz frames processed by the independent capture AEC. */
    var echoProcessedFrames: Long = 0
        internal set

    var music: CatMusicSample? = null
        internal set

    internal fun toJson() = JSONObject().apply {
        callProgress?.write(this)
        put("publish_wait_ms", publishWaitMs)
        put("capture_gap_ms", captureGapMs)
        put("playout_gap_ms", playoutGapMs)
        put("scheduler_gap_ms", schedulerGapMs)
        put("capture_restarts", captureRestarts)
        put("playout_restarts", playoutRestarts)
        put("audio_health", audioHealth)
        put("emitted_samples", emittedSamples)
        music?.let { m ->
            put("bgm_state", m.bgmState)
            put("bgm_playing", m.bgmState == "playing")
            put("bgm_position_ms", m.bgmPositionMs)
            put("bgm_local_volume", m.bgmLocalVolume)
            put("bgm_publish_volume", m.bgmPublishVolume)
            put("bgm_publishing", m.bgmPublishing)
            put("ear_monitoring", m.earMonitoring)
            put("voice_effect", m.voiceEffect.name.lowercase())
            put("reverb", m.reverb.name.lowercase())
            put("tx_channels", m.txChannels)
        }
        put("requested_channels", requestedChannels)
        put("channel_fallback", channelFallback)
        put("playout_channels", playoutChannels)
        put("role", if (role == CatRole.BROADCASTER) "broadcaster" else "audience")
        put("muted", muted)
        put("audio_level", audioLevel)
        put("capture_level", captureLevel)
        if (remoteAudio.isNotEmpty()) put("remote_audio", JSONArray().apply {
            remoteAudio.take(64).forEach { put(it.toJson()) }
        })
        put("sound_card_mode", soundCardMode)
        put("sound_card_direct", soundCardDirect)
        put("external_input", externalInput)
        put("agc_enabled", agcEnabled)
        put("music_detected", musicDetected)
        put("feedback_suppressed", feedbackSuppressed)
        put("aec_enabled", aecEnabled)
        put("tx_target_kbps", txTargetKbps)
        put("network_state", networkState)
        put("ns_enabled", nsEnabled)
        put("concealed_samples", concealedSamples)
        put("jitter_buffer_ms", jitterBufferMs)
        put("jitter_target_ms", jitterTargetMs)
        put("tx_retransmit_kbps", txRetransmitKbps)
        put("rx_nack_count", rxNackCount)
        put("neural_ns_enabled", neuralNsEnabled)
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

internal fun channelFallback(requested: Int?, initial: String?, tx: Int?, input: Int?) = when {
    requested != 2 || tx == 2 -> null
    initial != null -> initial
    tx != 1 -> null
    input == 2 -> "negotiation"
    input == 1 -> "capture"
    else -> null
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

internal class PcmMeter(private val decoded: (() -> Unit)? = null) {
    data class Reading(val level: Int?, val rate: Int?, val frames: Long, val channels: Int? = null)
    private var measuredChannels: Int? = null
    private var rate: Int? = null
    private var frames = 0L
    private var peak: Int? = null

    val sink = AudioTrackSink { buffer, bits, sampleRate, channels, count, _ ->
        if (bits != 16 || channels < 1) return@AudioTrackSink
        val pcm = buffer.duplicate().order(ByteOrder.nativeOrder())
        val size = minOf(pcm.remaining() / 2, count * channels)
        if (size < channels) return@AudioTrackSink
        decoded?.invoke()
        var energy = 0.0
        repeat(size) {
            val x = pcm.short / 32768.0
            energy += x * x
        }
        val db = 10 * log10(maxOf(1e-10, energy / size))
        val level = ((db + 60) * 100 / 60).roundToInt().coerceIn(0, 100)
        synchronized(this) {
            peak = maxOf(peak ?: 0, level)
            measuredChannels = channels.takeIf { it in 1..2 }
            rate = sampleRate
            frames += size / channels
        }
    }
    @Synchronized fun take() = Reading(peak, rate, frames, measuredChannels).also {
        measuredChannels = null
        peak = null
        frames = 0
        rate = null
    }
}

private fun RTCStats.n(k: String) = members[k] as? Number
private fun RTCStats.audio() = (members["kind"] ?: members["mediaType"]) == "audio"

/** Only for the current track's getStats(sender) result, never a room-wide guess. */
internal fun currentSenderFeedback(stats: List<RTCStats>, startedUs: Double): RTCStats? {
    // A withdrawn sender can continue to advertise active=true. If the binding
    // fails to scope the report to one microphone, wait for unambiguous data.
    val sender = stats.singleOrNull {
        it.type == "outbound-rtp" && it.audio() && it.members["active"] != false
    } ?: return null
    val ssrc = sender.n("ssrc")?.toLong() ?: return null
    if (sender.timestampUs <= startedUs || (sender.n("packetsSent")?.toLong() ?: 0L) <= 0L) return null
    return stats.filter { report ->
        report.type == "remote-inbound-rtp" && report.audio() &&
            report.timestampUs.isFinite() && report.timestampUs > startedUs &&
            report.n("ssrc")?.toLong() == ssrc &&
            (report.members["localId"] == null || report.members["localId"] == sender.id) &&
            (sender.members["remoteId"] == null || sender.members["remoteId"] == report.id)
    }.maxByOrNull { it.timestampUs }
}

/** A completed sender-scoped report with no RTP differs from a failed stats query. */
internal class SenderReading(stats: List<RTCStats>?) {
    val sender = stats?.singleOrNull { it.type == "outbound-rtp" && it.audio() && it.members["active"] != false }
    private val missing = stats?.none { it.type == "outbound-rtp" && it.audio() } == true

    fun noPacketsSince(startedUs: Double): Boolean {
        val s = sender ?: return missing
        return s.timestampUs.isFinite() && s.timestampUs > startedUs && s.n("ssrc") != null &&
            s.n("packetsSent")?.toLong() == 0L
    }
}

internal class CatMediaStatistics(
    context: Context, private val mixer: StageAudio? = null,
    private val frame: (AudioContinuity.Side) -> Unit = {}, onStereoChanged: () -> Unit = {}
) {
    val speech = RoomSpeechMonitor(mixer, onStereoChanged)
    var requested: Int? = null
    var initialFallback: String? = null
    @Volatile private var playedChannels: Int? = null
    fun playback(format: Int, rate: Int, channels: Int, bytes: ByteArray) {
        if (channels !in 1..2 || bytes.isEmpty()) return
        frame(AudioContinuity.Side.PLAYOUT)
        playedChannels = channels
        if (format == android.media.AudioFormat.ENCODING_PCM_16BIT && rate == 48000) {
            speech.echo?.takeIf { it.echoEnabled }?.remote?.offer(bytes, channels)
        }
    }
    val mic = PcmMeter { frame(AudioContinuity.Side.CAPTURE) }
    var budget: AudioBudget? = null
    var currentSender = SenderReading(null)
        private set

    suspend fun probeSender(room: Room, mic: LocalAudioTrack) = SenderReading(report(room, mic))

    private val concealment = ConcealmentWindow()
    private val emitted = ConcealmentWindow()
    private val receive = ReceiveWindow()
    private val tx = RtpWindow()
    private val rx = RtpWindow()
    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val network = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    private suspend fun report(room: Room, senderTrack: LocalAudioTrack? = null): List<RTCStats>? {
        val result = CompletableDeferred<RTCStatsReport?>()
        try {
            // LiveKit binds LocalAudioTrack.getRTCStats to PeerConnection.getStats(sender).
            if (senderTrack != null) senderTrack.getRTCStats { result.complete(it) }
            else room.getSubscriberRTCStats { result.complete(it) }
        } catch (_: IllegalStateException) {
            // The publication may have been withdrawn while dispatching.
            return null
        }
        return withTimeoutOrNull(700) { result.await() }?.statsMap?.values?.toList()
    }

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
    private fun senderFeedback(report: RTCStats): UplinkReport? {
        val loss = report.n("fractionLost")?.toDouble()?.takeIf { it in 0.0..1.0 }?.times(100)
        val rtt = ms(report.n("roundTripTime"))
        return if (loss == null && rtt == null) null else UplinkReport(
            report.id + "/" + report.members["ssrc"], report.timestampUs,
            (report.n("reportsReceived") ?: report.n("roundTripTimeMeasurements"))?.toLong(),
            loss, rtt
        )
    }

    private fun route(type: Int?) = when (type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "built_in_mic"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "bluetooth_a2dp"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "bluetooth_sco"
        AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "usb_soundcard"
        AudioDeviceInfo.TYPE_LINE_ANALOG, AudioDeviceInfo.TYPE_LINE_DIGITAL -> "line_in_out"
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
        playback: RemotePlayback = RemotePlayback(),
        voiceSending: Boolean = sending,
        microphone: LocalAudioTrack? = null
    ) = coroutineScope {
        val publication = budget
        val outbound = async {
            if (sending && microphone != null && publication != null) report(room, microphone) else null
        }
        val inbound = async { if (receiving) report(room) else emptyList() }
        val down = inbound.await().orEmpty()
        val scoped = outbound.await()?.takeIf { publication === budget }
        val up = scoped.orEmpty()
        val txRate = tx.sample(counters(up, true)).first
        val (rxRate, loss) = rx.sample(counters(down, false))
        val feedback = publication?.let { currentSenderFeedback(up, it.startedUs) }
        val report = feedback?.let { senderFeedback(it) }
        currentSender = SenderReading(scoped)
        val sender = currentSender.sender
        val retransmit = publication?.retransmissions?.sample(
            sender?.n("ssrc")?.let { sender.id + "/" + it }, sender?.timestampUs,
            sender?.n("retransmittedBytesSent")?.toLong()
        )
        val uploadPairs = up.mapNotNull { it.members["selectedCandidatePairId"] }.toSet()
        val uploadRtt = up.filter { it.type == "candidate-pair" && it.id in uploadPairs }
            .mapNotNull { ms(it.n("currentRoundTripTime")) }.maxOrNull()
        val state = publication?.observe(report, txRate, retransmit, uploadRtt)
        val fresh = publication?.freshFeedback == true
        val selected = (up + down).mapNotNull { it.members["selectedCandidatePairId"] }.toSet()
        val rtt = (up + down).filter { it.type == "candidate-pair" && it.id in selected }
            .mapNotNull { ms(it.n("currentRoundTripTime")) }.maxOrNull()
            ?: report?.rttMs?.takeIf { fresh }
        val jitter = down.filter { it.type == "inbound-rtp" && it.audio() }.mapNotNull { ms(it.n("jitter")) }.maxOrNull()
            ?: feedback?.takeIf { fresh }?.let { ms(it.n("jitter")) }
        val receivers = down.filter { it.type == "inbound-rtp" && it.audio() }
        fun counts(name: String) = receivers.associate { it.id + "/" + it.members["ssrc"] to it.n(name)?.toLong() }
        val concealed = concealment.sample(counts("concealedSamples"))
        val emittedSamples = emitted.sample(counts("jitterBufferEmittedCount"))
        val timing = receive.sample(receivers.associate {
            it.id + "/" + it.members["ssrc"] to ReceiveWindow.Counters(
                it.n("jitterBufferEmittedCount")?.toLong(), it.n("jitterBufferDelay")?.toDouble(),
                it.n("jitterBufferTargetDelay")?.toDouble(), it.n("nackCount")?.toLong()
            )
        })
        val recorded = mic.take()
        val cap = speech.raw.take().takeIf { it.frames > 0 } ?: recorded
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
        val recorder = if (sending) runCatching {
            audio.activeRecordingConfigurations.singleOrNull()?.audioDevice
        }.getOrNull() else null
        val input = recorder?.type
        // A route reset clears filter activity. Preserve the completed interval first,
        // including when AudioRecord vanishes just after its final callback.
        val filter = speech.echo
        val activity = filter?.takeActivity()
        val mono = speech.monoDenoiser?.takeActivity()
        CatMediaSample(role, !voiceSending, (if (media) sent.level else cap.level).takeIf { voiceSending }, txRate, rxRate, report?.lossPct?.takeIf { fresh },
            loss, rtt, jitter, mode, route(input), route(device?.type), cap.rate ?: decoded.rate,
            connection(), decoded.frames, decoded.level).also {
            it.networkState = state
            it.concealedSamples = concealed
            it.emittedSamples = emittedSamples
            it.jitterBufferMs = timing.bufferMs
            it.jitterTargetMs = timing.targetMs
            it.rxNackCount = timing.nacks
            it.txRetransmitKbps = retransmit
            it.remoteAudio = java.util.Collections.unmodifiableList(playback.snapshot(streams))
            it.playbackInterrupted = playback.interrupted
            it.renderFrames = rendered.frames
            it.renderLevel = rendered.level
            it.music = mixer?.take()
            it.requestedChannels = requested
            it.playoutChannels = playedChannels
            playedChannels = null
            it.channelFallback = channelFallback(requested, initialFallback, it.music?.txChannels, cap.channels)
            val processedFrames = activity?.frames ?: 0
            if (media) speech.cardActivity(it, voiceSending)
            if (it.aecEnabled == true && filter != null) it.echoProcessedFrames = processedFrames
            if (voiceSending && it.soundCardDirect != null) {
                it.neuralNsEnabled = (activity?.neuralFrames ?: 0) + (mono?.neuralFrames ?: 0) > 0
            }
            if (voiceSending) {
                it.captureLevel = cap.level
                it.echoRecoveryCount = sent.correctedFrames
            }
        }
    }
}
