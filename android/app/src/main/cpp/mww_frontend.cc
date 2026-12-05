#include "mww_frontend.h"

#include <stdlib.h>

extern "C" {
#include "tensorflow/lite/experimental/microfrontend/lib/frontend.h"
#include "tensorflow/lite/experimental/microfrontend/lib/frontend_util.h"
}

// Values from esphome/components/micro_wake_word/preprocessor_settings.h (all microWakeWord models use these).
static const int kSampleRate = 16000;

struct MwwFrontend {
  int step_ms;
  FrontendConfig cfg;
  FrontendState st;
};

static bool populate(MwwFrontend* f) {
  f->cfg.window.size_ms = 30;
  f->cfg.window.step_size_ms = f->step_ms;
  f->cfg.filterbank.num_channels = MWW_FEATURE_SIZE;
  f->cfg.filterbank.lower_band_limit = 125.0f;
  f->cfg.filterbank.upper_band_limit = 7500.0f;
  f->cfg.noise_reduction.smoothing_bits = 10;
  f->cfg.noise_reduction.even_smoothing = 0.025f;
  f->cfg.noise_reduction.odd_smoothing = 0.06f;
  f->cfg.noise_reduction.min_signal_remaining = 0.05f;
  f->cfg.pcan_gain_control.enable_pcan = 1;
  f->cfg.pcan_gain_control.strength = 0.95f;
  f->cfg.pcan_gain_control.offset = 80.0f;
  f->cfg.pcan_gain_control.gain_bits = 21;
  f->cfg.log_scale.enable_log = 1;
  f->cfg.log_scale.scale_shift = 6;
  return FrontendPopulateState(&f->cfg, &f->st, kSampleRate) != 0;
}

MwwFrontend* mww_frontend_create(int step_ms) {
  if (step_ms < 10 || step_ms > 30) return nullptr;  // window is 30 ms; 10 ms is what all official models use
  MwwFrontend* f = (MwwFrontend*)calloc(1, sizeof(MwwFrontend));
  if (!f) return nullptr;
  f->step_ms = step_ms;
  if (!populate(f)) { free(f); return nullptr; }
  return f;
}

void mww_frontend_free(MwwFrontend* f) {
  if (!f) return;
  FrontendFreeStateContents(&f->st);
  free(f);
}

void mww_frontend_reset(MwwFrontend* f) {
  if (!f) return;
  FrontendFreeStateContents(&f->st);
  populate(f);
}

int8_t mww_quantize_feature(uint16_t v) {
  // input = (feature * 256) / (25.6 * 26.0) - 128, in integer math, exactly as ESPHome does.
  int32_t value = ((int32_t)v * 256 + 666 / 2) / 666;
  value -= 128;
  if (value < -128) value = -128;
  if (value > 127) value = 127;
  return (int8_t)value;
}

size_t mww_frontend_max_slices(size_t num_samples) { return num_samples / (kSampleRate / 1000 * 10) + 2; }

size_t mww_frontend_process(MwwFrontend* f, const int16_t* samples, size_t num_samples,
                            int8_t* out_i8, uint16_t* out_raw) {
  size_t produced = 0;
  while (num_samples > 0) {
    size_t read = 0;
    FrontendOutput o = FrontendProcessSamples(&f->st, samples, num_samples, &read);
    if (read == 0) break;  // defensive: never spin
    samples += read;
    num_samples -= read;
    if (o.size == MWW_FEATURE_SIZE) {
      for (size_t i = 0; i < MWW_FEATURE_SIZE; ++i) {
        if (out_i8) out_i8[produced * MWW_FEATURE_SIZE + i] = mww_quantize_feature(o.values[i]);
        if (out_raw) out_raw[produced * MWW_FEATURE_SIZE + i] = o.values[i];
      }
      ++produced;
    }
  }
  return produced;
}
