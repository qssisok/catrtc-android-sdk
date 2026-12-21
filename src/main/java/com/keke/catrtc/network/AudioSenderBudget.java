package com.keke.catrtc.network;

import io.livekit.android.room.track.LocalAudioTrack;
import livekit.org.webrtc.RtpParameters;
import livekit.org.webrtc.RtpSender;

/**
 * LiveKit Android 2.32 exposes the track sender to the JVM under its Kotlin
 * module name. Keep that dependency in this adapter. Never hold a sender
 * across an RTC thread dispatch, release, or replacement of a publication.
 */
final class AudioSenderBudget {
    private AudioSenderBudget() {}

    static Integer apply(LocalAudioTrack track, int kbps) {
        try {
            return track.withRTCTrack$livekit_android_sdk_release((Integer) null, ignored -> {
                RtpSender sender = track.getSender$livekit_android_sdk_release();
                if (sender == null) return null;
                RtpParameters parameters = sender.getParameters();
                if (parameters == null || parameters.encodings.size() != 1) return null;
                RtpParameters.Encoding encoding = parameters.encodings.get(0);
                if (!encoding.active) return null;
                int bps = kbps * 1000;
                if (encoding.maxBitrateBps == null || encoding.maxBitrateBps != bps) {
                    // Change just the audio cap. In particular, never toggle active,
                    // switch tracks, change codecs, or touch the media device here.
                    encoding.maxBitrateBps = bps;
                    sender.setParameters(parameters);
                    parameters = sender.getParameters();
                }
                if (parameters == null || parameters.encodings.size() != 1) return null;
                Integer actual = parameters.encodings.get(0).maxBitrateBps;
                return actual == null || actual <= 0 || actual % 1000 != 0 ? null : actual / 1000;
            });
        } catch (Exception | NoSuchMethodError unavailable) {
            // A publication can disappear between sampling and the RTC dispatch.
            // Keep sending under WebRTC's current budget. Unknown is not zero.
            return null;
        }
    }
}
