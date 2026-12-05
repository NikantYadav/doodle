# Host-side reference pipeline for the wake word

Python reference used to validate the Android implementation (not part of the Gradle build).

```bash
cd android
python3 -m venv /tmp/wake-work/venv && /tmp/wake-work/venv/bin/pip install ai-edge-litert numpy scipy pymicro-features piper-tts
# host build of the SAME C frontend that goes into the APK
cmake -S app/src/main/cpp -B /tmp/wake-work/hostbuild -DCMAKE_BUILD_TYPE=Release && cmake --build /tmp/wake-work/hostbuild
# TTS clips (download piper voices en_US-lessac-medium, en_US-ryan-medium, en_GB-alan-medium to /tmp/wake-work/voices first)
export WAKE_WORK=/tmp/wake-work
mkdir -p $WAKE_WORK/tts && (cd $WAKE_WORK && python /path/to/android/tools/wake/gen_tts.py)
python tools/wake/check_frontend.py   # native frontend == pymicro-features (uint16, byte for byte) + quantisation check
python tools/wake/check_detect.py     # every bundled model on every clip, ESPHome detection logic
python tools/wake/make_golden.py      # regenerates app/src/test/resources/golden/*.txt used by the JVM tests
```
`ref.py` is the ESPHome `streaming_model.cpp` logic in Python (stride from the input tensor, ring of uint8 probabilities,
`int(cutoff*255)`, strict `sum > cutoff*window`, `ignore_windows` starting at -100).
