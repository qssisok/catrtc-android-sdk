package com.keke.catrtc.network

import com.keke.catrtc.CatRole
import com.keke.catrtc.CatRtcSessionConfig
import io.livekit.android.events.DisconnectReason
import io.livekit.android.room.network.ReconnectContext
import org.junit.Assert.*
import org.junit.Test
import kotlin.time.Duration

class RoomRecoveryTest {
    private val attempt = ReconnectContext(0, Duration.ZERO)
    private val session = CatRtcSessionConfig("catrtc", "123", "456", "token", "ws://example.com", null, null,
        encryptionKey = "test", encryptionSalt = "test")

    @Test fun everyNewFactoryGetsStereoDecodeAfterReleaseOrFallback() {
        var trials = ""
        for (fec in listOf(false, false, true, true)) {
            val result = RoomAudioRuntime.create(fec, true, { trials = it }) {
                assertTrue("WebRTC-IceHandshakeDtls/Enabled/" in trials)
                assertEquals(fec, "WebRTC-FlexFEC-03-Advertised/Enabled/WebRTC-FlexFEC-03/Enabled/" in trials)
                "WebRTC-Audio-OpusDecodeStereoByDefault/Enabled/" in trials
            }
            assertTrue(result)
            trials = ""
        }
    }

    @Test fun roomDelayEstimatorIsRestoredOnRecoveryAndClearedForCalls() {
        val baseline = "WebRTC-IceHandshakeDtls/Enabled/WebRTC-Audio-OpusDecodeStereoByDefault/Enabled/"
        val estimator = "WebRTC-Audio-NetEqDelayManagerConfig/quantile:0.95,forget_factor:0.97,resample_interval_ms:40/"
        var installed = ""
        for (room in listOf(true, true, false, true)) {
            RoomAudioRuntime.create(false, room, { installed = it }) {
                assertEquals(if (room) baseline + estimator else baseline, installed)
            }
        }
    }

    @Test fun onlyFirstEncryptedPublicationAfterActualRevocationIsEligible() {
        val policy = RoomRecovery({ false })
        policy.microphoneRevoked()
        repeat(10) { assertFalse(policy.microphonePublished(true)) }
        policy.microphoneRevoked()
        assertTrue(policy.microphonePublished(true))
        assertFalse(policy.microphonePublished(true))
        policy.microphoneRevoked()
        assertFalse(policy.microphonePublished(false))
        assertFalse(policy.microphonePublished(true))
        assertFalse(RoomRecovery({ false }).microphonePublished(true))
    }

    @Test fun replacementTicketCannotCrossAnAppOrPhysicalRoom() {
        val old = session.copy(appId = "first", mediaRoomId = "first-123", routeVersion = 5)
        val ticket = old.copy(token = "fresh")
        assertTrue(RoomRecovery.matches(old, ticket))
        assertFalse(RoomRecovery.matches(old, ticket.copy(appId = "second")))
        assertFalse(RoomRecovery.matches(old, ticket.copy(mediaRoomId = "second-123")))
        assertFalse(RoomRecovery.matches(old, ticket.copy(routeVersion = 4)))
        assertFalse(RoomRecovery.matches(old, ticket.copy(encryptionKey = null)))
    }

    @Test fun retainsNativePolicyWhileConnected() {
        val policy = RoomRecovery({ false })
        assertNotNull(policy.getNextRetryDelay(attempt))
        assertFalse(policy.takeOfflineRecovery(DisconnectReason.UNKNOWN_REASON))
    }

    @Test fun offlineStopsNativeSocketsAndNeverOverridesRemovalOrDuplicate() {
        for (reason in DisconnectReason.values()) {
            val policy = RoomRecovery({ true })
            assertNull(policy.getNextRetryDelay(attempt))
            assertEquals(reason.name, reason == DisconnectReason.UNKNOWN_REASON, policy.takeOfflineRecovery(reason))
            assertFalse(policy.takeOfflineRecovery(DisconnectReason.UNKNOWN_REASON))
        }
    }

    @Test fun newRoomCanRecoverImmediatelyAfterRepairOrMigration() {
        // A replacement room can genuinely lose connectivity before the old
        // room's 30 second recovery window would have elapsed.
        val previous = RoomRecovery({ false })
        assertFalse(previous.takeOfflineRecovery(DisconnectReason.UNKNOWN_REASON))
        repeat(2) {
            val replacement = RoomRecovery({ true })
            assertNull(replacement.getNextRetryDelay(attempt))
            assertTrue(replacement.takeOfflineRecovery(DisconnectReason.UNKNOWN_REASON))
            assertFalse(replacement.takeOfflineRecovery(DisconnectReason.UNKNOWN_REASON))
        }
        assertEquals(30_000L, RoomRecovery.WINDOW_MS)
    }

    @Test fun lateRetryCannotRearmAClosedRoom() {
        val policy = RoomRecovery({ true })
        assertFalse(policy.takeOfflineRecovery(DisconnectReason.UNKNOWN_REASON))
        assertNull(policy.getNextRetryDelay(attempt))
        assertFalse(policy.takeOfflineRecovery(DisconnectReason.UNKNOWN_REASON))
    }

    @Test fun neverResumesAnOldSeatOrMutedMic() {
        assertFalse(RoomRecovery.resumeMic(CatRole.AUDIENCE, true, true))
        assertFalse(RoomRecovery.resumeMic(CatRole.BROADCASTER, true, false))
        assertFalse(RoomRecovery.resumeMic(CatRole.BROADCASTER, false, true))
        assertTrue(RoomRecovery.resumeMic(CatRole.BROADCASTER, true, true))
    }

    @Test fun rejectsChangedIdentityProviderOrDowngrade() {
        assertTrue(RoomRecovery.matches(session, session.copy(token = "new")))
        assertFalse(RoomRecovery.matches(session, session.copy(uid = "999")))
        assertFalse(RoomRecovery.matches(session, session.copy(roomId = "789")))
        assertFalse(RoomRecovery.matches(session, session.copy(provider = "agora")))
        assertFalse(RoomRecovery.matches(session, session.copy(encryptionKey = null, encryptionSalt = null)))
    }

    @Test fun nodeMigrationRequiresFreshRouteAndSameAuthenticatedRoom() {
        val old = session.copy(routeVersion=12, nodeId="node-a", region="west")
        val next = old.copy(routeVersion=13, nodeId="node-b", region="east")
        assertTrue(RoomRecovery.migration(old, next))
        assertFalse(RoomRecovery.migration(old, next.copy(routeVersion=12)))
        assertFalse(RoomRecovery.migration(old, next.copy(routeVersion=11)))
        assertFalse(RoomRecovery.migration(old, next.copy(uid="someone")))
        assertFalse(RoomRecovery.migration(old, next.copy(roomId="another")))
        assertFalse(RoomRecovery.migration(old, next.copy(provider="agora")))
        assertFalse(RoomRecovery.migration(old, next.copy(token="")))
        assertFalse(RoomRecovery.migration(old, next.copy(encryptionKey=null,encryptionSalt=null)))
        assertTrue(RoomRecovery.matches(old, old.copy(token="new")))
    }
}
