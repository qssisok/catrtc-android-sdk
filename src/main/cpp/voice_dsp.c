// This path only sees microphone PCM and a playout reference. The stereo
// accompaniment and in-ear monitoring buses are mixed later in Kotlin.
#include "voice_dsp.h"
#include <speex/speex_echo.h>
#include <speex/speex_preprocess.h>
#include <stdlib.h>
#include <string.h>

struct CatVoiceDsp {
    SpeexEchoState *echo;
    SpeexPreprocessState *ns[2];
    int16_t clean[CAT_VOICE_SAMPLES];
    int16_t channel[CAT_VOICE_FRAMES];
    int16_t previous[CAT_VOICE_SAMPLES];
    float noise_power, speech_mix;
};

void cat_voice_destroy(CatVoiceDsp *dsp) {
    if (!dsp) return;
    for (int c = 0; c < 2; c++) {
        if (dsp->ns[c]) speex_preprocess_state_destroy(dsp->ns[c]);
    }
    if (dsp->echo) speex_echo_state_destroy(dsp->echo);
    free(dsp);
}

CatVoiceDsp *cat_voice_create(int echo_enabled, int noise_level) {
    CatVoiceDsp *dsp = calloc(1, sizeof(CatVoiceDsp));
    if (!dsp) return NULL;
    int rate = CAT_VOICE_RATE;
    if (echo_enabled) {
        // A longer tail accounts for buffered loudspeaker output and late
        // reflections. The frame quantum stays at 10 ms.
        dsp->echo = speex_echo_state_init_mc(CAT_VOICE_FRAMES, 24 * CAT_VOICE_FRAMES, 2, 2);
        if (!dsp->echo || speex_echo_ctl(dsp->echo, SPEEX_ECHO_SET_SAMPLING_RATE, &rate)) goto fail;
    }
    if (noise_level > 0) {
        // The spectral estimator tracks the noise floor and speech presence
        // probability per band. Bound attenuation instead of gating speech.
        int floor_db = noise_level == 1 ? -12 : noise_level == 2 ? -15 : -18;
        for (int c = 0; c < 2; c++) {
            dsp->ns[c] = speex_preprocess_state_init(CAT_VOICE_FRAMES, rate);
            if (!dsp->ns[c] || speex_preprocess_ctl(dsp->ns[c], SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, &floor_db)) goto fail;
        }
    }
    return dsp;
fail:
    cat_voice_destroy(dsp);
    return NULL;
}

void cat_voice_process(CatVoiceDsp *dsp, int16_t *mic, const int16_t *playout) {
    if (dsp->echo) {
        speex_echo_cancellation(dsp->echo, mic, playout, dsp->clean);
        memcpy(mic, dsp->clean, sizeof(dsp->clean));
    }
    if (dsp->ns[0]) {
        // Follow the quiet floor quickly on decreases, slowly on increases.
        // Loud near-end speech gets an aligned dry path *after* echo removal.
        // The same 10 ms look-back and gain ramp serve both channels.
        int probability = 0;
        for (int c = 0; c < 2; c++) {
            for (int i = 0; i < CAT_VOICE_FRAMES; ++i) dsp->channel[i] = mic[2*i+c];
            speex_preprocess_run(dsp->ns[c], dsp->channel);
            int speech = 0;
            speex_preprocess_ctl(dsp->ns[c], SPEEX_PREPROCESS_GET_PROB, &speech);
            if (speech > probability) probability = speech;
            for (int i = 0; i < CAT_VOICE_FRAMES; ++i) dsp->clean[2*i+c] = dsp->channel[i];
        }
        float power = 0.0f;
        for (int i = 0; i < CAT_VOICE_SAMPLES; ++i)
            power += (float)dsp->previous[i] * dsp->previous[i];
        power /= CAT_VOICE_SAMPLES;
        if (dsp->noise_power == 0) dsp->noise_power = power < 250000 ? power : 250000;
        float floor = dsp->noise_power < 400 ? 400 : dsp->noise_power;
        float delta = power - floor;
        // Do not learn a sustained vowel as noise.
        if (delta < 0 || probability < 65)
            dsp->noise_power = floor + (delta < 0 ? .12f : .04f) * delta;
        float voiced = (power / floor - 1.25f) / 2.0f;
        float confidence = (probability - 58) / 25.f;
        if (voiced > confidence) voiced = confidence;
        if (voiced < 0) voiced = 0;
        if (voiced > .92f) voiced = .92f;
        float previous_mix = dsp->speech_mix;
        dsp->speech_mix += (voiced > previous_mix ? .9f : .08f) * (voiced - previous_mix);
        for (int i = 0; i < CAT_VOICE_FRAMES; ++i) {
            float dry = previous_mix + (dsp->speech_mix - previous_mix) * (i+1) / CAT_VOICE_FRAMES;
            for (int c = 0; c < 2; ++c) {
                int k = 2*i+c;
                int16_t previous = dsp->previous[k];
                dsp->previous[k] = mic[k];
                mic[k] = (int16_t)((1-dry)*dsp->clean[k] + dry*previous);
            }
        }
    }
}
