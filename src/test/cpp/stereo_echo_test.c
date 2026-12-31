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
        failed += cat_voice_process_scene(dsp, &mic[0][0], &ref[0][0], 0, 0, 0, 1);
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

// Separately score the near signal and delayed loudspeaker reference. The
// one-frame lookahead of the denoiser is not part of the acoustic delay.
typedef struct { double near, echo, output, near_out, echo_out, cross; } DuplexScore;

static double near_gain(DuplexScore s) {
    // Project out the echo component before computing near gain.
    double p = s.cross / fmax(1., s.echo);
    return 20*log10((s.near_out-p*s.echo_out)/(s.near-p*s.cross));
}

typedef struct { double erle, solo, onset, together, strong, weak, leak; } DuplexMetrics;

static int test_duplex(int level, int speaker, DuplexMetrics *metrics) {
    CatVoiceDsp *dsp = cat_voice_create(1, level);
    if (!dsp) return 1;
    short render[N][2], mic[N][2], history[8][N][2] = {0};
    double voice[N][2] = {0}, echo[N][2] = {0};
    enum { FAR, SOLO, STRONG, WEAK, ONSET, TOGETHER, COUNT };
    DuplexScore scores[COUNT] = {0};
    int inferred = 0;
    seed = 817313u;
    // Near solo, far solo, then 200 ms syllables over sustained far voice.
    // In the last cycle both voices start together after a pause.
    for (int b=0; b<=1200; ++b) {
        int slot = b%200;
        int far = b>=200 && (b<1000 || slot>=15);
        int strong = slot>=150 && slot<170;
        int near = b<200 ? slot>=100 && slot<120 : b>=600 &&
            ((slot>=15 && slot<35) || (slot>=50 && slot<70) || (slot>=110 && slot<130) || strong);
        double current[N][2], reflection[N][2];
        for (int i=0; i<N; ++i) {
            double t = 6.283185307179586 * (b*N+i)/RATE;
            double pitch = 184*t + 6*sin(4*t);
            double far_voice = 2700*sin(pitch) + 1800*sin(4*pitch) + 3600*noise();
            double syllable = sin(229*t+9*sin(3*t)) + .65*sin(881*t+4*sin(7*t)) + .35*sin(1552*t);
            for (int c=0; c<2; ++c) {
                render[i][c] = far ? (short)(far_voice+1800*noise()) : 0;
                reflection[i][c] = .34*history[(b+4)%8][i][c]+.119*history[(b+1)%8][i][1-c];
                history[b%8][i][c] = render[i][c];
                current[i][c] = near ? (strong?1900:130)*syllable*(1-.15*c) : 0;
                mic[i][c] = (short)(reflection[i][c]+current[i][c]+65*noise());
            }
        }
        inferred += cat_voice_process_scene(dsp,&mic[0][0],&render[0][0],1,1,0,speaker);
        int a = b-1, s = a%200;
        int kind = -1;
        if (a>=100 && a<120) kind = SOLO;
        if (a>=400 && a<600) kind = FAR;
        if (a>=600) {
            if (s>=15 && s<25) kind = a<1000 ? ONSET : TOGETHER;
            if ((s>=50 && s<70) || (s>=110 && s<130)) kind = WEAK;
            if (s>=150 && s<170) kind = STRONG;
        }
        if (kind>=0) {
            DuplexScore *q = &scores[kind];
            for (int i=0; i<N; ++i) for (int c=0; c<2; ++c) {
                double v=voice[i][c], e=echo[i][c], y=mic[i][c];
                q->near+=v*v; q->echo+=e*e; q->output+=y*y;
                q->near_out+=v*y; q->echo_out+=e*y; q->cross+=v*e;
            }
        }
        memcpy(voice,current,sizeof(voice));
        memcpy(echo,reflection,sizeof(echo));
    }
    cat_voice_destroy(dsp);
    double erle=10*log10(scores[FAR].echo/fmax(1.,scores[FAR].output));
    double solo=near_gain(scores[SOLO]), onset=near_gain(scores[ONSET]);
    double strong=near_gain(scores[STRONG]), weak=near_gain(scores[WEAK]);
    double together=near_gain(scores[TOGETHER]);
    DuplexScore w=scores[WEAK];
    double leak=fabs((w.echo_out-w.cross*w.near_out/w.near)/(w.echo-w.cross*w.cross/w.near));
    *metrics = (DuplexMetrics){erle,solo,onset,together,strong,weak,leak};
    printf("Duplex NS%d %s far ERLE %.2f, near solo %.2f, onset %.2f, simultaneous %.2f, "
           "strong %.2f, weak %.2f, residual echo %.2f dB\n",
           level,speaker?"speaker":"control",erle,solo,onset,together,strong,weak,20*log10(leak));
    return !inferred;
}

static int compare_duplex(int level) {
    // Identical synthetic room and seed. Only the speaker protection changes.
    DuplexMetrics control, speaker;
    if (test_duplex(level,0,&control) || test_duplex(level,1,&speaker)) return 1;
    return !(speaker.erle>28 && speaker.erle>=control.erle-.5 && speaker.leak<.032 &&
             fabs(speaker.solo-control.solo)<.1 && fabs(speaker.strong-control.strong)<.25 &&
             fabs(speaker.solo)<3 && fabs(speaker.strong)<3 &&
             fabs(speaker.onset)<6 && speaker.onset>control.onset+4 &&
             fabs(speaker.together)<6 && speaker.together>control.together+.5 &&
             fabs(speaker.weak)<4 && speaker.weak>control.weak+2);
}

// Both output channels carry one changing-pitch talker. A 20 ms matcher
// frequently sees several plausible pitch periods. Move the dominant path
// from 70 to 75 or 120 ms. Measure the transition separately from steady state.
static int test_harmonic_slip(int delay_ms) {
    CatVoiceDsp *dsp = cat_voice_create(1, 2);
    if (!dsp) return 1;
    short render[N][2], mic[N][2], history[20 * N] = {0};
    double previous_echo = 0, input[3] = {0}, output[3] = {0};
    seed = 817313u;
    for (int b=0; b<=700; ++b) {
        double current_echo = 0;
        for (int i=0; i<N; ++i) {
            int n = b*N + i;
            double t = 6.283185307179586 * n / RATE;
            double pitch = 159*t + 17*sin(2.11*t) + 1.2*sin(5.2*t);
            double amp = fmin(1., fmax(0., .65+.37*sin(3.8*t)+.26*sin(7.3*t)+.24*cos(2.7*t)));
            double voice = .70*sin(pitch) + .48*sin(2*pitch+.3) + .31*sin(5*pitch+1) +
                           .26*cos(9*pitch+2) + .12*cos(13*pitch) + .09*noise();
            render[i][0] = render[i][1] = history[n%(20*N)] = (short)(4900*amp*voice);
            int m = n + 20*N - (b<400 ? 70 : delay_ms)*48;
            double echo = .34*history[m%(20*N)] + .10*history[(m-17*48)%(20*N)] -
                          .045*history[(m-61*48)%(20*N)];
            for (int c=0; c<2; ++c) {
                double x = echo * (1-.15*c);
                mic[i][c] = (short)(x + 65*noise());
                current_echo += x*x;
            }
        }
        cat_voice_process(dsp, &mic[0][0], &render[0][0]);
        int aligned = b-1;
        if (aligned>=150) {
            int phase = aligned<400 ? 0 : aligned<450 ? 1 : 2;
            input[phase] += previous_echo;
            for (int i=0; i<N; ++i) for (int c=0; c<2; ++c)
                output[phase] += (double)mic[i][c]*mic[i][c];
        }
        previous_echo = current_echo;
    }
    unsigned changes = cat_voice_path_changes(dsp);
    cat_voice_destroy(dsp);
    double db[3];
    for (int i=0; i<3; ++i) db[i] = 10*log10(input[i]/fmax(1.,output[i]));
    printf("Harmonic 70 to %d ms ERLE %.2f / %.2f / %.2f dB, changes %u\n", delay_ms,db[0],db[1],db[2],changes);
    return !(db[0]>10 && db[1]>8 && db[2]>14 && changes==2);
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
    for (int level=1; level<=3; ++level) failed+=compare_duplex(level);
    failed+=test_harmonic_slip(75);
    failed+=test_harmonic_slip(120);
    return failed;
}
