// Thin C API around the TFLite Micro audio frontend, configured exactly like ESPHome micro_wake_word
// (esphome/components/micro_wake_word/preprocessor_settings.h) so features match microWakeWord training.
#pragma once
#include <stddef.h>
#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

#define MWW_FEATURE_SIZE 40

typedef struct MwwFrontend MwwFrontend;

/** step_ms is the manifest's feature_step_size (10 for all official v2 models). */
MwwFrontend* mww_frontend_create(int step_ms);
void mww_frontend_free(MwwFrontend* f);
/** Drops all buffered audio and noise-reduction state. */
void mww_frontend_reset(MwwFrontend* f);


/**
 * Feeds PCM16 mono 16 kHz samples. For every completed 30 ms window (10 ms step) appends one feature slice:
 *  - out_i8  (optional) 40 int8 values, ESPHome quantisation: clamp(((v * 256 + 333) / 666) - 128)
 *  - out_raw (optional) 40 raw uint16 frontend values (what pymicro-features / training sees, before scaling)
 * Returns the number of slices written. Capacity must be >= mww_frontend_max_slices(num_samples).
 */
size_t mww_frontend_process(MwwFrontend* f, const int16_t* samples, size_t num_samples,
                            int8_t* out_i8, uint16_t* out_raw);

/** Upper bound of slices produced by one call (frontend may hold up to 2 steps of leftover audio). */
size_t mww_frontend_max_slices(size_t num_samples);
/* (max slices is computed for the smallest supported step of 10 ms) */

/** The exact ESPHome uint16 -> int8 mapping, exposed for tests. */
int8_t mww_quantize_feature(uint16_t v);

#ifdef __cplusplus
}
#endif
