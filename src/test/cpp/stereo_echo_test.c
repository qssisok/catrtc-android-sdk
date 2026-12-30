#include "voice_dsp.h"
#include <math.h>
#include <string.h>
#include <stdint.h>
#include <stdio.h>

enum { RATE = 48000, N = RATE / 100 };
static uint32_t seed = 2654435761u;
static double noise(void) {
    seed = seed * 1664525u + 1013904223u;
    return (double)(seed >> 16) / 32768 - 1;
}

static int test_echo(int late) {
    CatVoiceDsp *aec = cat_voice_create(1, 0);
    int left = late ? 8640 : 1920, right = late ? 10176 : 3504;
    if (!aec) return 1;
    static short ref[RATE][2];
    double input[2] = {0}, residual[2] = {0}, near_power[2] = {0}, talk[2] = {0};
    double near_correlation[2] = {0}, echo_correlation[2] = {0}, echo_power[2] = {0};
    short mic[N][2], clean[N][2], render[N][2];
    double local[N][2], echo[N][2];
    // Independent broadband sources. Reflections from both speakers arrive
    // after 40/73 ms or 180/212 ms. Add independent near speech after adaptation.
    for (int block = 0; block < 1800; ++block) {
        for (int i = 0; i < N; ++i) {
            int n = block * N + i;
            for (int c = 0; c < 2; ++c) {
                render[i][c] = ref[n % RATE][c] = (short)(9000 * noise());
                echo[i][c] = .37 * ref[(n + RATE - left) % RATE][c] +
                             .14 * ref[(n + RATE - right) % RATE][1 - c];
                double phase = 6.283185307 * n / RATE;
                local[i][c] = block < 1200 ? 0 :
                    2000 * sin((268 + c * 60) * phase + 11 * sin(phase)) +
                    1800 * sin((796 + c * 70) * phase) + 600 * noise();
                mic[i][c] = (short)(local[i][c] + echo[i][c]);
            }
        }
        memcpy(clean, mic, sizeof(mic));
        cat_voice_process(aec, &clean[0][0], &render[0][0]);
        for (int i = 0; i < N; ++i) {
            for (int c = 0; c < 2; ++c) {
                if (block >= 900 && block < 1200) {
                    input[c] += mic[i][c] * mic[i][c];
                    residual[c] += clean[i][c] * clean[i][c];
                } else if (block >= 1300) {
                    near_power[c] += local[i][c] * local[i][c];
                    talk[c] += clean[i][c] * clean[i][c];
                    near_correlation[c] += local[i][c] * clean[i][c];
                    echo_power[c] += echo[i][c] * echo[i][c];
                    echo_correlation[c] += echo[i][c] * clean[i][c];
                }
            }
        }
    }
    cat_voice_destroy(aec);
    int failures = 0;
    for (int c = 0; c < 2; ++c) {
        double erle = 10 * log10(input[c] / fmax(1.0, residual[c]));
        double gain = 10 * log10(talk[c] / near_power[c]);
        double corr = near_correlation[c] / sqrt(near_power[c] * talk[c]);
        double leakage = fabs(echo_correlation[c]) / sqrt(echo_power[c] * talk[c]);
        printf("ch %d ERLE %.2f dB, dual-talk near gain %.2f dB, near corr %.4f, echo corr %.4f\n",
               c, erle, gain, corr, leakage);
        if (!(erle > 15 && fabs(gain) < 3 && corr > .90 && leakage < .08)) ++failures;
    }
    return failures;
}

// Drive the exact same AEC+NS path as JNI using independently generated
// near-end harmonics, diffuse noise, and playback arriving 70 ms later.
static int test_noise(int echo_enabled) {
    CatVoiceDsp *dsp = cat_voice_create(echo_enabled, 1);
    if (!dsp) return 1;
    short history[7][N][2] = {0}, reference[N][2], mic[N][2];
    double previous[N][2] = {0};
    double noise_in = 0, noise_out = 0, speech = 0, mixed = 0, dot = 0;
    for (int b = 0; b < 1500; ++b) {
        for (int i = 0; i < N; ++i) for (int c = 0; c < 2; ++c) {
            const double t = 6.283185307179586 * (b*N+i) / RATE;
            const double near_end = b < 900 ? 0 : (0.8 + 0.2*sin(4*t)) *
                (2900*sin((205+c*30)*t+22*sin(3*t)) + 2050*sin((785+c*46)*t+17*sin(t)) + 1100*sin(1930*t));
            const double hiss = 880*noise();
            const double far = .31*history[b%7][i][c];
            reference[i][c] = history[b%7][i][c] = echo_enabled ? (short)(noise()*7400) : 0;
            mic[i][c]=(short)(hiss+near_end+far);
            if (b >= 650 && b < 900) noise_in += hiss*hiss;
        }
        cat_voice_process(dsp, &mic[0][0], &reference[0][0]);
        // The 50%-overlapped spectral estimator adds exactly one 10 ms block.
        for (int i = 0; i < N; ++i) for (int c = 0; c < 2; ++c) {
            double x=mic[i][c], y=previous[i][c];
            if (b >= 650 && b < 900) noise_out += x*x;
            if (b >= 950) { speech+=y*y; mixed+=x*x; dot+=x*y; }
            double t = 6.283185307179586 * (b*N+i) / RATE;
            previous[i][c] = b < 900 ? 0 : (0.8 + 0.2*sin(4*t)) *
                (2900*sin((205+c*30)*t+22*sin(3*t)) + 2050*sin((785+c*46)*t+17*sin(t)) + 1100*sin(1930*t));
        }
    }
    cat_voice_destroy(dsp);
    double reduction=10*log10(noise_in/fmax(1,noise_out));
    double gain=10*log10(mixed/speech);
    double corr=dot/sqrt(speech*mixed);
    printf("AEC %d NS noise reduction %.2f dB, speech gain %.2f dB, speech corr %.4f\n",echo_enabled,reduction,gain,corr);
    return !(reduction > 6 && fabs(gain)<3 && corr>.90);
}

// Run both the linear path and the combined NN path with known stereo
// impulse responses. Move the direct arrival outside the old filter tail,
// then back again. Score the near voice including its first 100 ms.
static int test_path_change(int level) {
    CatVoiceDsp *dsp = cat_voice_create(1, level);
    if (!dsp) return 1;
    static short history[RATE][2];
    memset(history, 0, sizeof(history));
    short far[N][2], mic[N][2];
    double last[N][2] = {0};
    int inferred = 0, failed = 0;
    const int lags[] = {32, 290, 58};
    for (int path=0; path<3; ++path) {
        int delay = lags[path] * 48;
        double input = 0, residual = 0, near = 0, out = 0, dot = 0, attack = 0, attack_dot = 0;
        for (int block=0; block<1200; ++block) {
            double voice[N][2];
            for (int i=0; i<N; ++i) {
                int n = block * N + i;
                for (int c=0; c<2; ++c) {
                    far[i][c] = history[n % RATE][c] = (short)(8500 * noise());
                    double echo = .35 * history[(n + RATE - delay) % RATE][c] +
                                  .14 * history[(n + RATE - delay - 17*48) % RATE][1-c] -
                                  .095 * history[(n + RATE - delay - 74*48) % RATE][c] +
                                  .055 * history[(n + RATE - delay - 123*48) % RATE][1-c];
                    double t = 6.283185307179586 * n / RATE;
                    voice[i][c] = block < 900 ? 0 : 2500 * sin((240+20*c)*t+12*sin(t)) +
                        1850*sin((683+42*c)*t) + 870*sin(1610*t);
                    mic[i][c] = (short)(echo + voice[i][c]);
                    if (block>=700 && block<899) input += echo*echo;
                }
            }
            inferred += cat_voice_process(dsp, &mic[0][0], &far[0][0]);
            const int aligned = block - (level > 0);
            for (int i=0; i<N; ++i) for (int c=0; c<2; ++c) {
                double x = mic[i][c], y = level ? last[i][c] : voice[i][c];
                if (aligned>=700 && aligned<899) residual += x*x;
                if (aligned>=900) {
                    near += y*y;
                    out += x*x;
                    dot += x*y;
                    if (aligned<910) { attack += y*y; attack_dot += x*y; }
                }
                last[i][c] = voice[i][c];
            }
        }
        double erle = 10*log10(input/fmax(1.,residual));
        double corr = dot/sqrt(near*out), gain = 20*log10(dot/near);
        double onset = 20*log10(attack_dot/attack);
        unsigned changes = cat_voice_path_changes(dsp);
        printf("NS %d path %d ms ERLE %.2f dB, gain %.2f dB, corr %.4f, onset %.2f dB, changes %u\n",
            level,lags[path],erle,gain,corr,onset,changes);
        if (!(erle>15 && corr>.9 && fabs(gain)<3 && fabs(onset)<3 && changes == (unsigned)path)) ++failed;
    }
    printf("NS %d frames with neural inference %d\n", level, inferred);
    if (level ? !inferred : inferred) ++failed;
    cat_voice_destroy(dsp);
    return failed;
}

static int test_bypass(void) {
    short mic[N][2] = {0}, ref[N][2] = {0};
    CatVoiceDsp *dsp = cat_voice_create(0, 2);
    if (!dsp) return 1;
    int failed = cat_voice_process(dsp, &mic[0][0], &ref[0][0]);
    cat_voice_destroy(dsp);
    dsp = cat_voice_create(0, 0);
    if (!dsp) return 1;
    for (int i=0; i<N; ++i) for (int c=0;c<2;++c) mic[i][c]=ref[i][c]=(short)(18000*noise());
    failed += cat_voice_process(dsp, &mic[0][0], &ref[0][0]);
    failed += memcmp(mic,ref,sizeof(mic)) != 0;
    cat_voice_destroy(dsp);
    // Runtime bypass must preserve both channels even with filters allocated.
    dsp = cat_voice_create(1, 3);
    if (!dsp) return 1;
    for (int frame=0; frame<30; ++frame) {
        failed += cat_voice_process_scene(dsp, &mic[0][0], &ref[0][0], 0, 0, 0);
        failed += memcmp(mic,ref,sizeof(mic)) != 0;
    }
    cat_voice_destroy(dsp);
    return failed;
}

// A 330 ms reflection is outside the adaptive filter until its coarse
// reference is aligned. Channel polarity can differ independently at the
// DAC and at the two microphone inputs. Never change the raw stereo PCM.
static int test_opposed_path(int invert_render, int invert_mic) {
    CatVoiceDsp *dsp = cat_voice_create(1, 0);
    if (!dsp) return 1;
    short history[33][N] = {{0}}, render[N][2], mic[N][2];
    double input[2]={0}, residual[2]={0}, near[2]={0}, output[2]={0}, dot[2]={0};
    for (int block=0; block<1000; ++block) {
        double voice[N][2];
        for (int i=0; i<N; ++i) {
            short echo = history[block%33][i]/3;
            render[i][0] = history[block%33][i] = (short)(8500*noise());
            render[i][1] = invert_render ? -render[i][0] : render[i][0];
            for (int c=0; c<2; ++c) {
                double t = 6.283185307179586*(block*N+i)/RATE;
                voice[i][c] = block<700 ? 0 : 2300*sin((240+c*35)*t+11*sin(3*t)) + 1750*sin((800+60*c)*t);
                mic[i][c] = (short)((invert_mic && c ? -echo : echo) + voice[i][c]);
                if (block>=500 && block<700) input[c] += (double)echo*echo;
            }
        }
        cat_voice_process(dsp, &mic[0][0], &render[0][0]);
        for (int i=0; i<N; ++i) for (int c=0; c<2; ++c) {
            double x=mic[i][c], v=voice[i][c];
            if (block>=500 && block<700) residual[c]+=x*x;
            if (block>=710) { near[c]+=v*v; output[c]+=x*x; dot[c]+=v*x; }
        }
    }
    unsigned changes=cat_voice_path_changes(dsp);
    cat_voice_destroy(dsp);
    int failed=changes!=1;
    for (int c=0; c<2; ++c) {
        double erle=10*log10(input[c]/fmax(1.,residual[c]));
        double corr=dot[c]/sqrt(near[c]*output[c]), gain=20*log10(dot[c]/near[c]);
        printf("Opposed render %d mic %d ch %d ERLE %.2f dB, near gain %.2f dB, corr %.4f, changes %u\n",
               invert_render, invert_mic, c, erle, gain, corr, changes);
        if (!(erle>15 && corr>.90 && fabs(gain)<3)) ++failed;
    }
    return failed;
}

int main(void) {
    int failed=test_echo(0);
    failed+=test_echo(1);
    failed+=test_noise(0);
    failed+=test_noise(1);
    failed+=test_bypass();
    failed+=test_path_change(0);
    failed+=test_path_change(2);
    failed+=test_opposed_path(1,0);
    failed+=test_opposed_path(0,1);
    failed+=test_opposed_path(1,1);
    return failed;
}
