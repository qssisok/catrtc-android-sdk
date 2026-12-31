package com.keke.catrtc.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.SystemClock
import android.net.ConnectivityManager
import android.util.Log
import com.keke.catrtc.*
import io.livekit.android.*
import io.livekit.android.audio.AudioProcessorOptions
import io.livekit.android.e2ee.BaseKeyProvider
import io.livekit.android.e2ee.E2EEOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.AudioTrackPublishDefaults
import io.livekit.android.room.participant.AudioTrackPublishOptions
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.participant.ParticipantPermission
import io.livekit.android.room.track.*
import kotlinx.coroutines.*
import livekit.org.webrtc.PeerConnection
import livekit.org.webrtc.PeerConnectionFactory
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

internal fun interface PendingOfferProbe {
    suspend fun pending(room: Room): Boolean?
}

private suspend fun waitingForAnswer(room: Room): Boolean = try {
    withTimeoutOrNull(250) { AudioSenderBudget.OFFER.pending(room) } == true
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    false
} catch (_: LinkageError) {
    // A different LiveKit JVM API disables only the early check.
    false
}

// apply callbacks mutate 'known'. A callback may synchronously leave the room.
internal inline fun <T> syncRemoteSet(
    known: Set<T>, snapshot: Set<T>, active: () -> Boolean, remove: (T) -> Unit, add: (T) -> Unit
): Boolean {
    for (value in known - snapshot) {
        if (!active()) return false
        remove(value)
    }
    for (value in snapshot) {
        if (!active()) return false
        if (value !in known) add(value)
    }
    return active()
}

/** Keep the ADM channel count and the published track name in agreement, including on reconnect. */
internal fun stereoMusicInput(media: Boolean, profile: CatAudioProfile, enabled: Boolean) =
    media && enabled && profile != CatAudioProfile.VOICE_CHAT

// LiveKit loads WebRTC once, but a full recovery releases the old peer
// factory. Reinstall the decoder setting immediately before each new factory,
// including backup endpoints. Keep the LiveKit 2.32 default trials intact.
internal object RoomAudioRuntime {
    // M150 samples arrival-delay peaks over this interval. A shorter history
    // lets NetEq recover after a burst without flushing late packets. This
    // interval is not a fixed playout delay or a limit on buffer capacity.
    private const val ROOM_DELAY_ESTIMATOR = "WebRTC-Audio-NetEqDelayManagerConfig/" +
        "quantile:0.95,forget_factor:0.97,resample_interval_ms:40/"

    @Synchronized fun <T> create(
        flexFec: Boolean, mediaRoom: Boolean, install: (String) -> Unit, factory: () -> T
    ): T {
        val fec = if (flexFec) "WebRTC-FlexFEC-03-Advertised/Enabled/WebRTC-FlexFEC-03/Enabled/" else ""
        val delay = if (mediaRoom) ROOM_DELAY_ESTIMATOR else ""
        install("WebRTC-IceHandshakeDtls/Enabled/" + fec + "WebRTC-Audio-OpusDecodeStereoByDefault/Enabled/" + delay)
        return factory()
    }
}

/** Main-thread owner of one Room. A departed session cannot publish in a later room. */
internal class CatRoomTransport(
    private val context: Context,
    private val gateway: CatGatewayClient?,
    private val listener: () -> CatRtcEventListener?,
    private val onSample: (CatMediaSample) -> Unit,
    private val onRemoteSample: (CatRemoteAudioSample) -> Unit,
    private val onInterruption: (Boolean) -> Unit,
    private val onRouteChanged: (CatRoomRoute) -> Unit
) {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    @Volatile private var current: Session? = null
    private var musicStereoEnabled = true
    private val audio = context.getSystemService(AudioManager::class.java)
    private var card = CardRequest()

    fun soundCardMode(mode: String): Boolean {
        if (mode != "auto" && mode != "direct" && mode != "processed") return false
        main.launch {
            card = card.copy(mode = mode)
            current?.applyCard()
        }
        return true
    }

    fun audio3A(preferences: Software3A): Boolean {
        main.launch {
            card = card.copy(preferences = preferences)
            current?.applyCard()
        }
        return true
    }

    @Synchronized fun setMusicStereoEnabled(enabled: Boolean): Boolean {
        if (current != null) return false
        musicStereoEnabled = enabled
        return true
    }


    private inner class Session(var config: CatRtcSessionConfig, val media: Boolean) {
        val quality = CallQuality()
        val reports by lazy { TelemetryOutbox(main, SystemClock::elapsedRealtime) }
        val startup = PublicationStartup()
        val continuity = AudioContinuity(SystemClock::elapsedRealtime)
        var migration: Job? = null
        private val stereoPreferred = musicStereoEnabled
        var stereoInput = false
        fun configureInput(cfg: CatRtcSessionConfig) {
            releaseEcho()
            if (!media) return
            val requested = stereoMusicInput(media, cfg.audioProfile, stereoPreferred)
            meters.requested = if (requested) 2 else 1
            stereoInput = requested && cfg.stereoSupported
            val policy = cfg.device3APolicy
            // Prepare the protective path even on a studio ticket so hot unplug
            // never needs a new publication or falls back to a raw speaker mic.
            val strength = policy.aiNsLevel.coerceIn(1, 3)
            if (stereoInput) {
                val filter = when (policy.aecMode) {
                    "auto", "off" -> StereoEcho.create(true, strength)
                    else -> null
                }
                if (filter != null) {
                    meters.speech.echo = filter
                    if (filter.echoEnabled) output.onPlayback = filter.local::offer
                } else stereoInput = false
            }
            if (!stereoInput) {
                // WebRTC retains echo cancellation on mono capture; the complete
                // mono post-processor has access to both the voice and its gate.
                meters.speech.monoDenoiser = StereoEcho.create(false, strength)
            }
            meters.speech.configure(CardRoute().plan(card, cfg), !stereoInput)
            meters.initialFallback = when {
                !requested || stereoInput -> null
                !cfg.stereoSupported -> "server"
                else -> "capture"
            }
        }
        fun releaseEcho() {
            output.onPlayback = null
            meters.speech.echo?.close()
            meters.speech.echo = null
            meters.speech.monoDenoiser?.close()
            meters.speech.monoDenoiser = null
        }
        fun hasEcho() = meters.speech.echo?.echoEnabled == true || mic?.options?.echoCancellation == true
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val micLock = Mutex()
        val peers = mutableSetOf<String>()
        val output = StageOutput(context) { main.launch(Dispatchers.Main) { syncMusic(this@Session) } }
        fun newMeters() = CatMediaStatistics(context, output.mixer.takeIf { media }, continuity.source()) {
            scope.launch(Dispatchers.Main) { applyCard() }
        }
        var meters = newMeters()

        fun blockCapture() {
            val source = room ?: return
            source.setMicrophoneMute(true)
        }
        fun openCapture() {
            val source = room ?: return
            check(!voiceMuted && !masterMuted && allowed())
            check(!media || activePlan?.aec == false || hasEcho())
            source.setMicrophoneMute(false)
        }

        var activePlan: CardPlan? = null
        fun applyCard() {
            if (!media || mic == null || recovering) return
            if (!configureSuppression()) {
                blockCapture()
                stop(this, false)
                listener()?.onConnectionFatalError(CatErrorCode.AUDIO_DEVICE_BUSY, "card_processing_unavailable")
            }
        }

        // WebRTC processes mono echo before the tap. Stereo echo always runs
        // before local music is mixed, never on the combined publish track.
        fun configureSuppression(): Boolean {
            val track = mic ?: return false
            if (!media) return true
            val plan = CardRoute.read(audio).plan(card, config)
            val speech = meters.speech
            val echo = speech.echo == null && plan.aec
            val ns = speech.echo == null && !speech.monoNsReady && plan.ns
            val next = track.options.copy(noiseSuppression = ns, echoCancellation = echo,
                highPassFilter = false, autoGainControl = false)
            if (track.options != next && track.applyOptions(next).isFailure) return false
            if (track.options != next) return false
            if (plan.route != activePlan?.route || plan.direct && activePlan?.direct != true) {
                output.ear(false)
            }
            speech.configure(plan, echo)
            activePlan = plan
            return true
        }
        var songId = 0L
        var voiceMuted = true
        var masterMuted = true
        fun relinquish() {
            ++songId
            masterMuted = true
            voiceMuted = true
            wantsMic = false
            output.mixer.stop()
            output.ear(false)
            output.mixer.gate(false, false)
        }
        var recovering = false
        var observing: Job? = null
        var measuring: Job? = null
        var room: Room? = null
        var ready = false
        var role = if (media) CatRole.AUDIENCE else CatRole.BROADCASTER
        var intent = 0L
        var wantsMic = false
        var mic: LocalAudioTrack? = null
        var reminder: Job? = null
        val remoteTracks = mutableMapOf<RemoteAudioTrack, RemotePublicationAudio>()
        val playback = RemotePlayback()
        var focus: MediaFocus? = null
        var routeQuery: Job? = null
        fun detachMic() {
            startup.stop(resetRetries = false)
            activePlan = null
            if (media) mic?.setAudioBufferCallback(null)
            meters.speech.raw.take()
            meters.speech.stop()
            mic?.removeSink(meters.speech.input)
            mic?.removeSink(meters.mic.sink)
            mic = null
            meters.budget = null
            meters.mic.take()
        }
        fun allowed(permission: ParticipantPermission? = room?.localParticipant?.permissions): Boolean {
            permission ?: return false
            return permission.canPublish && (permission.canPublishSources.isEmpty() ||
                Track.Source.MICROPHONE in permission.canPublishSources)
        }
        fun sending(): Boolean {
            val pub = room?.localParticipant?.getTrackPublication(Track.Source.MICROPHONE)
            return pub?.track != null && !pub.muted
        }
        fun peer(id: String?) {
            if (id != null && peers.add(id)) listener()?.onRemoteUserJoined(id)
        }
        fun forgetPeer(id: String?) {
            if (id != null && peers.remove(id)) listener()?.onRemoteUserLeft(id, 0)
        }
        // Full reconnect drops old participants and restores them from JoinResponse.
        // LiveKit need not emit ParticipantConnected for each restored identity.
        fun syncRemotes(source: Room): Boolean {
            val participants = source.remoteParticipants.values.toList()
            val ids = participants.mapNotNullTo(mutableSetOf()) { it.identity?.value }
            fun active() = current === this && room === source
            if (!syncRemoteSet(peers, ids, ::active, ::forgetPeer, ::peer)) return false
            val tracks = mutableMapOf<RemoteAudioTrack, Pair<String, Boolean>>()
            participants.forEach { participant ->
                val uid = participant.identity?.value ?: return@forEach
                for (publication in participant.trackPublications.values) {
                    if (!publication.subscribed) continue
                    val track = publication.track as? RemoteAudioTrack ?: continue
                    tracks[track] = uid to publication.muted
                }
            }
            if (!syncRemoteSet(remoteTracks.keys, tracks.keys, ::active, ::unsubscribe) {
                    val (uid, muted) = tracks.getValue(it)
                    subscribe(it, uid, muted)
                }) return false
            // A partial reconnect may reuse tracks, reset gain or miss mute events.
            tracks.forEach { (track, state) -> remoteTracks[track]?.apply(playback, state.second) }
            return true
        }
        fun subscribe(track: Track, uid: String?, publicationMuted: Boolean) {
            if (track !is RemoteAudioTrack || uid.isNullOrBlank()) return
            val binding = remoteTracks.getOrPut(track) {
                RemotePublicationAudio(uid, quality.decoder(), track::setVolume,
                    { track.addSink(it.sink) }, { track.removeSink(it.sink) })
            }
            binding.apply(playback, publicationMuted)
        }
        fun publicationChanged(publication: TrackPublication) {
            val track = publication.track as? RemoteAudioTrack ?: return
            remoteTracks[track]?.apply(playback, publication.muted)
        }
        fun unsubscribe(track: Track) {
            if (track is RemoteAudioTrack) remoteTracks.remove(track)?.close()
        }
        fun applyPlayback(uid: String? = null) {
            remoteTracks.values.forEach { binding ->
                if (uid == null || uid == binding.uid) binding.apply(playback)
            }
        }
        fun incoming(): Map<String, List<PcmMeter.Reading>> =
            remoteTracks.values.groupBy({ it.uid }, { it.take() })

        fun schedule() {
            reminder?.cancel()
            val exp = CatTokenExpiryScheduler.parseJwtExpirationUnix(config.token) ?: return
            reminder = scope.launch {
                delay(((exp - 120) * 1000 - System.currentTimeMillis()).coerceAtLeast(10))
                if (current === this@Session) listener()?.onTokenPrivilegeWillExpire()
            }
        }
    }

    private fun makeRoom(cfg: CatRtcSessionConfig, s: Session): Room {
        val media = s.media
        s.configureInput(cfg)
        val meters = s.meters
        val speech = meters.speech
        LiveKit.init(context)
        val encryption = cfg.encryptionKey?.let { key ->
            val salt = requireNotNull(cfg.encryptionSalt)
            require(key.isNotBlank() && salt.isNotBlank())
            val provider = BaseKeyProvider(ratchetSalt = salt, discardFrameWhenCryptorNotReady = true)
            check(provider.setSharedKey(key))
            E2EEOptions(keyProvider = provider)
        }
        val direct = cfg.audioProfile == CatAudioProfile.STUDIO_DIRECT
        val voice = cfg.audioProfile == CatAudioProfile.VOICE_CHAT
        val capture = LocalAudioTrackOptions(
            echoCancellation = if (media) speech.echo == null else !direct && cfg.device3APolicy.aecMode != "off",
            noiseSuppression = if (media) speech.echo == null else !direct && cfg.device3APolicy.aiNsLevel > 0,
            autoGainControl = !media && voice, highPassFilter = !media && voice, typingNoiseDetection = false
        )
        val publish = AudioTrackPublishDefaults(
            audioBitrate = cfg.audioProfile.ceilingKbps * 1000,
            dtx = voice, red = encryption == null
        )
        val audio = if (media) AudioOptions(
            audioOutputType = AudioType.MediaAudioType(),
            audioProcessorOptions = AudioProcessorOptions(
                capturePostProcessor = speech.post,
                renderPreProcessor = if (capture.echoCancellation || speech.echo != null) speech.render else null
            ),
            audioHandler = MediaFocus(context) { source, change ->
                main.launch(Dispatchers.Main) {
                    if (current === s && s.focus === source) focusChanged(s, change)
                }
            }.also { s.focus = it },
            disableCommunicationModeWorkaround = true,
            disableAudioPrewarming = true,
            javaAudioDeviceModuleCustomizer = {
                // Some devices report a narrowband native default even for USAGE_MEDIA.
                it.setSampleRate(48_000)
                    .setUseLowLatency(true)
                    .setUseStereoOutput(!voice)
                    .setUseStereoInput(s.stereoInput)
                    .setPlaybackSamplesReadyCallback { frame ->
                        meters.playback(frame.audioFormat, frame.sampleRate, frame.channelCount, frame.data)
                    }
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setUseHardwareAcousticEchoCanceler(false)
                    .setUseHardwareNoiseSuppressor(false)
            }
        ) else AudioOptions(disableAudioPrewarming = true)
        val recovery = if (media && gateway != null) {
            val network = context.getSystemService(ConnectivityManager::class.java)
            RoomRecovery(offline = { network?.activeNetwork == null })
        } else null
        return RoomAudioRuntime.create(LiveKit.enableFlexFec, media, PeerConnectionFactory::initializeFieldTrials) {
            LiveKit.create(context, RoomOptions(e2eeOptions = encryption, reconnectPolicy = recovery,
                audioTrackCaptureDefaults = capture, audioTrackPublishDefaults = publish),
                LiveKitOverrides(audioOptions = audio))
        }
    }

    private var joinAttempt = 0L

    fun joinApp(roomId: String, callback: (Int) -> Unit) {
        main.launch {
            val client = gateway
            if (client?.appId == null || current != null) {
                callback(CatErrorCode.ENGINE_UNINITIALIZED)
                return@launch
            }
            val attempt = ++joinAttempt
            val fresh = try {
                withContext(Dispatchers.IO) { client.fetchTokenSession(roomId) }
            } catch (_: Exception) {
                callback(CatErrorCode.TOKEN_EXPIRED)
                return@launch
            }
            if (attempt == joinAttempt) join(fresh, true, callback)
            else callback(CatErrorCode.ENGINE_UNINITIALIZED)
        }
    }

    fun renew(callback: (Boolean) -> Unit) {
        main.launch {
            val s = current
            val client = gateway
            if (client?.appId == null || s == null || !s.ready || !s.media || s.recovering) {
                callback(false)
                return@launch
            }
            val before = s.config
            val fresh = try {
                withContext(Dispatchers.IO) { client.fetchTokenSession(before.roomId) }
            } catch (_: Exception) {
                callback(false)
                return@launch
            }
            if (current !== s || !s.ready || s.recovering || s.config !== before ||
                !RoomRecovery.matches(before, fresh) || before.routeVersion != fresh.routeVersion) {
                callback(false)
                return@launch
            }
            s.config = before.copy(token = fresh.token)
            s.schedule()
            callback(true)
        }
    }

    fun join(cfg: CatRtcSessionConfig, media: Boolean, callback: (Int) -> Unit) {
        main.launch {
            joinAttempt++
            if (current != null || gateway?.owns(cfg) == false || !cfg.validMediaToken(cfg.token) || cfg.provider != "catrtc" || cfg.uid.isBlank() ||
                cfg.roomId.isBlank() || cfg.wsUrl.isNullOrBlank() || cfg.token.isBlank() ||
                (cfg.encryptionKey == null) != (cfg.encryptionSalt == null)) {
                callback(CatErrorCode.ENGINE_UNINITIALIZED)
                return@launch
            }
            val session = synchronized(this@CatRoomTransport) {
                Session(cfg, media).also { current = it }
            }
            session.scope.launch connect@{
                for (endpoint in listOfNotNull(cfg.wsUrl, cfg.backupWsUrl).distinct().filter { it.isNotBlank() }) {
                    try {
                        connectRoom(session, cfg, endpoint)
                    } catch (e: Exception) {
                        if (!isActive) {
                            callback(CatErrorCode.ENGINE_UNINITIALIZED)
                            return@connect
                        }
                        session.room?.release()
                        session.room = null
                        continue
                    }
                    break
                }
                val room = session.room
                if (room == null) {
                    close(session)
                    listener()?.onConnectionFatalError(CatErrorCode.WS_SIGNAL_TIMEOUT, "room_connect_failed")
                    callback(CatErrorCode.WS_SIGNAL_TIMEOUT)
                    return@connect
                }
                val elapsed = session.quality.joined()
                session.ready = true
                session.schedule()
                observe(session, room)
                if (media) monitorAudio(session)
                if (gateway != null && media) session.scope.launch {
                    while (isActive) {
                        delay(10_000)
                        if (current === session) queryRoute(session)
                    }
                }
                enqueue(session, "join", room.localParticipant.sid.value,
                    session.meters.sample(room, session.role, false, false, media))
                listener()?.onJoinedRoom(cfg.roomId, cfg.uid, elapsed.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
                if (current !== session) {
                    callback(CatErrorCode.ENGINE_UNINITIALIZED)
                    return@connect
                }
                if (!session.syncRemotes(room)) {
                    callback(CatErrorCode.ENGINE_UNINITIALIZED)
                    return@connect
                }
                if (!media) mute(false)
                callback(CatErrorCode.OK)
            }
        }
    }

    private suspend fun connectRoom(s: Session, cfg: CatRtcSessionConfig, endpoint: String) {
        val room = makeRoom(cfg, s)
        s.room = room
        withTimeout(15_000) {
            // NetEq owns adaptive delay per receiver. M150 exposes rapid catch-up
            // through the peer configuration, not a per-receiver target setter.
            // Keep LiveKit's normal ICE gathering and unified plan defaults.
            val rtc = PeerConnection.RTCConfiguration(emptyList()).apply {
                sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
                continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
                // Keep NetEq's packet capacity for late bursts. Publication mute
                // is enforced on the remote track independently of this buffer.
                audioJitterBufferFastAccelerate = true
            }
            room.connect(endpoint, cfg.token, ConnectOptions(autoSubscribe = true, singlePeerConnection = s.media && cfg.encryptionKey != null, rtcConfig = rtc))
            while (room.state == Room.State.CONNECTING || room.state == Room.State.RECONNECTING) delay(25)
        }
        currentCoroutineContext().ensureActive()
        check(room.state == Room.State.CONNECTED && room.name == cfg.signalRoom &&
            room.localParticipant.identity?.value == cfg.uid)
    }

    private fun observe(s: Session, room: Room) {
        s.observing = s.scope.launch {
            room.events.collect { if (current === s && s.room === room) event(s, room, it) }
        }
        s.measuring = s.scope.launch { stats(s, room) }
    }

    private fun expected(s: Session, room: Room, side: AudioContinuity.Side): Boolean {
        if (current !== s || !s.ready || s.recovering || s.room !== room ||
            room.state != Room.State.CONNECTED || s.playback.interrupted) return false
        return when (side) {
            AudioContinuity.Side.CAPTURE ->
                !s.masterMuted && !s.voiceMuted && s.mic != null && s.sending() &&
                    RoomRecovery.resumeMic(s.role, s.wantsMic, s.allowed()) &&
                    context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
            AudioContinuity.Side.PLAYOUT -> room.remoteParticipants.values.any { peer ->
                val uid = peer.identity?.value ?: return@any false
                s.playback.gain(uid) > 0 && peer.trackPublications.values.any {
                    it.track is RemoteAudioTrack && it.subscribed && !it.muted
                }
            }
        }
    }

    /** One worker heartbeat per call, independent of stats, HTTP and WebRTC executors. */
    private fun monitorAudio(s: Session) {
        s.continuity.start()
        val devices = object : android.media.AudioDeviceCallback() {
            override fun onAudioDevicesAdded(addedDevices: Array<android.media.AudioDeviceInfo>) = changed()
            override fun onAudioDevicesRemoved(removedDevices: Array<android.media.AudioDeviceInfo>) = changed()
            private fun changed() {
                if (current === s) s.applyCard()
            }
        }
        runCatching { audio.registerAudioDeviceCallback(devices, android.os.Handler(android.os.Looper.getMainLooper())) }
        s.job.invokeOnCompletion { runCatching { audio.unregisterAudioDeviceCallback(devices) } }
        s.scope.launch(Dispatchers.Default) {
            while (isActive) {
                delay(AudioContinuity.PERIOD_MS)
                withContext(Dispatchers.Main) {
                    val room = s.room
                    // Handles route changes between devices that were already connected.
                    if (s.mic != null && !s.voiceMuted) s.applyCard()
                    val side = s.continuity.tick(
                        room != null && expected(s, room, AudioContinuity.Side.CAPTURE),
                        room != null && expected(s, room, AudioContinuity.Side.PLAYOUT)
                    ) ?: return@withContext
                    // Never replay an old room token or bypass authorization to restart the ADM.
                    if (gateway != null && room != null) requestMigration(s, room, s.config, gateway, side)
                }
            }
        }
    }

    fun refreshRoute() {
        main.launch { current?.takeIf { it.media && it.ready }?.let(::queryRoute) }
    }

    private fun queryRoute(s: Session) {
        val client = gateway ?: return
        if (s.recovering || s.migration?.isActive == true || s.routeQuery?.isActive == true) return
        s.routeQuery = s.scope.launch {
            val cfg = s.config
            val route = try {
                withContext(Dispatchers.IO) { client.fetchRoute(cfg.uid, cfg.roomId) }
            } catch (_: Exception) {
                // Losing access to the control plane must not split the media room.
                return@launch
            }
            if (current === s && !s.recovering && s.config === cfg) verifyRoute(s, route)
        }
    }

    private fun verifyRoute(s: Session, route: CatRoomRoute): Boolean {
        if (route.roomId != s.config.roomId || route.routeVersion <= s.config.routeVersion) return true
        // A route observation is not a ticket. Do not advance the bound version
        // until the new transport and local identity have been confirmed.
        if (route.provider == s.config.provider) return true
        close(s)
        onRouteChanged(route)
        return false
    }

    private fun requestMigration(
        s: Session, old: Room, cfg: CatRtcSessionConfig, client: CatGatewayClient,
        stalled: AudioContinuity.Side? = null, startupMic: LocalAudioTrack? = null, verifyReseat: Boolean = false
    ) {
        val intent = s.intent
        val network = if (verifyReseat) context.getSystemService(ConnectivityManager::class.java) else null
        val originalNetwork = network?.activeNetwork
        fun active() = current === s && s.ready && !s.recovering && s.room === old && s.config === cfg &&
            (!verifyReseat || (originalNetwork != null && originalNetwork == network.activeNetwork &&
                s.intent == intent && startupMic != null && expectsSender(s, old, startupMic) &&
                !s.voiceMuted && s.continuity.captureSteady()))
        if (!active() || s.migration?.isActive == true) return
        s.migration = s.scope.launch {
            // Wait for an authoritative ticket before interrupting a healthy room.
            // A slow token response cannot reopen a departed or replaced transport.
            val fresh = try {
                withContext(Dispatchers.IO) { client.fetchTokenSession(cfg.uid, cfg.roomId) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return@launch // the next telemetry acknowledgement may request a retry
            }
            if (!active() || !verifyRoute(s, CatRoomRoute(fresh.roomId, fresh.provider, fresh.routeVersion))) return@launch
            if (!verifyReseat && RoomRecovery.migration(cfg, fresh)) {
                recover(s, old, client, fresh)
            } else if (startupMic != null && intent == s.intent && RoomRecovery.matches(cfg, fresh) &&
                expectsSender(s, old, startupMic)) {
                // A server grant can arrive after media, focus or seat state changed.
                val counter = s.meters.probeSender(old, startupMic)
                val pending = verifyReseat && active() && waitingForAnswer(old)
                if (!active() || intent != s.intent || !expectsSender(s, old, startupMic)) return@launch
                s.startup.observe(counter.sender)
                if (s.startup.waiting(SystemClock.elapsedRealtime()) != null &&
                    (!verifyReseat || s.startup.confirmReseat(counter, pending))) {
                    recover(s, old, client, fresh)
                }
            } else if (stalled != null && intent == s.intent && RoomRecovery.matches(cfg, fresh) &&
                expected(s, old, stalled) && s.continuity.beginRepair(stalled)) {
                // The WebRTC ADM is owned by the room. Rebuild it with the fresh grant,
                // then verify the replacement's own callback before counting a restart.
                recover(s, old, client, fresh, repairing = true)
            }
        }
    }

    private fun recover(
        s: Session, old: Room, client: CatGatewayClient, ticket: CatRtcSessionConfig? = null,
        repairing: Boolean = false
    ) {
        if (current !== s || s.recovering || s.room !== old) return
        val original = s.config
        s.recovering = true
        if (!repairing) s.continuity.disconnected()
        s.quality.reconnecting(replacing = true)
        s.routeQuery?.cancel()
        if (ticket == null) s.migration?.cancel()
        s.blockCapture()
        ++s.intent // invalidate in-flight publications, keep the user's latest mute choice
        s.reminder?.cancel()
        s.observing?.cancel()
        s.measuring?.cancel()
        s.room = null
        s.output.ear(false)
        s.output.mixer.gate(false, false)
        s.output.mixer.interrupt(true)
        s.detachMic()
        s.remoteTracks.keys.toList().forEach(s::unsubscribe)
        s.focus = null
        old.release()
        s.releaseEcho()
        s.meters = s.newMeters()
        s.scope.launch {
            val network = context.getSystemService(ConnectivityManager::class.java)
            var phase = "network"
            try {
                withTimeout(RoomRecovery.WINDOW_MS) {
                    while (network?.activeNetwork == null) delay(200)
                    // Query the current grant. Never pass a seat hint or replay the old JWT.
                    phase = "authorization"
                    val fresh = ticket ?: withContext(Dispatchers.IO) {
                        client.fetchTokenSession(original.uid, original.roomId)
                    }
                    ensureActive()
                    if (current !== s || !verifyRoute(s, CatRoomRoute(fresh.roomId, fresh.provider, fresh.routeVersion))) {
                        return@withTimeout
                    }
                    check(RoomRecovery.matches(original, fresh))
                    phase = "connect"
                    connectRoom(s, fresh, requireNotNull(fresh.wsUrl))
                    s.config = fresh
                }
            } catch (e: Exception) {
                if (current !== s || !isActive) return@launch
                Log.w("CatRTC", "room_recovery_failed stage=$phase type=${e.javaClass.simpleName}")
                close(s)
                listener()?.onConnectionFatalError(CatErrorCode.ICE_MEDIA_FAILED, "room_recovery_failed_$phase")
                return@launch
            }
            val room = s.room ?: return@launch
            s.quality.recovered()
            s.recovering = false
            s.schedule()
            observe(s, room)
            if (!s.allowed()) {
                s.role = CatRole.AUDIENCE
                s.relinquish()
            }
            s.output.mixer.interrupt(s.playback.interrupted)
            if (!s.syncRemotes(room)) return@launch
            if (s.masterMuted || (s.voiceMuted && !s.output.mixer.wantsPublish())) s.wantsMic = false
            if (RoomRecovery.resumeMic(s.role, s.wantsMic, s.allowed())) publish(s)
            Log.i("CatRTC", "room_recovered")
        }
    }

    private fun event(s: Session, room: Room, e: RoomEvent) {
        when (e) {
            is RoomEvent.ParticipantConnected -> s.peer(e.participant.identity?.value)
            is RoomEvent.ParticipantDisconnected -> s.forgetPeer(e.participant.identity?.value)
            is RoomEvent.TrackSubscribed -> s.subscribe(e.track, e.participant.identity?.value, e.publication.muted)
            is RoomEvent.TrackUnsubscribed -> s.unsubscribe(e.track)
            is RoomEvent.TrackMuted -> if (e.participant is RemoteParticipant && e.publication.kind == Track.Kind.AUDIO) {
                s.publicationChanged(e.publication)
                e.participant.identity?.value?.let { listener()?.onRemoteAudioMuted(it, true) }
            }
            is RoomEvent.TrackUnmuted -> if (e.participant === room.localParticipant) {
                reconcileMic(s)
            } else if (e.participant is RemoteParticipant && e.publication.kind == Track.Kind.AUDIO) {
                s.publicationChanged(e.publication)
                e.participant.identity?.value?.let { listener()?.onRemoteAudioMuted(it, false) }
            }
            is RoomEvent.TrackPublished -> if (e.participant === room.localParticipant) reconcileMic(s)
            is RoomEvent.Reconnecting -> {
                s.startup.stop()
                s.continuity.disconnected()
                s.quality.reconnecting()
            }
            is RoomEvent.Reconnected -> {
                s.mic?.takeIf { expectsSender(s, room, it) }?.let {
                    s.startup.start(SystemClock.elapsedRealtime(), System.currentTimeMillis() * 1000.0)
                }
                s.quality.recovered()
                if (s.voiceMuted) s.blockCapture()
                reconcileMic(s)
                s.syncRemotes(room)
            }
            is RoomEvent.ParticipantPermissionsChanged -> if (e.participant === room.localParticipant &&
                !s.allowed(e.newPermissions)) {
                (room.reconnectPolicy as? RoomRecovery)?.microphoneRevoked()
                s.role = CatRole.AUDIENCE
                stop(s, true)
            }
            is RoomEvent.ActiveSpeakersChanged -> listener()?.onActiveSpeakersVolume(e.speakers.mapNotNull {
                CatSpeakerVolume(it.identity?.value ?: return@mapNotNull null, (it.audioLevel * 255).roundToInt().coerceIn(0, 255))
            })
            is RoomEvent.Disconnected -> {
                val retry = (room.reconnectPolicy as? RoomRecovery)?.takeOfflineRecovery(e.reason) == true
                Log.w("CatRTC", "room_disconnected reason=${e.reason.name} recover=$retry")
                if (retry && gateway != null) recover(s, room, gateway)
                else {
                    close(s)
                    listener()?.onConnectionFatalError(CatErrorCode.ICE_MEDIA_FAILED, "room_disconnected_${e.reason.name}")
                }
            }
            else -> Unit
        }
    }

    fun role(role: CatRole, callback: (Boolean) -> Unit) {
        main.launch {
            val s = current
            if (s == null || !s.ready) { callback(false); return@launch }
            s.role = role
            if (role == CatRole.AUDIENCE) stop(s, true) { ok -> callback(ok && current === s) }
            else callback(true)
        }
    }

    // A full reconnect can republish a cached track after mute or seat release
    // ran against an empty publication list. Reapply the latest local intent.
    private fun reconcileMic(s: Session) {
        if (!s.sending()) return
        val drop = s.role == CatRole.AUDIENCE || !s.allowed()
        if (drop || !s.wantsMic || s.playback.interrupted) {
            val restore = !drop && s.wantsMic
            stop(s, drop)
            s.wantsMic = restore
        }
    }

    private fun stop(s: Session, unpublish: Boolean, done: (Boolean) -> Unit = {}) {
        ++s.intent
        s.startup.stop()
        s.wantsMic = false
        if (unpublish) s.relinquish()
        s.output.ear(false)
        s.output.mixer.gate(false, false)
        s.meters.speech.stop()
        if (s.recovering) { done(true); return }
        s.blockCapture()
        val source = s.room
        s.scope.launch {
            val ok = try {
                s.micLock.withLock {
                    if (s.room !== source) return@withLock true
                    val local = source?.localParticipant ?: return@withLock false
                    s.detachMic()
                    local.setMicrophoneEnabled(false)
                    if (unpublish) local.getTrackPublication(Track.Source.MICROPHONE)?.track?.let { local.unpublishTrack(it) }
                    !s.sending()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            if (!ok && current === s && s.room === source) {
                close(s)
                listener()?.onConnectionFatalError(CatErrorCode.AUDIO_DEVICE_BUSY, "microphone_stop_failed")
            }
            done(ok)
        }
    }

    private fun musicSession(): Session? = current?.takeIf { it.ready && it.media }

    private fun syncMusic(s: Session) {
        s.applyCard()
        if (!s.voiceMuted || s.masterMuted || current !== s || s.role != CatRole.BROADCASTER) return
        if (s.output.mixer.wantsPublish() && s.allowed()) {
            if (!s.wantsMic) publish(s)
        } else if (s.wantsMic) stop(s, false)
    }

    fun music(path: String, count: Int, callback: ((Int) -> Unit)?) {
        main.launch {
            val s = musicSession()
            if (s == null) {
                callback?.invoke(CatErrorCode.ENGINE_UNINITIALIZED)
                return@launch
            }
            if (!s.allowed() || s.role != CatRole.BROADCASTER) {
                callback?.invoke(CatErrorCode.PUBLISH_UNAUTHORIZED)
                return@launch
            }
            val id = ++s.songId
            val song = withContext(Dispatchers.IO) {
                try { PcmSong.read(path) } catch (_: Exception) { null }
            }
            val result = when {
                current !== s || s.songId != id -> CatErrorCode.ENGINE_UNINITIALIZED
                !s.allowed() || s.role != CatRole.BROADCASTER -> CatErrorCode.PUBLISH_UNAUTHORIZED
                song == null -> CatErrorCode.UNSUPPORTED
                else -> {
                    s.output.flush()
                    s.output.mixer.start(song, count)
                    s.output.start()
                    syncMusic(s)
                    CatErrorCode.OK
                }
            }
            callback?.invoke(result)
        }
    }

    fun pause(paused: Boolean) {
        main.launch {
            musicSession()?.let { s ->
                s.output.mixer.pause(paused)
                s.output.flush()
                syncMusic(s)
            }
        }
    }

    fun stopMusic() {
        main.launch {
            musicSession()?.let { s ->
                ++s.songId
                s.output.mixer.stop()
                s.output.flush()
                syncMusic(s)
            }
        }
    }

    fun musicVolume(volume: Int, publish: Boolean) {
        main.launch {
            musicSession()?.let { s ->
                if (publish) {
                    s.output.mixer.publish(volume)
                    syncMusic(s)
                } else {
                    s.output.mixer.playout(volume)
                    s.output.flush()
                }
            }
        }
    }
    fun position() = musicSession()?.output?.mixer?.position() ?: 0
    fun seek(ms: Int) {
        main.launch {
            musicSession()?.output?.let { it.mixer.seek(ms); it.flush() }
        }
    }
    fun playEffect(key: String, filePath: String, loops: Int, volume: Int): Boolean {
        val session = musicSession()?.takeUnless { it.playback.interrupted } ?: return false
        return session.output.playEffect(key, filePath, loops, volume)
    }
    fun stopEffect(key: String) { musicSession()?.output?.stopEffect(key) }
    fun effectVolume(key: String, volume: Int) { musicSession()?.output?.effects?.volume(key, volume) }

    fun voiceEffect(value: CatVoiceEffect) { musicSession()?.output?.mixer?.effect(value) }
    fun reverb(value: CatReverb) { musicSession()?.output?.mixer?.reverb(value) }
    fun earVolume(volume: Int) { musicSession()?.output?.mixer?.monitorVolume(volume) }
    fun ear(value: Boolean): Boolean {
        val s = musicSession() ?: return false
        if (value && (!s.sending() || s.voiceMuted || !s.allowed() || s.playback.interrupted)) return false
        if (value && s.activePlan?.direct == true) return false
        return s.output.ear(value)
    }

    fun muteVoice(mute: Boolean): Int {
        val s = current?.takeIf { it.ready } ?: return CatErrorCode.ENGINE_UNINITIALIZED
        if (s.masterMuted || s.role != CatRole.BROADCASTER || (!mute && !s.allowed()))
            return CatErrorCode.PUBLISH_UNAUTHORIZED
        main.launch {
            if (current !== s || s.masterMuted || (!mute && !s.allowed())) return@launch
            if (!s.media || !mute) { mute(mute); return@launch }
            s.voiceMuted = true
            s.blockCapture()
            s.output.ear(false)
            s.output.mixer.gate(s.sending(), false)
            s.meters.speech.stop()
            if (s.recovering) return@launch // resume music only after the fresh seat grant
            if (!s.masterMuted && s.output.mixer.wantsPublish()) syncMusic(s)
            else stop(s, false)
        }
        return CatErrorCode.OK
    }

    fun mute(muted: Boolean) {
        main.launch {
            val s = current?.takeIf { it.ready } ?: return@launch
            if (muted) {
                s.voiceMuted = true
                s.masterMuted = true
                stop(s, false)
            } else if (s.role == CatRole.BROADCASTER) {
                s.masterMuted = false
                s.voiceMuted = false
                publish(s)
            }
        }
    }

    private fun publish(s: Session) {
        main.launch {
            if (s.role != CatRole.BROADCASTER) return@launch
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                listener()?.onConnectionFatalError(CatErrorCode.MIC_PERMISSION_DENIED, "record_audio_denied")
                return@launch
            }
            if (s.recovering || s.playback.interrupted) { s.wantsMic = true; return@launch }
            val ticket = ++s.intent
            s.scope.launch {
                s.micLock.withLock {
                    val room = s.room ?: return@withLock
                    val local = room.localParticipant
                    fun valid() = current === s && s.room === room && s.intent == ticket && s.role == CatRole.BROADCASTER
                    var attempts = 40
                    while (valid() && !s.allowed() && attempts-- > 0) delay(75)
                    // Simultaneous remote subscriptions and the first microphone can request
                    // competing offers on a single connection. Let incoming sections bind first.
                    if (s.media && s.config.encryptionKey != null && valid() && s.allowed() &&
                        local.getTrackPublication(Track.Source.MICROPHONE) == null && room.remoteParticipants.isNotEmpty()) {
                        delay(kotlin.random.Random.nextLong(80, 161))
                        var remaining = 12
                        while (valid() && s.allowed() && remaining-- > 0 && room.remoteParticipants.values.any { peer ->
                            peer.trackPublications.values.any { it.kind == Track.Kind.AUDIO && !it.muted && it.track == null }
                        }) delay(20)
                    }
                    if (!valid()) return@withLock
                    if (!s.allowed()) {
                        listener()?.onConnectionFatalError(CatErrorCode.PUBLISH_UNAUTHORIZED, "seat_not_granted")
                        return@withLock
                    }
                    try {
                        s.wantsMic = true
                        // A replacement or republished track stays hard muted
                        // until the current authorization and AEC state are checked.
                        s.blockCapture()
                        check(withTimeout(10000) {
                            if (!s.stereoInput ||
                                local.getTrackPublication(Track.Source.MICROPHONE) != null) {
                                local.setMicrophoneEnabled(true)
                            } else {
                                val track = local.getOrCreateDefaultAudioTrack()
                                try {
                                    track.prewarm()
                                    track.start()
                                    val options = AudioTrackPublishOptions("catrtc-music-stereo", room.audioTrackPublishDefaults)
                                    local.publishAudioTrack(track, options)
                                } finally {
                                    if (local.getTrackPublication(Track.Source.MICROPHONE)?.track !== track) {
                                        track.stop()
                                        track.stopPrewarm()
                                    }
                                }
                            }
                        })
                        if (!valid() || !s.allowed()) {
                            local.setMicrophoneEnabled(false)
                            return@withLock
                        }
                        val mic = local.getTrackPublication(Track.Source.MICROPHONE)?.track as LocalAudioTrack
                        if (s.mic !== mic) {
                            s.detachMic()
                            s.mic = mic
                            // The same SSRC can outlive mute/resume. Android WebRTC
                            // timestamps RTCP reports in Unix microseconds.
                            s.meters.budget = AudioBudget(s.config.audioProfile, System.currentTimeMillis() * 1000.0)
                            if (s.media) {
                                val reseated = (room.reconnectPolicy as? RoomRecovery)
                                    ?.microphonePublished(s.config.encryptionKey != null) == true
                                s.startup.start(SystemClock.elapsedRealtime(), s.meters.budget!!.startedUs, reseated)
                            }
                            AudioSenderBudget.apply(mic, s.config.audioProfile.ceilingKbps)
                            if (s.media) mic.setAudioBufferCallback(s.meters.speech.capture)
                            if (s.media && s.meters.speech.echo == null) mic.addSink(s.meters.speech.input)
                            mic.addSink(s.meters.mic.sink)
                        }
                        if (s.media) {
                            if (s.voiceMuted) s.output.mixer.gate(true, false)
                            check(s.configureSuppression())
                            if (!s.voiceMuted) {
                                s.meters.speech.start(mic.options.echoCancellation)
                                s.output.mixer.gate(true, true)
                            }
                        }
                        if (!s.voiceMuted) s.openCapture()
                    } catch (e: Exception) {
                        if (isActive && valid()) {
                            stop(s, true)
                            listener()?.onConnectionFatalError(CatErrorCode.AUDIO_DEVICE_BUSY, "microphone_publish_failed")
                        }
                    }
                }
            }
        }
    }

    fun muteRemote(muted: Boolean) {
        main.launch {
            val s = current ?: return@launch
            s.playback.allMuted = muted
            s.applyPlayback()
        }
    }

    fun playback(uid: String, muted: Boolean? = null, volume: Int? = null) {
        main.launch {
            val s = current ?: return@launch
            if (uid == s.config.uid) return@launch
            s.playback.update(uid, muted, volume)
            s.applyPlayback(uid)
        }
    }

    private fun focusChanged(s: Session, change: Int) {
        if (change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK) return
        val lost = change < 0
        if (lost == s.playback.interrupted) {
            if (change == AudioManager.AUDIOFOCUS_LOSS) s.wantsMic = false
            return
        }
        s.playback.interrupted = lost
        s.output.mixer.interrupt(lost)
        if (lost) { s.output.effects.clear(); s.output.flush() }
        s.applyPlayback()
        if (lost && s.ready) {
            val resume = change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT && s.wantsMic
            stop(s, false)
            s.wantsMic = resume
        } else if (!lost && RoomRecovery.resumeMic(s.role, s.wantsMic, s.allowed())) {
            publish(s)
        }
        if (current === s) onInterruption(lost)
    }

    fun resumeMedia() {
        main.launch {
            val s = current?.takeIf { it.playback.interrupted } ?: return@launch
            val focus = s.focus ?: return@launch
            focus.start()
        }
    }

    fun updateToken(token: String) {
        main.launch {
            val s = current ?: return@launch
            if (s.config.validMediaToken(token)) {
                // LiveKit handles signaling refresh; gateway reports use the renewed bearer.
                s.config = s.config.copy(token = token)
                s.schedule()
            }
        }
    }

    private fun expectsSender(s: Session, room: Room, mic: LocalAudioTrack) =
        current === s && s.ready && s.media && !s.recovering && s.room === room && s.mic === mic &&
            room.state == Room.State.CONNECTED && !s.playback.interrupted && !s.masterMuted &&
            (!s.voiceMuted || s.output.mixer.wantsPublish()) && s.sending() &&
            RoomRecovery.resumeMic(s.role, s.wantsMic, s.allowed()) &&
            context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    private suspend fun stats(s: Session, room: Room) {
        while (current === s && s.room === room) {
            delay(1000)
            if (room.state != Room.State.CONNECTED) continue
            val listening = room.remoteParticipants.values.any { p ->
                p.trackPublications.values.any { it.track is RemoteAudioTrack && it.subscribed && !it.muted }
            }
            val ticket = s.intent
            val participantSid = room.localParticipant.sid.value
            val snap = s.meters.sample(room, s.role, s.sending(), listening, s.media, s::incoming, s.playback,
                s.sending() && !s.voiceMuted, s.mic)
            if (current !== s || s.room !== room || ticket != s.intent ||
                room.localParticipant.sid.value != participantSid) continue
            if (s.media) snap.continuity = s.continuity.take()
            val pending = gateway != null && s.startup.shouldCheck(s.meters.currentSender, snap) &&
                waitingForAnswer(room)
            if (current === s && s.room === room && ticket == s.intent && snap.role == s.role &&
                snap.muted == (!s.sending() || s.voiceMuted)) {
                val mic = s.mic
                val budget = s.meters.budget
                if (mic != null && budget != null && s.sending() && s.allowed()) {
                    snap.txTargetKbps = AudioSenderBudget.apply(mic, budget.kbps)
                }
                val now = SystemClock.elapsedRealtime()
                val action = if (mic != null && expectsSender(s, room, mic)) {
                    s.startup.observe(s.meters.currentSender.sender)
                    snap.publishWaitMs = s.startup.waiting(now)
                    val canRepair = snap.publishWaitMs != null && s.migration?.isActive != true &&
                        (snap.schedulerGapMs ?: 0L) < 250L &&
                        context.getSystemService(ConnectivityManager::class.java)?.activeNetwork != null
                    s.startup.next(now, pending, canRepair)
                } else null
                // Queue the observed timeout once, even behind an in-flight upload.
                // Both the wait value and the retry use this exact sample timestamp.
                enqueue(s, "stats", participantSid, snap)
                onSample(snap)
                for (remote in snap.remoteAudio) {
                    if (current !== s || s.room !== room) break
                    onRemoteSample(remote)
                }
                if (action != null && mic != null && ticket == s.intent && expectsSender(s, room, mic)) {
                    if (action != PublicationStartup.Action.EXHAUSTED && gateway != null) {
                        requestMigration(s, room, s.config, gateway, startupMic = mic,
                            verifyReseat = action == PublicationStartup.Action.VERIFY_RESEAT)
                    } else {
                        stop(s, true)
                        listener()?.onConnectionFatalError(CatErrorCode.ICE_MEDIA_FAILED, "audio_publish_timeout")
                    }
                }
            }
        }
    }

    private fun enqueue(s: Session, event: String, participantSid: String?, sample: CatMediaSample?) {
        val progress = s.quality.next(gateway?.telemetryCarrier, participantSid)
        sample?.callProgress = progress
        val client = gateway ?: return
        val cfg = s.config
        val source = s.room
        s.reports.submit { delivery ->
            val requested = client.reportTelemetry(cfg, event, sample, progress, delivery)
            if (requested && source != null && event != "leave") {
                withContext(Dispatchers.Main) { requestMigration(s, source, cfg, client) }
            }
        }
        if (event == "leave") s.reports.finish()
    }

    private fun close(s: Session) {
        if (current !== s) return
        val participantSid = s.room?.localParticipant?.sid?.value
        current = null
        s.job.cancel()
        s.output.close()
        s.detachMic()
        s.remoteTracks.keys.toList().forEach(s::unsubscribe)
        s.focus = null
        s.room?.release()
        s.releaseEcho()
        s.room = null
        if (s.ready) enqueue(s, "leave", participantSid, null)
        s.ready = false
    }

    fun leave(callback: (() -> Unit)?) {
        main.launch {
            joinAttempt++
            current?.let(::close)
            callback?.invoke()
        }
    }
}
