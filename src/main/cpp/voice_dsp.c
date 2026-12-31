// This path only sees microphone PCM and a playout reference. The stereo
// accompaniment and in-ear monitoring buses are mixed later in Kotlin.
#include "voice_dsp.h"
#include <speex/speex_echo.h>
#include <speex/speex_preprocess.h>
#include <rnnoise.h>
#include <math.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

// Locate a dominant reflection over 80 ms at 4 kHz. Keep the 240 ms
// adaptive filter on the acoustic path without queuing microphone audio.
// This ring stores past playout only; changing its read tap adds no latency.
enum { DECIM = 12, HOP = CAT_VOICE_FRAMES / DECIM, MATCH = 8 * HOP,
       ROOM_BLOCKS = 52, ROOM_HISTORY = ROOM_BLOCKS * HOP, MAX_LAG = 42 * HOP };
struct RoomPath {
    int16_t stitched[CAT_VOICE_SAMPLES];
    int16_t references[ROOM_BLOCKS][CAT_VOICE_SAMPLES];
    float far[2 * ROOM_HISTORY], near[MATCH];
    // candidate, measured and aligned count 4 kHz samples, not callbacks.
    int cursor, cadence, candidate, confirmations, measured, aligned;
    unsigned changes;
};

static int find_path(const struct RoomPath *p) {
    const float *end = p->far + ROOM_HISTORY + (p->cursor + 1) * HOP;
    float near_power = 0, far_power = 0, scores[MAX_LAG+1];
    for (int i = 0; i < MATCH; ++i) {
        near_power += p->near[i] * p->near[i];
        const float x = end[i - MATCH];
        far_power += x*x;
    }
    if (near_power < 64.f * MATCH) return -1;
    int best = 0;
    for (int lag = 0; lag <= MAX_LAG; ++lag) {
        const float *x = end - MATCH - lag;
        float cross = 0;
        if (far_power > 64.f * MATCH) {
            for (int i=0; i<MATCH; ++i) cross += p->near[i] * x[i];
        }
        scores[lag] = cross * cross / (near_power * fmaxf(far_power, 1.f));
        if (scores[lag] > scores[best]) best = lag;
        far_power += x[-1]*x[-1] - x[MATCH-1]*x[MATCH-1];
    }
    // Reject double talk, local speech and ambiguous periodic material.
    if (scores[best] < .30f) return -1;
    for (int lag=0; lag<=MAX_LAG; ++lag)
        if (abs(lag-best)>HOP/2 && scores[lag]>.80f*scores[best]) return -1;
    return best;
}

// Estimate delay from the stereo mid, unless opposed inputs cancel it.
// Use a single projection per 10 ms block, independently on each bus.
// The side signal has the same scale for L=-R as the mid has for L=R.
// Only the coarse matcher sees this projection. Speex still gets both
// original channels, including their relative phase and amplitude.
static void project_block(float *out, const int16_t *pcm) {
    float side[HOP], mid_power = 0, side_power = 0;
    for (int i = 0; i < HOP; ++i) {
        int left = 0, right = 0;
        for (int k = 0; k < DECIM; ++k) {
            left += *pcm++;
            right += *pcm++;
        }
        out[i] = (left + right) / (2.f * DECIM);
        side[i] = (left - right) / (2.f * DECIM);
        mid_power += out[i] * out[i];
        side_power += side[i] * side[i];
    }
    // At equal energy this requires an L/R correlation below -0.8.
    // Uncorrelated, single-sided and coherent inputs keep the old mid.
    if (side_power > 9.f * mid_power) memcpy(out, side, sizeof(side));
}

// A playout queue jump can be shorter than a callback. Search at 1 ms
// intervals around the last reliable delay. Require a clear 20 ms match
// and an active, poorly matched old tap. Never lock to a reflection when
// a short gap or render underrun has removed the main arrival.
static void track_callback_slip(struct RoomPath *p) {
    if (p->measured < 0) return;
    enum { SPAN = 2 * HOP, STEP = 4, RADIUS = 6 * HOP / STEP };
    const float *near = p->near + MATCH - SPAN;
    const float *far = p->far + ROOM_HISTORY + (p->cursor + 1) * HOP - SPAN;
    float power = 0;
    for (int i = 0; i < SPAN; ++i) power += near[i] * near[i];
    if (power < 64.f * SPAN) return;
    const float *old = far - p->measured;
    float first = 0, last = 0;
    for (int i=0; i<HOP; ++i) {
        first += old[i]*old[i];
        last += old[i+HOP]*old[i+HOP];
    }
    if (fminf(first, last) < 160.f * 160.f * HOP) return;
    float best = 0, second = 0;
    int step = 0;
    for (int k = 0; k <= 2 * RADIUS; ++k) {
        // Check the current tap first, then progressively wider offsets.
        int shift = STEP * (k % 2 ? -(k + 1) / 2 : k / 2);
        int lag = p->measured + shift;
        if (lag < 0 || lag > MAX_LAG || p->aligned + shift < 0 ||
            p->aligned + shift > MAX_LAG) continue;
        const float *x = far - lag;
        float energy = 0, dot = 0;
        for (int i = 0; i < SPAN; ++i) {
            energy += x[i] * x[i];
            dot += x[i] * near[i];
        }
        float score = energy > 64.f * SPAN ? dot * dot / (power * energy) : 0;
        if (!k && score > .30f) return;
        if (score > best) {
            second = best;
            best = score;
            step = shift;
        } else if (score > second) second = score;
    }
    if (best > .84f && second < .87f * best) {
        p->measured += step;
        p->aligned += step;
        ++p->changes;
        p->confirmations = p->cadence = 0;
    }
}

static void confirm_path(struct RoomPath *p, SpeexEchoState *aec, int lag) {
    if (lag < 0) {
        p->confirmations = 0;
        return;
    }
    if (abs(lag - p->candidate) > HOP / 3) p->confirmations = 0;
    p->candidate = lag;
    // Three votes include two nonoverlapping windows. The first lock can
    // use two votes because there is no previous alignment to displace.
    if (++p->confirmations < (p->measured < 0 ? 2 : 3)) return;
    p->confirmations = 0;
    if (p->measured >= 0) {
        int delta = lag - p->measured;
        // Let the fast matcher follow slow capture/playback clock drift.
        // Speex handles the fractional-block delay without a reset.
        if (abs(delta) <= 2 && lag >= p->aligned && lag < p->aligned + 5 * HOP)
            p->measured = lag;
        if (abs(delta) <= 3) return;
        if (p->aligned + delta >= 0 && p->aligned + delta <= MAX_LAG) {
            p->aligned += delta;
            p->measured = lag;
            ++p->changes;
            return;
        }
    }
    // Preserve short-path timing or keep 10 ms ahead of longer arrivals.
    // Reset only when the existing filter cannot be reused.
    int shift = lag < 5 * HOP ? 0 : lag - HOP;
    if (shift != p->aligned || p->measured >= 0) {
        speex_echo_state_reset(aec);
        ++p->changes;
    }
    p->aligned = shift;
    p->measured = lag;
}

static const int16_t *path_reference(struct RoomPath *p, SpeexEchoState *aec,
                                     const int16_t *mic, const int16_t *render) {
    memcpy(p->references[p->cursor], render, CAT_VOICE_SAMPLES*sizeof(*render));
    memmove(p->near, p->near + HOP, (MATCH - HOP) * sizeof(*p->near));
    project_block(p->near + MATCH - HOP, mic);
    float *far = p->far + p->cursor * HOP;
    project_block(far, render);
    memcpy(far + ROOM_HISTORY, far, HOP * sizeof(*far));
    track_callback_slip(p);
    if (++p->cadence == 4) {
        p->cadence = 0;
        confirm_path(p, aec, find_path(p));
    }
    const int read = (p->cursor + ROOM_BLOCKS - p->aligned / HOP) % ROOM_BLOCKS;
    p->cursor = (p->cursor + 1) % ROOM_BLOCKS;
    // A sub-block reference straddles two stored stereo packets. Only
    // copy it for fractional offsets. Never delay the microphone callback.
    int count = (p->aligned % HOP) * (DECIM * 2);
    if (!count) return p->references[read];
    int before = (read + ROOM_BLOCKS - 1) % ROOM_BLOCKS;
    int remain = CAT_VOICE_SAMPLES - count;
    memcpy(p->stitched, p->references[before] + remain, count * sizeof(int16_t));
    memcpy(p->stitched + count, p->references[read], remain * sizeof(int16_t));
    return p->stitched;
}

struct DuplexGuard {
    int render_blocks, eligible;
    float mix, scale;
    float history[CAT_VOICE_FRAMES];
};

struct CatVoiceDsp {
    struct RoomPath *path;
    SpeexEchoState *echo;
    SpeexPreprocessState *ns[2];
    DenoiseState *model[2];
    float model_in[CAT_VOICE_FRAMES], neural[CAT_VOICE_SAMPLES];
    float model_weight;
    int16_t clean[CAT_VOICE_SAMPLES];
    int16_t channel[CAT_VOICE_FRAMES];
    int16_t previous[CAT_VOICE_SAMPLES];
    float noise_power, speech_mix;
    float harmonic_history[CAT_VOICE_FRAMES];
    struct DuplexGuard duplex;
};

// In RNNoise 0.1 shared FFT and DCT tables initialize lazily. Warm them
// before capture and let independent rooms process without a global lock.
static pthread_once_t tables_once = PTHREAD_ONCE_INIT;
static int tables_ready;
static DenoiseState *model_create(void) {
    DenoiseState *model = malloc((size_t)rnnoise_get_size());
    if (model && rnnoise_init(model) != 0) { free(model); model = NULL; }
    return model;
}
static void warm_tables(void) {
    DenoiseState *model = model_create();
    if (!model) return;
    float silence[CAT_VOICE_FRAMES] = {0}, out[CAT_VOICE_FRAMES];
    rnnoise_process_frame(model, out, silence);
    rnnoise_destroy(model);
    tables_ready = 1;
}

void cat_voice_destroy(CatVoiceDsp *dsp) {
    if (!dsp) return;
    for (int c = 0; c < 2; c++) {
        if (dsp->model[c]) rnnoise_destroy(dsp->model[c]);
        if (dsp->ns[c]) speex_preprocess_state_destroy(dsp->ns[c]);
    }
    if (dsp->echo) speex_echo_state_destroy(dsp->echo);
    free(dsp->path);
    free(dsp);
}

CatVoiceDsp *cat_voice_create(int echo_enabled, int noise_level) {
    CatVoiceDsp *dsp = calloc(1, sizeof(CatVoiceDsp));
    if (!dsp) return NULL;
    int rate = CAT_VOICE_RATE;
    if (echo_enabled) {
        dsp->path = calloc(1, sizeof(*dsp->path));
        if (dsp->path) dsp->path->measured = -1;
        // The 240 ms tail follows the selected render reference.
        dsp->echo = speex_echo_state_init_mc(CAT_VOICE_FRAMES, 24 * CAT_VOICE_FRAMES, 2, 2);
        if (!dsp->echo || speex_echo_ctl(dsp->echo, SPEEX_ECHO_SET_SAMPLING_RATE, &rate)) goto fail;
    }
    if (noise_level > 0) {
        // The spectral estimator tracks the noise floor and speech presence
        // probability per band. Bound attenuation instead of gating speech.
        pthread_once(&tables_once, warm_tables);
        dsp->model_weight = noise_level == 1 ? .48f : noise_level == 2 ? .67f : .8f;
        int floor_db = noise_level == 1 ? -12 : noise_level == 2 ? -15 : -18;
        for (int c = 0; c < 2; c++) {
            if (tables_ready) dsp->model[c] = model_create();
            dsp->ns[c] = speex_preprocess_state_init(CAT_VOICE_FRAMES, rate);
            if (!dsp->ns[c] || speex_preprocess_ctl(dsp->ns[c], SPEEX_PREPROCESS_SET_NOISE_SUPPRESS, &floor_db)) goto fail;
        }
    }
    return dsp;
fail:
    cat_voice_destroy(dsp);
    return NULL;
}

static int16_t clip_pcm(float sample) {
    return sample <= -32768.f ? -32768 : sample >= 32767.f ? 32767 : (int16_t)lrintf(sample);
}

// Short-lag harmonic evidence protects sustained vocal sounds that the
// statistical noise estimator can otherwise learn as background. Check the
// aligned microphone after AEC, at 12 kHz, for a pitch between 80 and 440 Hz.
static float harmonic_confidence(float *x, const int16_t *pcm, int audible) {
    const int n = CAT_VOICE_FRAMES / 2;
    for (int c=0;c<2;++c) {
        memcpy(x+c*n, x+c*n+n/2, (n/2)*sizeof(*x));
        for (int i=0;i<n/2;++i) {
            int k = 8*i+c;
            x[c*n+n/2+i] = .25f*(pcm[k] + pcm[k+2] + pcm[k+4] + pcm[k+6]);
        }
    }
    float best = 0;
    if (!audible) return 0;
    for (int lag=27;lag<=150;++lag) {
        double a=0,b=0,cross=0;
        for (int c=0;c<2;++c) for (int i=c*n+lag;i<(c+1)*n;++i) {
            float now=x[i], then=x[i-lag];
            a+=now*now; b+=then*then; cross+=now*then;
        }
        if (cross>0 && a*b>0) best=fmaxf(best,(float)(cross/sqrt(a*b)));
    }
    return fminf(1.f, fmaxf(0.f, (best-.40f)*5.f));
}

// The raw microphone contributes only to these scalars, never to the mix.
// Require active playout and a well-cancelled, weakly correlated residual.
// At simultaneous onset a quiet local syllable can precede the first echo.
static int duplex_candidate(struct DuplexGuard *guard, const int16_t *mic,
                            const int16_t *post, const int16_t *render) {
    float removed = 0, residual = 0, cross = 0, far = 0;
    for (int i=0; i<CAT_VOICE_SAMPLES; ++i) {
        float x = post[i], echo = mic[i] - x;
        removed += echo * echo;
        residual += x * x;
        cross += echo * x;
        far += (float)render[i] * render[i];
    }
    if (far <= CAT_VOICE_SAMPLES * 160.f * 160.f) {
        guard->render_blocks = 0;
        return 0;
    }
    if (guard->render_blocks < 5) ++guard->render_blocks;
    if (guard->render_blocks <= 4 && residual > removed &&
        residual < CAT_VOICE_SAMPLES * 225.f * 225.f) return 1;
    return residual < .08f * removed && cross * cross < .125f * removed * residual;
}

// Echo can inflate the broadband noise estimate enough to hide a soft vowel.
// Check for pitch in the spectral branch, then limit its recovery to the
// projection of the time-aligned post-AEC signal and at most +4.1 dB.
static float duplex_scale(CatVoiceDsp *dsp, int audible) {
    float harmonic = harmonic_confidence(dsp->duplex.history, dsp->clean, audible);
    if (harmonic <= .4f) return 0;
    float energy = 0, dot = 0;
    for (int i=0; i<CAT_VOICE_SAMPLES; ++i) {
        float y = dsp->clean[i];
        energy += y*y;
        dot += y*dsp->previous[i];
    }
    if (energy <= CAT_VOICE_SAMPLES*25.f*25.f || dot <= energy) return 0;
    return fminf(1.6f, dot/energy);
}

int cat_voice_process(CatVoiceDsp *dsp, int16_t *mic, const int16_t *playout) {
    return cat_voice_process_scene(dsp, mic, playout, 1, 1, 0, 1);
}

int cat_voice_process_scene(CatVoiceDsp *dsp, int16_t *mic, const int16_t *playout,
                            int echo_enabled, int noise_enabled, int music, int speaker) {
    int neural = dsp->model[0] && dsp->model[1], inference = 0;
    int duplex = speaker && echo_enabled && dsp->echo && noise_enabled && neural && !music;
    int candidate = 0;
    struct DuplexGuard *guard = &dsp->duplex;
    if (!duplex) memset(guard, 0, sizeof(*guard));
    if (echo_enabled && dsp->echo) {
        if (dsp->path) playout = path_reference(dsp->path, dsp->echo, mic, playout);
        speex_echo_cancellation(dsp->echo, mic, playout, dsp->clean);
        if (duplex) candidate = duplex_candidate(guard, mic, dsp->clean, playout);
        memcpy(mic, dsp->clean, sizeof(dsp->clean));
    }
    if (noise_enabled && dsp->ns[0]) {
        // Follow the quiet floor quickly on decreases, slowly on increases.
        // Loud near-end speech gets an aligned dry path *after* echo removal.
        // The same 10 ms look-back and gain ramp serve both channels.
        int probability = 0;
        float vad = 0;
        // Parallel 480-sample lookahead in both paths. Never feed model
        // output into the spectral fallback or delay accompaniment twice.
        if (neural) {
            for (int c = 0; c < 2; ++c) {
                for (int i = 0; i < CAT_VOICE_FRAMES; ++i) dsp->model_in[i] = mic[2*i+c];
                float *out = dsp->neural + c * CAT_VOICE_FRAMES;
                int ran = 0;
                float speech = rnnoise_process_frame_checked(dsp->model[c], out, dsp->model_in, &ran);
                inference |= ran;
                if (!isfinite(speech)) neural = 0;
                for (int i = 0; i < CAT_VOICE_FRAMES; ++i) if (!isfinite(out[i])) neural = 0;
                if (speech > vad) vad = speech;
            }
            if (!neural) {
                // Keep the spectral path warm and use it on this same block.
                for (int c=0;c<2;++c) rnnoise_init(dsp->model[c]);
                vad = 0;
            }
        }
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
        float harmonic = harmonic_confidence(dsp->harmonic_history, dsp->previous, power > 2.f*floor);
        if (delta < 0 || (probability < 65 && harmonic < .2f))
            dsp->noise_power = floor + (delta < 0 ? .12f : .04f) * delta;
        float voiced = (power / floor - 1.25f) / 2.0f;
        float confidence = fmaxf(harmonic, (probability - 58) / 25.f);
        // A coherent onset and high neural VAD both release the hold.
        // Use the stronger evidence across channels to keep the stereo image.
        if (neural && power > 5.0f * floor && vad > .85f && vad > confidence) confidence = vad;
        if (voiced > confidence) voiced = confidence;
        if (voiced < 0) voiced = 0;
        if (voiced > .92f) voiced = .92f;
        // Bound neural false positives in quiet intervals by the concurrent
        // spectral estimate. Keep one gain across the two microphone channels.
        float neural_gain = 1.f;
        if (neural) {
            float spectral_power = 0, model_power = 0;
            for (int j=0; j<CAT_VOICE_SAMPLES; ++j) {
                spectral_power += (float)dsp->clean[j] * dsp->clean[j];
                model_power += dsp->neural[j] * dsp->neural[j];
            }
            if (model_power > spectral_power && model_power > 1.f) {
                const float limit = sqrtf(spectral_power / model_power);
                neural_gain = limit + voiced * (1.f - limit);
            }
        }
        // Blend back only the aligned post-AEC signal. Both paths retain the
        // same lookahead and the transition never changes the music bus clock.
        if (music) voiced = fmaxf(voiced, .96f);
        // Both denoisers emit the previous 10 ms. Use the matching decision,
        // ramp both stereo channels together, and leave strong speech alone.
        float prior_mix = guard->mix, prior_scale = guard->scale;
        if (duplex) {
            float scale = duplex_scale(dsp, guard->eligible && neural && vad >= .3f &&
                                       probability >= 30 && power < 2.f*floor);
            guard->eligible = candidate;
            float release = prior_mix > .02f ? .35f : 0;
            guard->mix = scale > 0 ? 1.f : release * prior_mix;
            guard->scale = scale > 0 ? scale : release * prior_scale;
        }
        float previous_mix = dsp->speech_mix;
        dsp->speech_mix += (voiced > previous_mix ? .9f : .08f) * (voiced - previous_mix);
        for (int i = 0; i < CAT_VOICE_FRAMES; ++i) {
            float dry = previous_mix + (dsp->speech_mix - previous_mix) * (i+1) / CAT_VOICE_FRAMES;
            float fade = (i+1) / (float)CAT_VOICE_FRAMES;
            float mix = prior_mix + (guard->mix - prior_mix) * fade;
            float scale = prior_scale + (guard->scale - prior_scale) * fade;
            for (int c = 0; c < 2; ++c) {
                int k = 2*i+c;
                int16_t previous = dsp->previous[k];
                dsp->previous[k] = mic[k];
                float wet = dsp->clean[k];
                if (neural) {
                    const float model = dsp->neural[c * CAT_VOICE_FRAMES + i];
                    wet += dsp->model_weight * (neural_gain * model - wet);
                }
                if (duplex) wet += scale*dsp->clean[k] - mix*wet;
                mic[k] = clip_pcm((1-dry)*wet + dry*previous);
            }
        }
    }
    return neural && inference;
}

unsigned cat_voice_path_changes(const CatVoiceDsp *dsp) {
    return dsp && dsp->path ? dsp->path->changes : 0;
}
