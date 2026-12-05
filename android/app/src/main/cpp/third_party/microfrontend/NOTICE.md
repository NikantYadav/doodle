# Vendored: TensorFlow Lite Micro audio frontend + kissfft

Source: the `pymicro-features` 2.0.2 source distribution (https://github.com/OHF-Voice/pymicro-features, Apache-2.0),
which vendors the TensorFlow Lite Micro "microfrontend" and kissfft. This is the exact feature extractor that
microWakeWord (https://github.com/kahrendt/microWakeWord) trains with and ESPHome `micro_wake_word` runs.

Only the library sources needed at runtime are included (tests, io helpers and demo mains are dropped). Files are unmodified
except that kissfft carries the "Patched" `#include <stdint.h>` already present upstream.

* `tensorflow/lite/experimental/microfrontend/lib/*`  Copyright The TensorFlow Authors, Apache License 2.0
  (http://www.apache.org/licenses/LICENSE-2.0)
* `kissfft/*`  Copyright (c) 2003-2010, Mark Borgerding. BSD-3-Clause (full text at the top of `kissfft/kiss_fft.cc`).

Build flags (see `../../CMakeLists.txt`): `-DFIXED_POINT=16`, as in pymicro-features' setup.py.
