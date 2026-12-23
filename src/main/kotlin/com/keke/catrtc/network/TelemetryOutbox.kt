package com.keke.catrtc.network

import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** A single writer per call. Never hold up RTP collection or the UI for telemetry. */
internal class TelemetryOutbox(
    private val scope: CoroutineScope,
    private val monotonicMs: () -> Long,
    private val waitMs: suspend (Long) -> Unit = { delay(it) }
) {
    class HttpFailure(val status: Int) : IllegalStateException("Gateway HTTP $status")
    data class Delivery(val sampledAtMs: Long, val attempt: Int, val replayed: Boolean)
    private class Entry(val epochMs: Long, val created: Long, val send: suspend (Delivery) -> Unit)
    private val pending = Channel<Entry>(64, BufferOverflow.DROP_OLDEST)
    private val writer = scope.launch(Dispatchers.IO) {
        for (item in pending) {
            for (attempt in 1..32) {
                val age = monotonicMs() - item.created
                if (age !in 0L..45_000L) break
                try {
                    item.send(Delivery(item.epochMs, attempt, attempt > 1 || age >= 1000L))
                    break
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    if (e !is IOException && !(e is HttpFailure &&
                                (e.status == 408 || e.status == 429 || e.status in 500..599))) break
                }
                waitMs(minOf(2000L, 200L shl minOf(4, attempt - 1)))
            }
        }
    }

    fun submit(send: suspend (Delivery) -> Unit) {
        pending.trySend(Entry(System.currentTimeMillis(), monotonicMs(), send))
    }

    fun finish() {
        pending.close()
        scope.launch(Dispatchers.IO) {
            withTimeoutOrNull(5000) { writer.join() } ?: writer.cancel()
        }
    }
}
