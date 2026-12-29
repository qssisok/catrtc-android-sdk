package com.keke.catrtc

import android.media.AudioAttributes
import android.media.AudioDeviceInfo as Device
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Build
import kotlin.math.*

internal data class Software3A(val aec: Boolean, val ans: Boolean, val agc: Boolean)
internal data class CardRequest(val mode: String = "auto", val preferences: Software3A? = null)

internal data class CardRoute(
    val input: Int? = null, val output: Int? = null,
    val inputId: Int? = null, val outputId: Int? = null
) {
    val external: Boolean? get() = input?.let {
        it == Device.TYPE_USB_DEVICE || it == Device.TYPE_USB_ACCESSORY ||
            it == Device.TYPE_LINE_ANALOG || it == Device.TYPE_LINE_DIGITAL || it == Device.TYPE_USB_HEADSET
    }
    private val isolated get() = when (output) {
        Device.TYPE_USB_DEVICE, Device.TYPE_USB_ACCESSORY, Device.TYPE_USB_HEADSET,
        Device.TYPE_WIRED_HEADPHONES, Device.TYPE_WIRED_HEADSET,
        Device.TYPE_LINE_ANALOG, Device.TYPE_LINE_DIGITAL -> true
        else -> false
    }

    fun plan(request: CardRequest, cfg: CatRtcSessionConfig): CardPlan {
        val auto = request.mode == "auto" && cfg.audioProfile == CatAudioProfile.STUDIO_DIRECT &&
            input != Device.TYPE_USB_HEADSET
        val direct = external == true && isolated && (auto || request.mode == "direct")
        val pref = request.preferences ?: Software3A(
            cfg.audioProfile == CatAudioProfile.STUDIO_DIRECT || cfg.device3APolicy.aecMode != "off",
            cfg.audioProfile == CatAudioProfile.STUDIO_DIRECT || cfg.device3APolicy.aiNsLevel > 0,
            cfg.audioProfile == CatAudioProfile.VOICE_CHAT
        )
        val speaker = output == Device.TYPE_BUILTIN_SPEAKER || output == Device.TYPE_BUILTIN_SPEAKER_SAFE
        return CardPlan(request.mode, this, direct, speaker, !direct && (pref.aec || !isolated),
            !direct && pref.ans, !direct && pref.agc)
    }

    companion object {
        // Use the active recording and media route. An attached device may be idle
        // or output-only. Ambiguous or unavailable paths must not enable bypass.
        fun read(audio: AudioManager): CardRoute {
            val mic = runCatching {
                audio.activeRecordingConfigurations.singleOrNull()?.takeIf {
                    it.clientAudioSource == MediaRecorder.AudioSource.MIC &&
                        (Build.VERSION.SDK_INT < 29 || !it.isClientSilenced)
                }?.audioDevice
            }.getOrNull()
            val sink = runCatching {
                if (Build.VERSION.SDK_INT >= 33) {
                    audio.getAudioDevicesForAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build()).singleOrNull()
                } else if (Build.VERSION.SDK_INT >= 31) {
                    audio.activePlaybackConfigurations.filter { it.audioAttributes.usage == AudioAttributes.USAGE_MEDIA }
                        .map { it.audioDeviceInfo }.distinctBy { it?.id }.singleOrNull()
                } else null
            }.getOrNull()
            return CardRoute(mic?.type, sink?.type, mic?.id, sink?.id)
        }
    }
}

internal data class CardPlan(val mode: String, val route: CardRoute, val direct: Boolean, val speaker: Boolean,
                             val aec: Boolean, val ns: Boolean, val agc: Boolean)

/** One gain for both channels. Never boost silence or change the stereo image. */
internal class MicGain {
    private var gain = 1f
    fun reset() { gain = 1f }
    fun apply(left: FloatArray, right: FloatArray?, music: Boolean) {
        var power = 0.0
        var peak = 1f
        for (i in left.indices) {
            val x = max(abs(left[i]), abs(right?.get(i) ?: 0f))
            power += x * x
            peak = max(peak, x)
        }
        val rms = sqrt(power / left.size).toFloat()
        val target = if (music || rms < 240f) 1f else (4000f / rms).coerceIn(.5f, 3f)
        val before = gain
        gain = min(31500f / peak, gain + (target - gain) * if (target < gain) .25f else .025f)
        for (i in left.indices) {
            val g = before + (gain - before) * (i+1) / left.size
            left[i] = (left[i] * g).coerceIn(-32768f, 32767f)
            if (right != null) right[i] = (right[i] * g).coerceIn(-32768f, 32767f)
        }
    }
}
