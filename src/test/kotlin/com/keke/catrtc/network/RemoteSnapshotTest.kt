package com.keke.catrtc.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteSnapshotTest {
    @Test
    fun fullReconnectRestoresPeersMissingConnectedEventsOnce() {
        val peers = mutableSetOf("one", "two", "three")
        val events = mutableListOf<String>()
        fun sync(vararg ids: String) = syncRemoteSet(
            peers, ids.toSet(), { true },
            { peers.remove(it); events.add("-$it") },
            { peers.add(it); events.add("+$it") }
        )
        // Old remote participants are disconnected, then part of the new
        // roster arrives as events before the full join snapshot.
        assertTrue(sync())
        assertTrue(sync("two"))
        assertTrue(sync("one", "two", "three"))
        assertTrue(sync("three", "one", "two"))
        assertEquals(listOf("-one", "-two", "-three", "+two", "+one", "+three"), events)
        assertEquals(setOf("one", "two", "three"), peers)
    }

    @Test
    fun replacedAudioTracksAreDetachedAndExistingTracksAreNotBoundTwice() {
        val bound = mutableSetOf("old", "same")
        val events = mutableListOf<String>()
        repeat(2) {
            assertTrue(syncRemoteSet(
                bound, setOf("same", "new"), { true },
                { bound.remove(it); events.add("-$it") },
                { bound.add(it); events.add("+$it") }
            ))
        }
        assertEquals(listOf("-old", "+new"), events)
        assertEquals(setOf("same", "new"), bound)
    }

    @Test
    fun leavingInsideAnEventAbortsRemainingCallbacks() {
        for (known in listOf(mutableSetOf<String>(), mutableSetOf("old", "old2"))) {
            var calls = 0
            fun onEvent(@Suppress("UNUSED_PARAMETER") id: String) { calls++ }
            assertFalse(syncRemoteSet(known, setOf("a", "b"), { calls == 0 }, ::onEvent, ::onEvent))
            assertEquals(1, calls)
        }
    }
}
