#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct CatVoiceDsp CatVoiceDsp;
enum { CAT_VOICE_RATE = 48000, CAT_VOICE_FRAMES = 480, CAT_VOICE_SAMPLES = 960 };
CatVoiceDsp *cat_voice_create(int echo_enabled, int noise_level);
void cat_voice_process(CatVoiceDsp *state, int16_t *microphone, const int16_t *playout);
void cat_voice_destroy(CatVoiceDsp *state);

#ifdef __cplusplus
}
#endif
