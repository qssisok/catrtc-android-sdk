#pragma once
#include <stdint.h>
#ifdef __cplusplus
extern "C" {
#endif

typedef struct CatVoiceDsp CatVoiceDsp;
enum { CAT_VOICE_RATE = 48000, CAT_VOICE_FRAMES = 480, CAT_VOICE_SAMPLES = 960 };
CatVoiceDsp *cat_voice_create(int echo_enabled, int noise_level);
// Returns one when the active model ran inference on a non-silent channel.
int cat_voice_process(CatVoiceDsp *state, int16_t *microphone, const int16_t *playout);
int cat_voice_process_scene(CatVoiceDsp *state, int16_t *microphone, const int16_t *playout,
                            int echo_enabled, int noise_enabled, int music, int speaker);
unsigned cat_voice_path_changes(const CatVoiceDsp *state);
void cat_voice_destroy(CatVoiceDsp *state);

#ifdef __cplusplus
}
#endif
