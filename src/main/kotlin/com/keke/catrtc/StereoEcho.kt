package com.keke.catrtc

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** The playback and microphone threads can run in different 10 ms bursts. */
internal class RenderQueue {
    private val blocks = Array(12) { ShortArray(960) }
    private var head = 0
    private var size = 0
    private var last = 0L

    private fun reserve(): ShortArray {
        if (size == blocks.size) {
            head = (head + 1) % blocks.size
            size--
        }
        last = System.nanoTime()
        return blocks[(head + size++) % blocks.size]
    }

    @Synchronized fun offer(samples: ShortArray) { samples.copyInto(reserve()) }

    @Synchronized fun offer(bytes: ByteArray, channels: Int) {
        if (channels !in 1..2 || bytes.size != channels * 960) return
        val next = reserve()
        // Android AudioTrack PCM16 is little-endian.
        for (i in next.indices) {
            val j = if (channels == 2) i * 2 else i and -2
            next[i] = ((bytes[j].toInt() and 255) or (bytes[j + 1].toInt() shl 8)).toShort()
        }
    }

    @Synchronized fun take(out: ShortArray): Boolean {
        if (System.nanoTime() - last > 120_000_000L) size = 0
        if (size == 0) return false
        blocks[head].copyInto(out)
        head = (head + 1) % blocks.size
        size--
        return true
    }

    @Synchronized fun clear() { size = 0 }
}

/** Microphone-only echo processing, before the stereo music bus. */
internal class StereoEcho private constructor(val echoEnabled: Boolean, private val noiseLevel: Int) : AutoCloseable {
    val nsEnabled = noiseLevel > 0
    private external fun createFilter(echo: Boolean, noiseLevel: Int): Long
    private external fun destroyFilter(handle: Long)
    private external fun cancelEcho(handle: Long, microphone: ShortArray, reference: ShortArray, aec: Boolean,
                                    ns: Boolean, music: Boolean, speaker: Boolean): Boolean

    private var handle = createFilter(echoEnabled, noiseLevel)
    val remote = RenderQueue()
    val local = RenderQueue()
    private val microphone = ShortArray(960)
    private val reference = ShortArray(960)
    private val accompaniment = ShortArray(960)
    private var processed = 0L

    private var neural = 0L
    private var dirty = false
    data class Activity(val frames: Long, val neuralFrames: Long)
    @Synchronized fun takeActivity() = Activity(processed, neural).also {
        processed = 0
        neural = 0
    }

    // Recreate the AEC, overlapped frame and model state only on a control
    // thread, never on the 10 ms callback. No previous voice crosses a mute.
    @Synchronized fun resetPath() {
        remote.clear()
        local.clear()
        if (handle != 0L && dirty) {
            val next = createFilter(echoEnabled, noiseLevel)
            destroyFilter(handle)
            handle = next
            dirty = false
        }
        microphone.fill(0)
        reference.fill(0)
        accompaniment.fill(0)
        processed = 0
        neural = 0
    }

    private fun runFilter(aec: Boolean, ns: Boolean, music: Boolean, speaker: Boolean = false) {
        dirty = true
        if (cancelEcho(handle, microphone, reference, aec, ns, music, speaker)) neural += 480
        processed += 480
    }

    /** Mono post-processor receives float PCM after WebRTC AEC and before music. */
    @Synchronized fun processMono(buffer: ByteBuffer, music: Boolean) {
        if (handle == 0L || buffer.isReadOnly || buffer.remaining() < 480 * 4) return
        for (i in 0 until 480) {
            val value = buffer.getFloat(buffer.position() + i * 4).toInt().coerceIn(-32768, 32767).toShort()
            microphone[2*i] = value
            microphone[2*i+1] = value
        }
        runFilter(false, true, music)
        for (i in 0 until 480) buffer.putFloat(buffer.position() + i * 4, microphone[2*i].toFloat())
    }

    @Synchronized fun process(buffer: ByteBuffer, channels: Int, aec: Boolean, ns: Boolean,
                             music: Boolean, speaker: Boolean) {
        if (handle == 0L) {
            for (i in 0 until 480 * channels) buffer.putShort(i * 2, 0)
            return
        }
        if (!remote.take(reference)) reference.fill(0)
        if (local.take(accompaniment)) {
            for (i in reference.indices) {
                reference[i] = (reference[i] + accompaniment[i]).coerceIn(-32768, 32767).toShort()
            }
        }
        check(buffer.order() == ByteOrder.nativeOrder())
        for (i in microphone.indices) {
            microphone[i] = buffer.getShort(if (channels == 2) i * 2 else i and -2)
        }
        runFilter(aec, ns, music, speaker)
        for (i in 0 until channels * 480) {
            buffer.putShort(i * 2, microphone[if (channels == 2) i else i * 2])
        }
    }

    @Synchronized override fun close() {
        destroyFilter(handle)
        handle = 0
        microphone.fill(0)
        reference.fill(0)
        accompaniment.fill(0)
        remote.clear()
        local.clear()
    }

    companion object {
        fun create(echo: Boolean, noiseLevel: Int): StereoEcho? = try {
            System.loadLibrary("catrtc_echo")
            StereoEcho(echo, noiseLevel).takeIf { it.handle != 0L }
        } catch (_: UnsatisfiedLinkError) {
            null // Negotiate mono and keep WebRTC AEC on devices without the native DSP.
        }
    }
}
