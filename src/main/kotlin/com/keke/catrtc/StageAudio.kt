package com.keke.catrtc

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

enum class CatVoiceEffect { ORIGINAL, BRIGHT, DEEP }
enum class CatReverb { OFF, ROOM, HALL }

data class CatMusicSample(
    val bgmState: String, val bgmPositionMs: Int, val bgmLocalVolume: Int,
    val bgmPublishVolume: Int, val bgmPublishing: Boolean, val earMonitoring: Boolean,
    val voiceEffect: CatVoiceEffect, val reverb: CatReverb, val txChannels: Int?
)

/** Decoded on Dispatchers.IO. Bounded, immutable PCM keeps disk I/O off the capture callback. */
internal class PcmSong private constructor(
    private val samples: ByteBuffer, val rate: Int, private val channels: Int
) {
    private val frames = samples.limit() / (2 * channels)
    val duration = (frames * 1_000L / rate).toInt()

    // Position in source samples with a fixed 48,000 denominator. No drift at 44.1 kHz.
    val end = frames * 48_000L
    fun value(position: Long, channel: Int): Float {
        val frame = (position / 48000).toInt()
        val index = (frame * channels + min(channel, channels - 1)) * 2
        val first = samples.getShort(index).toFloat()
        val rem = (position % 48000).toInt()
        val next = index + channels * 2
        if (rem == 0 || next >= samples.limit()) return first / 32768f
        return (first + (samples.getShort(next) - first) * (rem / 48000f)) / 32768f
    }

    companion object {
        fun read(path: String, maxBytes: Long = 64L shl 20): PcmSong {
            val file = File(path)
            require(file.isFile)
            return RandomAccessFile(file, "r").use { f ->
                fun uint() = Integer.reverseBytes(f.readInt()).toLong() and 0xffff_ffffL
                fun ushort() = java.lang.Short.reverseBytes(f.readShort()).toInt() and 0xffff
                require(f.readInt() == 0x52494646) // RIFF
                val end = uint() + 8
                require(end <= f.length() && f.readInt() == 0x57415645) // WAVE
                var channels = 0
                var rate = 0
                while (f.filePointer + 8 <= end) {
                    val id = f.readInt()
                    val size = uint()
                    val next = f.filePointer + size
                    require(next <= end)
                    when (id) {
                        0x666d7420 -> { // fmt
                            require(size >= 16 && ushort() == 1)
                            channels = ushort()
                            rate = uint().toInt()
                            require(channels in 1..2 && rate in 8_000..48_000)
                            require(uint() == rate * channels * 2L && ushort() == channels * 2 && ushort() == 16)
                        }
                        0x64617461 -> { // data
                            require(channels != 0 && size in 2..maxBytes && size % (channels * 2) == 0L)
                            val bytes = ByteArray(size.toInt())
                            f.readFully(bytes)
                            return@use PcmSong(ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN), rate, channels)
                        }
                    }
                    f.seek(next + size % 2)
                }
                throw IllegalArgumentException("Missing PCM data")
            }
        }
    }
}

/** Dual read heads crossfade over a short delay line to shift pitch without changing duration. */
private class VoiceProcessor {
    private val pitch = FloatArray(2048)
    private val early = FloatArray(1487)
    private val late = FloatArray(2441)
    private var write = 0
    private var head = 0.0
    private var e = 0
    private var l = 0

    fun clear() {
        pitch.fill(0f)
        early.fill(0f)
        late.fill(0f)
        head = 0.0
        write = 0
        e = 0
        l = 0
    }

    private fun read(phase: Double): Float {
        val pos = write + 2048 - 2 - phase * 1440
        val i = pos.toInt()
        val v = pitch[i and 2047]
        return v + (pitch[(i + 1) and 2047] - v) * (pos - i).toFloat()
    }

    fun apply(v: Float, effect: CatVoiceEffect, reverb: CatReverb): Float {
        var out = v
        if (effect != CatVoiceEffect.ORIGINAL) {
            pitch[write] = v
            val weight = (1.0 - abs(2 * head - 1)).toFloat()
            out = read(head) * weight + read(if (head < .5) head + .5 else head - .5) * (1 - weight)
            write = (write + 1) and 2047
            head += (if (effect == CatVoiceEffect.BRIGHT) -0.189207 else 0.159104) / 1440
            if (head < 0) head += 1 else if (head >= 1) head -= 1
        }
        if (reverb != CatReverb.OFF) {
            val a = early[e]
            val b = late[l]
            val feedback = if (reverb == CatReverb.ROOM) .28f else .5f
            early[e] = out + feedback * (a - b)
            late[l] = out + feedback * (a + b)
            e = (e + 1) % early.size
            l = (l + 1) % late.size
            out += feedback * .33f * (a + b)
        }
        return out
    }
}

internal fun limited(x: Float): Float {
    if (abs(x) <= .85f) return x
    return sign(x) * (.85f + .14f * tanh((abs(x) - .85f) / .14f))
}

/** Per-room two-bus mixer, synchronized only for in-memory work. LiveKit uses FloatS16. */
internal class StageAudio(
    private val local: (ShortArray, Boolean) -> Unit,
    private val ended: () -> Unit
) {
    private val voice = VoiceProcessor()
    private val stereo = ShortArray(960)
    private var song: PcmSong? = null
    private var point = 0L
    private var repeats = 0
    private var paused = false
    private var localVolume = 80
    private var publishVolume = 80
    private var earVolume = 50
    private var ear = false
    private var voiceEffect = CatVoiceEffect.ORIGINAL
    private var reverb = CatReverb.OFF
    private var direct = false
    @Synchronized fun setDirect(enable: Boolean) {
        voice.clear()
        direct = enable
    }
    private var mixed = false
    private var stereoVoicePeak = -1.0
    @Synchronized fun takeVoiceLevel(): Int? {
        val power = stereoVoicePeak
        stereoVoicePeak = -1.0
        return if (power < 0) null else ((10 * log10(max(1e-10, power)) + 60) * 100 / 60).roundToInt().coerceIn(0, 100)
    }
    private var channels: Int? = null
    private var track = false
    private var microphone = false
    private var suspended = false

    @Synchronized fun start(value: PcmSong, count: Int) {
        song = value
        point = 0
        repeats = if (count < 0) -1 else max(count, 1) - 1
        paused = false
    }
    @Synchronized fun pause(value: Boolean) { paused = value }
    @Synchronized fun interrupt(value: Boolean) { suspended = value }
    @Synchronized fun stop() { song = null; point = 0; paused = false }
    @Synchronized fun playout(volume: Int) { localVolume = volume.coerceIn(0, 100) }
    @Synchronized fun publish(volume: Int) { publishVolume = volume.coerceIn(0, 100) }
    @Synchronized fun monitor(value: Boolean) { ear = value }
    @Synchronized fun monitorVolume(volume: Int) { earVolume = volume.coerceIn(0, 100) }
    @Synchronized fun effect(value: CatVoiceEffect) {
        if (value != voiceEffect) voice.clear()
        voiceEffect = value
    }
    @Synchronized fun reverb(value: CatReverb) {
        if (value != reverb) voice.clear()
        reverb = value
    }
    @Synchronized fun position() = song?.let { (point / (48L * it.rate)).toInt() } ?: 0
    @Synchronized fun seek(ms: Int) {
        song?.let { point = ms.coerceIn(0, it.duration) * (48L * it.rate) }
    }
    @Synchronized fun onlyMusic() = track && !microphone && wantsPublish()
    @Synchronized fun wantsPublish() = song != null && !paused && !suspended && publishVolume > 0
    @Synchronized fun active() = song != null || ear
    @Synchronized fun gate(published: Boolean, allowMic: Boolean) {
        track = published
        microphone = published && allowMic
        if (!microphone) {
            voice.clear()
            stereoVoicePeak = -1.0
            ear = false
        }
        if (!published) { mixed = false; channels = null }
    }

    @Synchronized fun take() = CatMusicSample(
        if (song == null) "stopped" else if (paused || suspended) "paused" else "playing",
        position(), localVolume, publishVolume, mixed, ear,
        if (direct) CatVoiceEffect.ORIGINAL else voiceEffect, if (direct) CatReverb.OFF else reverb, channels
    ).also { mixed = false; channels = null }

    /** A local-only song follows the output clock while full mute has stopped capture. */
    @Synchronized fun localTick() {
        if (!track && song != null && !paused && !suspended) mix(null, 480, 0)
    }

    // Post-APM channel planes are native-order float samples. A mono tap must downmix.
    @Synchronized fun post(buffer: ByteBuffer, frames: Int, planes: Int) {
        if (!track || suspended) {
            for (i in 0 until frames * planes) buffer.putFloat(buffer.position() + i * 4, 0f)
            return
        }
        channels = planes
        mix(buffer, frames, planes)
    }

    private fun mix(pcm: ByteBuffer?, frames: Int, planes: Int) {
        val music = song?.takeUnless { paused }
        val localGain = localVolume / 100f
        val sendGain = publishVolume / 100f
        val monitor = ear && microphone
        val send = music != null && sendGain > 0 && pcm != null
        val effects = !direct && (voiceEffect != CatVoiceEffect.ORIGINAL || reverb != CatReverb.OFF)
        if (planes == 1 && microphone && music == null && !effects && !monitor) return
        val base = pcm?.position() ?: 0
        var hasMusic = music != null
        var index = -1
        var power = 0.0
        var left = 0f
        var right = 0f
        var v = 0f
        var routed = false
        for (i in 0 until 480) {
            val j = i * frames / 480
            val offset = base + j * 4
            if (j != index && pcm != null && microphone) {
                val a = pcm.getFloat(offset)
                val b = if (planes == 2) pcm.getFloat(offset + frames * 4) else a
                v = if (effects) voice.apply((a + b) / 65536f, voiceEffect, reverb) else (a + b) / 65536f
                left = if (effects) v else a / 32768f
                right = if (effects) v else b / 32768f
                power += .5 * (left * left + right * right)
            }
            var l = 0f
            var r = 0f
            if (music != null && hasMusic) {
                if (point >= music.end) {
                    if (repeats == 0) {
                        stop()
                        hasMusic = false
                        ended()
                    } else {
                        point = 0
                        if (repeats > 0) repeats--
                    }
                }
                if (hasMusic) {
                    l = music.value(point, 0)
                    r = music.value(point, 1)
                    point += music.rate
                    if (send) mixed = true
                }
            }
            if (pcm != null && j != index && (!microphone || effects || send)) {
                val first = if (planes == 1) (l + r) * .5f else l
                pcm.putFloat(offset, limited(left + first * sendGain) * 32768)
                if (planes == 2) pcm.putFloat(offset + frames * 4, limited(right + r * sendGain) * 32768)
            }
            if (monitor || (music != null && localGain > 0f)) {
                val sidetone = if (monitor) v * (earVolume / 100f) else 0f
                stereo[2 * i] = (limited(l * localGain + sidetone) * 32767).roundToInt().toShort()
                stereo[2 * i + 1] = (limited(r * localGain + sidetone) * 32767).roundToInt().toShort()
                routed = true
            }
            index = j
        }
        if (planes == 2 && microphone) stereoVoicePeak = max(stereoVoicePeak, power / frames)
        if (routed) local(stereo, monitor)
    }
}


/** Render-only effect bus. Never called by the publication mixer. */
internal class LocalEffects {
    private class Clip(val song: PcmSong, var repeats: Int, var gain: Float, var pos: Long = 0)
    private val clips = mutableMapOf<String, Clip>()
    @Synchronized fun active() = clips.isNotEmpty()
    @Synchronized fun play(key: String, song: PcmSong, loops: Int, volume: Int): Boolean {
        if (key.isBlank() || song.duration > 10000 || (key !in clips && clips.size >= 8)) return false
        clips[key] = Clip(song, if (loops < 0) -1 else loops.coerceAtLeast(1) - 1, volume.coerceIn(0, 100) / 100f)
        return true
    }
    @Synchronized fun volume(key: String, value: Int) { clips[key]?.gain = value.coerceIn(0, 100) / 100f }
    @Synchronized fun stop(key: String) = clips.remove(key) != null
    @Synchronized fun clear() { clips.clear() }

    @Synchronized fun mix(samples: ShortArray) {
        if (clips.isEmpty()) return
        val iterator = clips.values.iterator()
        while (iterator.hasNext()) {
            val clip = iterator.next()
            val song = clip.song
            for (i in samples.indices step 2) {
                for (c in 0..1) {
                    val addition = song.value(clip.pos, c) * clip.gain * 32768f
                    samples[i + c] = (samples[i + c] + addition).roundToInt().coerceIn(-32768, 32767).toShort()
                }
                clip.pos += song.rate
                if (clip.pos >= song.end) {
                    if (clip.repeats == 0) { iterator.remove(); break }
                    if (clip.repeats > 0) clip.repeats--
                    clip.pos -= song.end
                }
            }
        }
    }
}
