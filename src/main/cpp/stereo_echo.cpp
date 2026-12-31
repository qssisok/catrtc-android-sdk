#include <jni.h>
#include "voice_dsp.h"
#include <array>
#include <cstdint>

extern "C" JNIEXPORT jlong JNICALL
Java_com_keke_catrtc_StereoEcho_createFilter(JNIEnv *, jobject, jboolean echo, jint noiseLevel) {
    return reinterpret_cast<jlong>(cat_voice_create(echo, noiseLevel));
}

extern "C" JNIEXPORT void JNICALL
Java_com_keke_catrtc_StereoEcho_destroyFilter(JNIEnv *, jobject, jlong addr) {
    cat_voice_destroy(reinterpret_cast<CatVoiceDsp *>(addr));
}

// Kotlin serializes capture and teardown. Both arrays contain exactly 10 ms
// of interleaved 48 kHz PCM. Only processed microphone samples are returned.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_keke_catrtc_StereoEcho_cancelEcho(JNIEnv *env, jobject, jlong addr,
                                         jshortArray microphone, jshortArray playout,
                                         jboolean echo, jboolean noise, jboolean music, jboolean speaker) {
    if (!addr || env->GetArrayLength(microphone) != CAT_VOICE_SAMPLES ||
        env->GetArrayLength(playout) != CAT_VOICE_SAMPLES) return JNI_FALSE;
    std::array<jshort, CAT_VOICE_SAMPLES> nearEnd, farEnd;
    env->GetShortArrayRegion(microphone, 0, CAT_VOICE_SAMPLES, nearEnd.data());
    env->GetShortArrayRegion(playout, 0, CAT_VOICE_SAMPLES, farEnd.data());
    int neural = cat_voice_process_scene(reinterpret_cast<CatVoiceDsp *>(addr), nearEnd.data(),
                                         farEnd.data(), echo, noise, music, speaker);
    env->SetShortArrayRegion(microphone, 0, CAT_VOICE_SAMPLES, nearEnd.data());
    return neural ? JNI_TRUE : JNI_FALSE;
}
