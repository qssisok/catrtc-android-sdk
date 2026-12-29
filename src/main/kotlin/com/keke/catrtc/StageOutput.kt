package com.keke.catrtc

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Process
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicLong

/** A short nonblocking queue separates AudioTrack writes from WebRTC capture. */
internal class StageOutput(context: Context, ended: () -> Unit) : AutoCloseable {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val attributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()
    private class Block {
        val samples = ShortArray(960)
        var monitor = false
        var revision = 0L
    }
    private val free = ArrayBlockingQueue<Block>(5).apply { repeat(5) { add(Block()) } }
    private val pending = ArrayBlockingQueue<Block>(5)
    private val revision = AtomicLong()
    private val silence = ShortArray(960)
    @Volatile private var closed = false
    @Volatile private var track: AudioTrack? = null
    @Volatile private var monitorRequested = false
    @Volatile var onPlayback: ((ShortArray) -> Unit)? = null
    val mixer = StageAudio(::enqueue, ended)
    val effects = LocalEffects()

    fun playEffect(key: String, path: String, loops: Int, volume: Int): Boolean {
        if (closed || key.isBlank() || path.isBlank()) return false
        val clip = try { PcmSong.read(path, 2L shl 20) } catch (_: Exception) { return false }
        if (closed || !effects.play(key, clip, loops, volume)) return false
        start()
        return true
    }

    fun stopEffect(key: String) {
        if (effects.stop(key)) flush()
    }
    private val worker = lazy {
        Thread(::run, "CatRTC-LocalMix").apply { isDaemon = true; start() }
    }

    fun start() { if (!closed) worker.value }
    fun flush() { revision.incrementAndGet() }

    private fun enqueue(samples: ShortArray, monitor: Boolean) {
        val block = free.poll() ?: return
        block.revision = revision.get()
        block.monitor = monitor
        samples.copyInto(block.samples)
        if (!pending.offer(block)) free.offer(block)
    }

    private fun safe(type: Int?) = type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
        type == AudioDeviceInfo.TYPE_WIRED_HEADSET || type == AudioDeviceInfo.TYPE_USB_HEADSET

    fun ear(enable: Boolean): Boolean {
        if (!enable) {
            monitorRequested = false
            mixer.monitor(false)
            flush()
            return true
        }
        if (closed || !runCatching {
                if (Build.VERSION.SDK_INT >= 33) safe(audio.getAudioDevicesForAttributes(attributes).singleOrNull()?.type)
                else safe(track?.routedDevice?.type)
            }.getOrDefault(false)) return false
        monitorRequested = true
        start()
        return true
    }

    private fun open(): AudioTrack {
        val channel = AudioFormat.CHANNEL_OUT_STEREO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        val size = maxOf(AudioTrack.getMinBufferSize(48000, channel, pcm), 1920 * 2)
        return AudioTrack.Builder().setAudioAttributes(attributes)
            .setAudioFormat(AudioFormat.Builder().setSampleRate(48000).setChannelMask(channel).setEncoding(pcm).build())
            .setBufferSizeInBytes(size).setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY).build()
    }

    private fun run() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        var seen = revision.get()
        try {
            while (!closed) {
                if (!mixer.active() && !effects.active() && !monitorRequested && pending.isEmpty()) {
                    track?.release()
                    track = null
                    Thread.sleep(10)
                    continue
                }
                val sink = track ?: open().also { track = it; it.play() }
                if (seen != revision.get()) {
                    sink.pause()
                    sink.flush()
                    seen = revision.get()
                    sink.play()
                }
                if (monitorRequested) {
                    val route = sink.routedDevice
                    if (route != null && !safe(route.type)) ear(false)
                    else if (route != null) mixer.monitor(true)
                }
                mixer.localTick()
                val block = pending.poll()
                try {
                    if (block != null && block.revision != seen) continue
                    if (block?.monitor == true && (!monitorRequested || !safe(sink.routedDevice?.type))) {
                        ear(false)
                        continue
                    }
                    val samples = block?.samples ?: silence
                    if (block == null) samples.fill(0)
                    effects.mix(samples)
                    val written = sink.write(samples, 0, samples.size, AudioTrack.WRITE_BLOCKING)
                    if (written == samples.size) onPlayback?.invoke(samples)
                    if (written < 0) {
                        ear(false)
                        sink.release()
                        track = null
                        Thread.sleep(25)
                    }
                } finally {
                    if (block != null) free.offer(block)
                }
            }
        } catch (_: InterruptedException) {
            // Session closed.
        } catch (_: IllegalStateException) {
            ear(false)
        } finally {
            track?.release()
            track = null
        }
    }

    override fun close() {
        closed = true
        effects.clear()
        ear(false)
        mixer.gate(false, false)
        mixer.stop()
        if (worker.isInitialized()) worker.value.interrupt()
    }
}
