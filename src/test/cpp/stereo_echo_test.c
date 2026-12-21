#include <speex/speex_echo.h>
#include <math.h>
#include <stdint.h>
#include <stdio.h>

enum { RATE = 48000, N = RATE / 100 };
static uint32_t seed = 2654435761u;
static double noise(void) {
    seed = seed * 1664525u + 1013904223u;
    return (double)(seed >> 16) / 32768 - 1;
}

int main(void) {
    int rate = RATE;
    SpeexEchoState *aec = speex_echo_state_init_mc(N, 16 * N, 2, 2);
    if (!aec || speex_echo_ctl(aec, SPEEX_ECHO_SET_SAMPLING_RATE, &rate)) return 1;
    static short ref[RATE][2];
    double input[2] = {0}, residual[2] = {0}, near_power[2] = {0}, talk[2] = {0};
    double near_correlation[2] = {0}, echo_correlation[2] = {0}, echo_power[2] = {0};
    short mic[N][2], clean[N][2], render[N][2];
    double local[N][2], echo[N][2];
    // Independent broadband sources. Reflections from both speakers arrive
    // after 40 and 73 ms. Add uncorrelated near speech after adaptation.
    for (int block = 0; block < 1800; ++block) {
        for (int i = 0; i < N; ++i) {
            int n = block * N + i;
            for (int c = 0; c < 2; ++c) {
                render[i][c] = ref[n % RATE][c] = (short)(9000 * noise());
                echo[i][c] = .37 * ref[(n + RATE - 1920) % RATE][c] +
                             .14 * ref[(n + RATE - 3504) % RATE][1 - c];
                double phase = 6.283185307 * n / RATE;
                local[i][c] = block < 1200 ? 0 :
                    2000 * sin((268 + c * 60) * phase + 11 * sin(phase)) +
                    1800 * sin((796 + c * 70) * phase) + 600 * noise();
                mic[i][c] = (short)(local[i][c] + echo[i][c]);
            }
        }
        speex_echo_cancellation(aec, &mic[0][0], &render[0][0], &clean[0][0]);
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
    speex_echo_state_destroy(aec);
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
