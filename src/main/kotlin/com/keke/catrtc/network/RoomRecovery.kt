package com.keke.catrtc.network

import com.keke.catrtc.CatRole
import com.keke.catrtc.CatRtcSessionConfig
import io.livekit.android.events.DisconnectReason
import io.livekit.android.room.network.DefaultReconnectPolicy
import io.livekit.android.room.network.ReconnectContext
import io.livekit.android.room.network.ReconnectPolicy
import kotlin.time.Duration

/** LiveKit owns all online retries. Do not queue competing socket opens while the app is offline. */
internal class RoomRecovery(
    private val offline: () -> Boolean,
    private val native: ReconnectPolicy = DefaultReconnectPolicy()
) : ReconnectPolicy {
    @Volatile private var stoppedOffline = false

    override fun getNextRetryDelay(context: ReconnectContext): Duration? {
        if (!offline()) return native.getNextRetryDelay(context)
        stoppedOffline = true
        return null
    }

    // LiveKit 2.32 reports UNKNOWN_REASON when its retry policy returns null.
    // Never walk back a server removal, duplicate identity, or explicit leave.
    fun canRecover(reason: DisconnectReason) =
        stoppedOffline && reason == DisconnectReason.UNKNOWN_REASON

    companion object {
        const val WINDOW_MS = 30_000L
        fun matches(old: CatRtcSessionConfig, fresh: CatRtcSessionConfig): Boolean =
            old.appId == fresh.appId && old.mediaRoomId == fresh.mediaRoomId &&
                fresh.provider == "catrtc" && old.uid == fresh.uid && old.roomId == fresh.roomId &&
                fresh.routeVersion >= old.routeVersion && !fresh.wsUrl.isNullOrBlank() && fresh.token.isNotBlank() &&
                (old.encryptionKey == null || fresh.encryptionKey != null)

        // Only a newer, gateway-issued ticket may initiate a node handoff.
        // Ordinary offline recovery can rejoin the same node and version.
        fun migration(old: CatRtcSessionConfig, fresh: CatRtcSessionConfig): Boolean =
            matches(old, fresh) && fresh.routeVersion > old.routeVersion

        fun resumeMic(role: CatRole, wantsMic: Boolean, allowed: Boolean): Boolean =
            role == CatRole.BROADCASTER && wantsMic && allowed
    }
}
