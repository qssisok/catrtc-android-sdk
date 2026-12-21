#include <jni.h>
#include <speex/speex_echo.h>
#include <array>
#include <cstdint>

namespace {
constexpr int kRate = 48000;
constexpr int kFrames = kRate / 100;
constexpr int kChannels = 2;
constexpr int kSamples = kFrames * kChannels;
using Block = std::array<jshort, kSamples>;
}

extern "C" JNIEXPORT jlong JNICALL
Java_com_keke_catrtc_StereoEcho_createFilter(JNIEnv *, jobject) {
    auto *state = speex_echo_state_init_mc(kFrames, 16 * kFrames, kChannels, kChannels);
    int rate = kRate;
    if (state && speex_echo_ctl(state, SPEEX_ECHO_SET_SAMPLING_RATE, &rate) != 0) {
        speex_echo_state_destroy(state);
        return 0;
    }
    return reinterpret_cast<jlong>(state);
}

extern "C" JNIEXPORT void JNICALL
Java_com_keke_catrtc_StereoEcho_destroyFilter(JNIEnv *, jobject, jlong addr) {
    if (addr) speex_echo_state_destroy(reinterpret_cast<SpeexEchoState *>(addr));
}

// Kotlin serializes capture and teardown. Both arrays contain exactly 10 ms
// of interleaved 48 kHz microphone or playout PCM. Music is added afterwards.
extern "C" JNIEXPORT void JNICALL
Java_com_keke_catrtc_StereoEcho_cancelEcho(JNIEnv *env, jobject, jlong addr,
                                         jshortArray microphone, jshortArray playout) {
    if (!addr || env->GetArrayLength(microphone) != kSamples ||
        env->GetArrayLength(playout) != kSamples) return;
    Block nearEnd, farEnd, cleaned;
    env->GetShortArrayRegion(microphone, 0, kSamples, nearEnd.data());
    env->GetShortArrayRegion(playout, 0, kSamples, farEnd.data());
    speex_echo_cancellation(reinterpret_cast<SpeexEchoState *>(addr),
                            nearEnd.data(), farEnd.data(), cleaned.data());
    env->SetShortArrayRegion(microphone, 0, kSamples, cleaned.data());
}
