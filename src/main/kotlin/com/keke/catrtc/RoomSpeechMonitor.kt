package com.keke.catrtc

import android.media.AudioFormat
import io.livekit.android.audio.AudioBufferCallback
import io.livekit.android.audio.AudioProcessorInterface
import livekit.org.webrtc.AudioTrackSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

/**
 * WebRTC can suppress unrelated speech during adaptation to a strong sustained tone.
 * Keep the AEC running. Only supplement a collapsed post-AEC signal with energy
 * outside the periodic render component, never with an unfiltered copy of the microphone.
 * Capture and render callbacks can run on different threads.
 */
internal class RoomSpeechMonitor(
    private val mixer: StageAudio? = null,
    private val onStereoChanged: () -> Unit = {}
) {
    private companion object {
        const val N = 480
        const val MAX_AGE_NS = 30_000_000L
        // Android render callbacks can arrive in bursts, well ahead of playout.
        const val REFERENCE_AGE_NS = 120_000_000L
        const val REPEATING_BLOCK = -1.0
    }

    private val mic = FloatArray(N)
    private val previousRender = FloatArray(N)
    private val previousMic = FloatArray(N)
    private val template = FloatArray(N)
    private var templateFrames = 0
    private val basis = ToneBasis()
    private val analyzer = ToneBasis()
    private var fresh = false
    private var micAt = 0L
    @Volatile private var enabled = false
    private var aec = false
    private var referenceAt = 0L
    private var toneHz = 0.0
    private var steady = 0
    private var evidence = 0
    private var gain = 0.0
    private var corrected = 0
    private var peak = -1.0
    private var renderPeak = -1.0
    private var renderFrames = 0L

    @Synchronized fun takeRender(): PcmMeter.Reading {
        val level = if (renderFrames == 0L) null else
            ((10 * log10(max(1e-10, renderPeak / (32768.0 * 32768.0))) + 60) * 100 / 60)
                .roundToInt().coerceIn(0, 100)
        return PcmMeter.Reading(level, null, renderFrames).also {
            renderPeak = -1.0
            renderFrames = 0
        }
    }

    data class Reading(val level: Int?, val echo: Boolean?, val correctedFrames: Int)

    @Synchronized fun start(useAec: Boolean) {
        // A repeated unmute on the same publication must not discard a trained
        // echo path. Mute/detach call stop(), route changes call configure().
        if (enabled && aec == useAec) return
        stop()
        enabled = true
        aec = useAec
    }

    private val guardLeft = CatCaptureGuard()
    private val guardRight = CatCaptureGuard()
    private val left = FloatArray(N)
    private val right = FloatArray(N)
    private val agc = MicGain()
    private var plan: CardPlan? = null
    private var observed = false
    private var tonal = false
    private var feedback = false
    private var musicNow = false

    @Synchronized fun configure(next: CardPlan, webRtcAec: Boolean) {
        if (plan == next && aec == webRtcAec) return
        resetPath()
        plan = next
        aec = webRtcAec
        mixer?.setDirect(next.direct)
    }

    @Synchronized fun cardActivity(sample: CatMediaSample, sendingVoice: Boolean) {
        val p = plan ?: return
        sample.soundCardMode = p.mode
        if (sendingVoice && observed) {
            sample.externalInput = p.route.external
            sample.soundCardDirect = p.direct
            sample.agcEnabled = p.agc
            sample.musicDetected = tonal.takeUnless { p.direct }
            sample.feedbackSuppressed = feedback.takeUnless { p.direct }
            sample.aecEnabled = p.aec
            sample.nsEnabled = p.ns
        }
        observed = false
        tonal = false
        feedback = false
    }

    private fun detect(p: CardPlan, stereo: Boolean) {
        guardLeft.process(left, p.speaker)
        if (stereo) guardRight.process(right, p.speaker)
        musicNow = guardLeft.musicDetected || (stereo && guardRight.musicDetected)
        tonal = tonal || musicNow
        feedback = feedback || guardLeft.feedbackSuppressed || (stereo && guardRight.feedbackSuppressed)
    }

    @Synchronized private fun postMono(buffer: ByteBuffer) {
        // A stereo ADM with a mono WebRTC tap already passed through our PCM16 filter.
        if (!enabled || echo != null) return
        val p = plan ?: return
        observed = true
        if (p.direct) return
        val pos = buffer.position()
        for (i in left.indices) left[i] = buffer.getFloat(pos + i * 4)
        detect(p, false)
        if (guardLeft.feedbackSuppressed) for (i in left.indices) buffer.putFloat(pos + i * 4, left[i])
        if (p.ns) monoDenoiser?.processMono(buffer, musicNow)
        if (p.agc) {
            for (i in left.indices) left[i] = buffer.getFloat(pos + i * 4)
            agc.apply(left, null, musicNow)
            for (i in left.indices) buffer.putFloat(pos + i * 4, left[i])
        }
    }

    @Synchronized private fun processPcm(buffer: ByteBuffer, channels: Int, filter: StereoEcho?, captureNs: Long) {
        if (!enabled) {
            for (i in 0 until N * channels) buffer.putShort(i * 2, 0)
            return
        }
        val p = plan ?: return
        observed = true
        if (p.direct) return
        val stereo = channels == 2
        val stride = channels * 2
        for (i in left.indices) {
            left[i] = buffer.getShort(i * stride).toFloat()
            if (stereo) right[i] = buffer.getShort(i * stride + 2).toFloat()
        }
        detect(p, stereo)
        // This block's notch takes priority over speech recovery. The
        // telemetry flag accumulates past blocks and must not gate audio.
        val suppressingFeedback = guardLeft.feedbackSuppressed || (stereo && guardRight.feedbackSuppressed)
        if (suppressingFeedback) {
            for (i in left.indices) {
                buffer.putShort(i * stride, left[i].toInt().toShort())
                if (stereo) buffer.putShort(i * stride + 2, right[i].toInt().toShort())
            }
        }
        if (p.aec || p.ns) filter?.process(buffer, channels, p.aec, p.ns, musicNow,
            p.speaker && !suppressingFeedback, captureNs)
        if (p.agc) {
            for (i in left.indices) {
                left[i] = buffer.getShort(i * stride).toFloat()
                if (stereo) right[i] = buffer.getShort(i * stride + 2).toFloat()
            }
            agc.apply(left, if (stereo) right else null, musicNow)
            for (i in left.indices) {
                buffer.putShort(i * stride, left[i].roundToInt().toShort())
                if (stereo) buffer.putShort(i * stride + 2, right[i].roundToInt().toShort())
            }
        }
    }

    @Synchronized fun resetPath() {
        observed = false
        tonal = false
        feedback = false
        guardLeft.reset()
        guardRight.reset()
        agc.reset()
        left.fill(0f)
        right.fill(0f)
        echo?.resetPath()
        monoDenoiser?.resetPath()
        fresh = false
        mic.fill(0f)
        previousRender.fill(0f)
        previousMic.fill(0f)
        template.fill(0f)
        templateFrames = 0
        referenceAt = 0
        steady = 0
        toneHz = 0.0
        evidence = 0
        gain = 0.0
        corrected = 0
        peak = -1.0
        micAt = 0L
    }

    @Synchronized fun stop() {
        enabled = false
        resetPath()
    }

    @Synchronized fun take(): Reading {
        val stereoLevel = mixer?.takeVoiceLevel()
        val observed = enabled && (peak >= 0.0 || stereoLevel != null)
        val level = stereoLevel ?: if (observed) ((10 * log10(max(1e-10, peak / (32768.0 * 32768.0))) + 60) * 100 / 60)
            .roundToInt().coerceIn(0, 100) else null
        return Reading(level, aec.takeIf { observed }, corrected).also { peak = -1.0; corrected = 0 }
    }

    // AudioRecord can deliver this just after processing the corresponding 10 ms
    // block. Keep at most one fresh block, consumed once, and clear it on stop.
    val input = AudioTrackSink { data, bits, rate, channels, count, _ ->
        synchronized(this) {
            fresh = false
            if (!enabled || !aec || bits != 16 || rate != 48000 || channels !in 1..2 ||
                count != N || data.remaining() != N * 2 * channels) return@synchronized
            val order = data.order()
            data.order(ByteOrder.nativeOrder())
            for (i in mic.indices) {
                val pos = data.position() + i * channels * 2
                val first = data.getShort(pos).toFloat()
                mic[i] = if (channels == 1) first else (first + data.getShort(pos + 2)) * .5f
            }
            data.order(order)
            micAt = System.nanoTime()
            fresh = true
        }
    }

    // LiveKit's WebRTC processing buffers contain native float PCM, scaled as int16.
    private inner class Tap(private val output: Boolean) : AudioProcessorInterface {
        private var rate = 0
        private var planes = 0
        override fun getName() = if (output) "catrtc_render" else "catrtc_uplink"
        override fun isEnabled() = true
        override fun initializeAudioProcessing(sampleRateHz: Int, numChannels: Int) {
            planes = numChannels
            resetAudioProcessing(sampleRateHz)
        }
        override fun resetAudioProcessing(newRate: Int) {
            rate = newRate
            if (output) return
            val stereo = planes == 2
            val mono = planes == 1 && rate == 48000 && monoDenoiser != null
            if (stereoInput != stereo || monoNsReady != mono) {
                stereoInput = stereo
                monoNsReady = mono
                onStereoChanged()
            }
        }
        override fun processAudio(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
            // The WebRTC m150 JNI bridge exposes channels()[0] only. Never edit
            // this partial view of a stereo frame; the complete PCM16 callback owns it.
            if (!output && planes != 1) return
            if (rate !in 16000..48000 || numFrames != rate / 100 || planes !in 1..2 ||
                buffer.remaining() < numFrames * 4) return
            val order = buffer.order()
            buffer.order(ByteOrder.nativeOrder())
            try {
                if (output) reference(buffer, rate, numFrames)
                else {
                    processed(buffer, numFrames)
                    if (!buffer.isReadOnly) {
                        if (numFrames == N) postMono(buffer)
                        mixer?.post(buffer, numFrames, planes)
                    }
                }
            } finally { buffer.order(order) }
        }
    }

    @Volatile var monoNsReady = false
        private set
    @Volatile var stereoInput = false
        private set
    @Volatile var echo: StereoEcho? = null
    @Volatile var monoDenoiser: StereoEcho? = null
    val raw = PcmMeter()
    private val planes = ByteBuffer.allocate(2 * N * 4).order(ByteOrder.nativeOrder())
    val capture = object : AudioBufferCallback {
        override fun onBuffer(buffer: ByteBuffer, audioFormat: Int, channelCount: Int, sampleRate: Int,
                              bytesRead: Int, captureTimeNs: Long): Long {
            val filter = echo
            if (mixer == null || (!stereoInput && filter == null)) return captureTimeNs
            if (audioFormat != AudioFormat.ENCODING_PCM_16BIT || channelCount !in 1..2 ||
                sampleRate != 48000 || bytesRead != N * channelCount * 2 ||
                buffer.limit() < bytesRead || buffer.isReadOnly) {
                // Never let an unsupported microphone frame bypass the voice gate.
                if (!buffer.isReadOnly) for (i in 0 until minOf(buffer.limit(), bytesRead)) buffer.put(i, 0)
                return captureTimeNs
            }

            val order = buffer.order()
            val position = buffer.position()
            buffer.order(ByteOrder.nativeOrder())
            buffer.position(0)
            try {
                // AudioRecord's SamplesReadyCallback follows this callback and
                // already includes music. Meter both original channels here.
                raw.sink.onData(buffer, 16, sampleRate, channelCount, N, captureTimeNs)
                processPcm(buffer, channelCount, filter, captureTimeNs)
                if (!stereoInput || channelCount != 2) return captureTimeNs
                for (i in 0 until N) {
                    planes.putFloat(i * 4, buffer.getShort(i * 4).toFloat())
                    planes.putFloat((N + i) * 4, buffer.getShort(i * 4 + 2).toFloat())
                }
                mixer.post(planes, N, 2)
                for (i in 0 until N) {
                    buffer.putShort(i * 4, planes.getFloat(i * 4).roundToInt().toShort())
                    buffer.putShort(i * 4 + 2, planes.getFloat((N + i) * 4).roundToInt().toShort())
                }
            } finally {
                buffer.position(position)
                buffer.order(order)
            }
            return captureTimeNs
        }
    }

    val render: AudioProcessorInterface = Tap(true)
    val post: AudioProcessorInterface = Tap(false)

    private fun reference(data: ByteBuffer, rate: Int, size: Int) {
        var sum = 0.0
        for (i in 0 until size) {
            val v = data.getFloat(data.position() + i * 4).toDouble()
            sum += v * v
        }
        synchronized(this) {
            renderPeak = max(renderPeak, sum / size)
            renderFrames += size
            if (!enabled || !aec) return
        }
        val frequency = analyzer.detect(data, rate, size)
        val now = System.nanoTime()
        synchronized(this) {
            if (!enabled || !aec) return
            // A short loop with a phase jump is periodic but not sinusoidal. Require
            // consecutive blocks to agree within 1% RMS before trusting that model.
            var error = 0.0
            var energy = 0.0
            for (i in 0 until size) {
                val v = data.getFloat(data.position() + i * 4)
                val diff = v - previousRender[i]
                previousRender[i] = v
                error += diff * diff
                energy += v * v
            }
            val hz = when {
                frequency > 0 -> frequency
                energy > size * 400.0 * 400.0 && error < 0.0001 * energy -> REPEATING_BLOCK
                else -> 0.0
            }
            val same = hz != 0.0 && toneHz != 0.0 && abs(hz - toneHz) < 4 && now - referenceAt in 0..REFERENCE_AGE_NS
            if (!same) {
                templateFrames = 0
                evidence = 0
                gain = 0.0
            }
            steady = if (same) min(20, steady + 1) else 0
            toneHz = if (same && hz > 0) 0.8 * toneHz + 0.2 * hz else hz
            referenceAt = now
        }
    }

    // A delayed, reflected 10 ms loop still repeats every 10 ms. Estimate its
    // waveform at the mic, so neither the acoustic delay nor gain need be known.
    // Never restore stationary echo or replay the estimate during a quiet gap.
    // With clock drift or motion the loop can slide by a few samples each
    // block. A high correlation at any nearby delay is still likely echo.
    private fun followsLoop(): Boolean {
        var energy = 0.0
        for (i in 12 until N - 12 step 4) energy += mic[i] * mic[i]
        for (lag in -12..12) {
            var product = 0.0
            var previous = 0.0
            for (i in 12 until N - 12 step 4) {
                val v = previousMic[i + lag]
                product += mic[i] * v
                previous += v * v
            }
            if (product * product > 0.96 * energy * previous) return true
        }
        return false
    }

    private fun subtractLoop(raw: Double): Double {
        val correlated = templateFrames > 0 && followsLoop()
        var energy = 0.0
        var change = 0.0
        templateFrames = min(16, templateFrames + 1)
        for (i in mic.indices) {
            val v = mic[i]
            val delta = v - previousMic[i]
            previousMic[i] = v
            change += delta * delta
            template[i] += (v - template[i]) / templateFrames
            val residual = v - template[i]
            mic[i] = residual
            energy += residual * residual
        }
        return if (!correlated && templateFrames >= 4 && change > 0.025 * raw && energy < 1.8 * raw) energy else 0.0
    }

    @Synchronized private fun processed(data: ByteBuffer, size: Int) {
        if (!enabled) return
        var power = 0.0
        val pos = data.position()
        for (i in 0 until size) {
            val v = data.getFloat(pos + i * 4).toDouble()
            power += v * v
        }
        val now = System.nanoTime()
        val allowed = aec && !data.isReadOnly && size == N && fresh && steady >= 6 &&
            now - micAt in 0..MAX_AGE_NS && now - referenceAt in 0..REFERENCE_AGE_NS
        fresh = false
        if (allowed) {
            var raw = 0.0
            for (v in mic) raw += v * v
            val residual = if (toneHz == REPEATING_BLOCK) subtractLoop(raw) else {
                // Fit both quadratures, independent of the loudspeaker delay/phase.
                basis.prepare(toneHz, 48000, N)
                basis.subtract(mic)
            }
            val near = power < N * 90.0 * 90.0 && residual > N * 180.0 * 180.0 && residual > 0.16 * raw
            val collapsed = near && residual > power * 500
            evidence = if (collapsed) min(16, evidence + 2) else max(0, evidence - 1)
            if (near && evidence >= 10) {
                val next = min(0.85, gain + 0.30)
                power = 0.0
                for (i in mic.indices) {
                    val offset = pos + i * 4
                    val mix = gain + (next - gain) * (i + 1) / N
                    val v = ((1 - mix) * data.getFloat(offset) + mix * mic[i]).coerceIn(-32768.0, 32767.0)
                    data.putFloat(offset, v.toFloat())
                    power += v * v
                }
                gain = next
                corrected++
            } else gain = 0.0
        } else {
            gain = 0.0
            evidence = 0
        }
        peak = max(peak, power / size)
    }

    /** Least squares projection onto a single sinusoid. No allocation on the audio thread. */
    private class ToneBasis {
        private val c = DoubleArray(N)
        private val s = DoubleArray(N)
        private var cc = 0.0
        private var ss = 0.0
        private var cs = 0.0
        private var a = 0.0
        private var b = 0.0

        fun prepare(hz: Double, rate: Int, size: Int) {
            val step = 2 * PI * hz / rate
            val x = cos(step)
            val y = sin(step)
            var u = 1.0
            var v = 0.0
            cc = 0.0; ss = 0.0; cs = 0.0
            for (i in 0 until size) {
                c[i] = u; s[i] = v
                cc += u*u; ss += v*v; cs += u*v
                val next = u*x - v*y
                v = u*y + v*x
                u = next
            }
        }

        private fun fit(x: Double, y: Double) {
            val det = cc * ss - cs * cs
            a = (ss * x - cs * y) / det
            b = (cc * y - cs * x) / det
        }

        fun detect(data: ByteBuffer, rate: Int, size: Int): Double {
            val pos = data.position()
            val lag = rate / 8000
            var energy = 0.0
            var product = 0.0
            for (i in lag until size - lag) {
                val mid = data.getFloat(pos + i*4).toDouble()
                energy += mid * mid
                product += mid * (data.getFloat(pos + (i-lag)*4) + data.getFloat(pos + (i+lag)*4))
            }
            if (energy < size * 400.0 * 400.0) return 0.0
            val hz = acos((product / (2 * energy)).coerceIn(-1.0, 1.0)) * rate / (2 * PI * lag)
            if (hz !in 180.0..3300.0) return 0.0
            prepare(hz, rate, size)
            var x = 0.0; var y = 0.0
            energy = 0.0
            for (i in 0 until size) {
                val v = data.getFloat(pos + i*4).toDouble()
                x += v*c[i]; y += v*s[i]; energy += v*v
            }
            fit(x, y)
            return if (x*a + y*b > 0.985 * energy) hz else 0.0
        }

        fun subtract(samples: FloatArray): Double {
            var x = 0.0; var y = 0.0
            for (i in samples.indices) {
                x += samples[i]*c[i]; y += samples[i]*s[i]
            }
            fit(x, y)
            var energy = 0.0
            for (i in samples.indices) {
                val v = samples[i] - (a*c[i] + b*s[i])
                samples[i] = v.toFloat()
                energy += v*v
            }
            return energy
        }
    }
}
