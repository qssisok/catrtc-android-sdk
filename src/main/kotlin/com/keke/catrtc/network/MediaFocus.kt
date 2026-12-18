package com.keke.catrtc.network

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import io.livekit.android.audio.AudioHandler

/** Keep media routing under platform control. Only a granted request can resume playback. */
internal class MediaFocus(
    context: Context,
    private val changed: (MediaFocus, Int) -> Unit
) : AudioHandler {
    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build())
        .setAcceptsDelayedFocusGain(true)
        .setOnAudioFocusChangeListener { changed(this, it) }
        .build()

    override fun start() {
        changed(this, when (manager.requestAudioFocus(request)) {
            AudioManager.AUDIOFOCUS_REQUEST_GRANTED -> AudioManager.AUDIOFOCUS_GAIN
            AudioManager.AUDIOFOCUS_REQUEST_DELAYED -> AudioManager.AUDIOFOCUS_LOSS_TRANSIENT
            else -> AudioManager.AUDIOFOCUS_LOSS
        })
    }

    override fun stop() {
        manager.abandonAudioFocusRequest(request)
    }
}
