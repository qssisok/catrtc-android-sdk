package com.keke.catrtc.network

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.MediaRecorder
import android.os.SystemClock
import com.keke.catrtc.*
import io.livekit.android.*
import io.livekit.android.audio.AudioFocusHandler
import io.livekit.android.audio.AudioProcessorOptions
import io.livekit.android.e2ee.BaseKeyProvider
import io.livekit.android.e2ee.E2EEOptions
import io.livekit.android.events.RoomEvent
import io.livekit.android.events.collect
import io.livekit.android.room.Room
import io.livekit.android.room.participant.AudioTrackPublishDefaults
import io.livekit.android.room.participant.RemoteParticipant
import io.livekit.android.room.participant.ParticipantPermission
import io.livekit.android.room.track.*
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.math.roundToInt

/** Main-thread owner of one Room. A departed session cannot publish in a later room. */
internal class CatRoomTransport(
    private val context: Context,
    private val gateway: CatGatewayClient?,
    private val listener: () -> CatRtcEventListener?,
    private val onSample: (CatMediaSample) -> Unit
) {
    private val main = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var current: Session? = null
    private var upload: Job? = null
    private var remoteMuted = false

    private inner class Session(var config: CatRtcSessionConfig, val media: Boolean) {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Main.immediate)
        val micLock = Mutex()
        val peers = mutableSetOf<String>()
        val meters = CatMediaStatistics(context)
        var room: Room? = null
        var ready = false
        var role = if (media) CatRole.AUDIENCE else CatRole.BROADCASTER
        var intent = 0L
        var wantsMic = false
        var mic: LocalAudioTrack? = null
        var reminder: Job? = null
        val remoteTracks = mutableSetOf<RemoteAudioTrack>()
        fun detachMic() {
            meters.speech.stop()
            mic?.removeSink(meters.speech.input)
            mic?.removeSink(meters.mic.sink)
            mic = null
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
        fun subscribe(track: Track) {
            if (track is RemoteAudioTrack && remoteTracks.add(track)) {
                track.setVolume(if (remoteMuted) 0.0 else 1.0)
                track.addSink(meters.playback.sink)
            }
        }
        fun unsubscribe(track: Track) {
            if (track is RemoteAudioTrack && remoteTracks.remove(track)) track.removeSink(meters.playback.sink)
        }
        fun schedule() {
            reminder?.cancel()
            val exp = CatTokenExpiryScheduler.parseJwtExpirationUnix(config.token) ?: return
            reminder = scope.launch {
                delay(((exp - 120) * 1000 - System.currentTimeMillis()).coerceAtLeast(10))
                if (current === this@Session) listener()?.onTokenPrivilegeWillExpire()
            }
        }
    }

    private fun makeRoom(cfg: CatRtcSessionConfig, media: Boolean, speech: RoomSpeechMonitor): Room {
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
            echoCancellation = !direct && cfg.device3APolicy.aecMode != "off",
            noiseSuppression = !direct && cfg.device3APolicy.aiNsLevel > 0,
            autoGainControl = voice, highPassFilter = voice, typingNoiseDetection = false
        )
        val publish = AudioTrackPublishDefaults(
            audioBitrate = if (voice) 48000 else if (direct) 192000 else 128000,
            dtx = voice, red = true
        )
        val audio = if (media) AudioOptions(
            audioOutputType = AudioType.MediaAudioType(),
            audioProcessorOptions = AudioProcessorOptions(
                capturePostProcessor = speech.post,
                renderPreProcessor = if (capture.echoCancellation) speech.render else null
            ),
            audioHandler = AudioFocusHandler(context),
            disableCommunicationModeWorkaround = true,
            disableAudioPrewarming = true,
            javaAudioDeviceModuleCustomizer = {
                // Some devices report a narrowband native default even for USAGE_MEDIA.
                it.setSampleRate(48_000)
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setUseHardwareAcousticEchoCanceler(false)
                    .setUseHardwareNoiseSuppressor(false)
            }
        ) else AudioOptions(disableAudioPrewarming = true)
        return LiveKit.create(context, RoomOptions(e2eeOptions = encryption,
            audioTrackCaptureDefaults = capture, audioTrackPublishDefaults = publish),
            LiveKitOverrides(audioOptions = audio))
    }

    fun join(cfg: CatRtcSessionConfig, media: Boolean, callback: (Int) -> Unit) {
        main.launch {
            if (current != null || cfg.provider != "catrtc" || cfg.uid.isBlank() ||
                cfg.roomId.isBlank() || cfg.wsUrl.isNullOrBlank() || cfg.token.isBlank() ||
                (cfg.encryptionKey == null) != (cfg.encryptionSalt == null)) {
                callback(CatErrorCode.ENGINE_UNINITIALIZED)
                return@launch
            }
            val start = SystemClock.elapsedRealtime()
            val session = Session(cfg, media)
            current = session
            session.scope.launch connect@{
                for (endpoint in listOfNotNull(cfg.wsUrl, cfg.backupWsUrl).distinct().filter { it.isNotBlank() }) {
                    try {
                        val room = makeRoom(cfg, media, session.meters.speech)
                        session.room = room
                        withTimeout(15000) {
                            room.connect(endpoint, cfg.token, ConnectOptions(autoSubscribe = true, singlePeerConnection = false))
                            // The signal handshake can finish before the initial ICE connection.
                            while (room.state == Room.State.CONNECTING || room.state == Room.State.RECONNECTING) delay(25)
                        }
                        ensureActive()
                        check(room.state == Room.State.CONNECTED && room.name == cfg.roomId &&
                            room.localParticipant.identity?.value == cfg.uid)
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
                session.ready = true
                session.schedule()
                launch { room.events.collect { if (current === session) event(session, room, it) } }
                enqueue(cfg, "join", session.meters.sample(room, session.role, false, false, media))
                launch { stats(session, room) }
                listener()?.onJoinedRoom(cfg.roomId, cfg.uid, (SystemClock.elapsedRealtime() - start).toInt())
                if (current !== session) {
                    callback(CatErrorCode.ENGINE_UNINITIALIZED)
                    return@connect
                }
                room.remoteParticipants.values.toList().forEach { peer ->
                    session.peer(peer.identity?.value)
                    if (current !== session) {
                        callback(CatErrorCode.ENGINE_UNINITIALIZED)
                        return@connect
                    }
                    peer.trackPublications.values.forEach { it.track?.let(session::subscribe) }
                }
                if (!media) mute(false)
                callback(CatErrorCode.OK)
            }
        }
    }

    private fun event(s: Session, room: Room, e: RoomEvent) {
        when (e) {
            is RoomEvent.ParticipantConnected -> s.peer(e.participant.identity?.value)
            is RoomEvent.ParticipantDisconnected -> e.participant.identity?.value?.let {
                if (s.peers.remove(it)) listener()?.onRemoteUserLeft(it, 0)
            }
            is RoomEvent.TrackSubscribed -> s.subscribe(e.track)
            is RoomEvent.TrackUnsubscribed -> s.unsubscribe(e.track)
            is RoomEvent.TrackMuted -> if (e.participant is RemoteParticipant && e.publication.kind == Track.Kind.AUDIO)
                e.participant.identity?.value?.let { listener()?.onRemoteAudioMuted(it, true) }
            is RoomEvent.TrackUnmuted -> if (e.participant === room.localParticipant) {
                reconcileMic(s)
            } else if (e.participant is RemoteParticipant && e.publication.kind == Track.Kind.AUDIO) {
                e.participant.identity?.value?.let { listener()?.onRemoteAudioMuted(it, false) }
            }
            is RoomEvent.TrackPublished -> if (e.participant === room.localParticipant) reconcileMic(s)
            is RoomEvent.Reconnected -> reconcileMic(s)
            is RoomEvent.ParticipantPermissionsChanged -> if (e.participant === room.localParticipant &&
                !s.allowed(e.newPermissions)) {
                s.role = CatRole.AUDIENCE
                stop(s, true)
            }
            is RoomEvent.ActiveSpeakersChanged -> listener()?.onActiveSpeakersVolume(e.speakers.mapNotNull {
                CatSpeakerVolume(it.identity?.value ?: return@mapNotNull null, (it.audioLevel * 255).roundToInt().coerceIn(0, 255))
            })
            is RoomEvent.Disconnected -> {
                close(s)
                listener()?.onConnectionFatalError(CatErrorCode.ICE_MEDIA_FAILED, "room_disconnected")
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
        if (drop || !s.wantsMic) stop(s, drop)
    }

    private fun stop(s: Session, unpublish: Boolean, done: (Boolean) -> Unit = {}) {
        ++s.intent
        s.wantsMic = false
        s.meters.speech.stop()
        s.room?.setMicrophoneMute(true)
        s.scope.launch {
            val ok = try {
                s.micLock.withLock {
                    val local = s.room?.localParticipant ?: return@withLock false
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
            if (!ok && current === s) {
                close(s)
                listener()?.onConnectionFatalError(CatErrorCode.AUDIO_DEVICE_BUSY, "microphone_stop_failed")
            }
            done(ok)
        }
    }

    fun mute(muted: Boolean) {
        main.launch {
            val s = current?.takeIf { it.ready } ?: return@launch
            if (muted) { stop(s, false); return@launch }
            if (s.role != CatRole.BROADCASTER) return@launch
            if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                listener()?.onConnectionFatalError(CatErrorCode.MIC_PERMISSION_DENIED, "record_audio_denied")
                return@launch
            }
            val ticket = ++s.intent
            s.scope.launch {
                s.micLock.withLock {
                    val room = s.room ?: return@withLock
                    val local = room.localParticipant
                    fun valid() = current === s && s.intent == ticket && s.role == CatRole.BROADCASTER
                    var attempts = 40
                    while (valid() && !s.allowed() && attempts-- > 0) delay(75)
                    if (!valid()) return@withLock
                    if (!s.allowed()) {
                        listener()?.onConnectionFatalError(CatErrorCode.PUBLISH_UNAUTHORIZED, "seat_not_granted")
                        return@withLock
                    }
                    try {
                        s.wantsMic = true
                        room.setMicrophoneMute(false)
                        check(withTimeout(10000) { local.setMicrophoneEnabled(true) })
                        if (!valid() || !s.allowed()) {
                            local.setMicrophoneEnabled(false)
                            return@withLock
                        }
                        val mic = local.getTrackPublication(Track.Source.MICROPHONE)?.track as LocalAudioTrack
                        if (s.mic !== mic) {
                            s.detachMic()
                            s.mic = mic
                            if (s.media) {
                                s.meters.speech.start(mic.options.echoCancellation)
                                if (mic.options.echoCancellation) mic.addSink(s.meters.speech.input)
                            }
                            mic.addSink(s.meters.mic.sink)
                        }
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
            remoteMuted = muted
            current?.remoteTracks?.forEach { it.setVolume(if (muted) 0.0 else 1.0) }
        }
    }

    fun updateToken(token: String) {
        main.launch {
            val s = current ?: return@launch
            if (token.isNotBlank()) {
                // LiveKit handles signaling refresh; gateway reports use the renewed bearer.
                s.config = s.config.copy(token = token)
                s.schedule()
            }
        }
    }

    private suspend fun stats(s: Session, room: Room) {
        while (current === s) {
            delay(1000)
            if (room.state != Room.State.CONNECTED) continue
            val listening = room.remoteParticipants.values.any { p ->
                p.trackPublications.values.any { it.track is RemoteAudioTrack && it.subscribed && !it.muted }
            }
            val ticket = s.intent
            val snap = s.meters.sample(room, s.role, s.sending(), listening, s.media)
            if (current === s && ticket == s.intent && snap.role == s.role &&
                snap.muted == !s.sending()) {
                enqueue(s.config, "stats", snap)
                onSample(snap)
            }
        }
    }

    private fun enqueue(cfg: CatRtcSessionConfig, event: String, sample: CatMediaSample?) {
        val client = gateway ?: return
        if (event == "stats" && upload?.isActive == true) return
        val last = upload
        upload = main.launch(Dispatchers.IO) {
            last?.join()
            runCatching { client.reportTelemetry(cfg, event, sample) }
        }
    }

    private fun close(s: Session) {
        if (current !== s) return
        current = null
        s.job.cancel()
        s.detachMic()
        s.remoteTracks.toList().forEach(s::unsubscribe)
        s.room?.release()
        s.room = null
        if (s.ready) enqueue(s.config, "leave", null)
        s.ready = false
    }

    fun leave(callback: (() -> Unit)?) {
        main.launch {
            current?.let(::close)
            callback?.invoke()
        }
    }
}
