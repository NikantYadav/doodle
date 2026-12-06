# Frizz tablet client (Android)

Always-on voice assistant client for a Samsung Galaxy Tab A 10.1 (SM-T515, Android 11, 2 GB RAM, landscape).
Talks to Gemini Live directly over WebSocket (ephemeral token) and to the Frizz hub over HTTPS. See `../CONTRACT.md`.

Package `dev.frizz.tablet`, minSdk 26, target 35, Kotlin + Jetpack Compose.

## Build

```bash
cd android
./gradlew assembleDebug          # -> app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # JSON parsing/building + tool routing tests
```
Needs JDK 17, the Android SDK and NDK 27.1 + CMake 3.22.1 (`local.properties` has `sdk.dir`).

## Install via adb

1. On the tablet: Settings > About tablet > Software information > tap *Build number* 7 times; then
   Settings > Developer options > enable *USB debugging* (or *Wireless debugging*).
2. `adb install -r app/build/outputs/apk/debug/app-debug.apk`
   (wireless: `adb connect <tablet-ip>:<port>` first).
3. Optional, grant permissions from the PC instead of the UI:
   ```bash
   adb shell pm grant dev.frizz.tablet android.permission.RECORD_AUDIO
   adb shell appops set dev.frizz.tablet WRITE_SETTINGS allow
   adb shell appops set dev.frizz.tablet SYSTEM_ALERT_WINDOW allow
   adb shell dumpsys deviceidle whitelist +dev.frizz.tablet
   ```
4. Launch: `adb shell am start -n dev.frizz.tablet/.ui.MainActivity`

## First-run setup

The Settings screen opens automatically on first launch.

| Field | Value |
|---|---|
| Hub URL | e.g. `https://your-hub.vercel.app` (plain `http://` LAN URLs also work) |
| Device key | the hub's `FRIZZ_DEVICE_KEY` (sent as `X-Frizz-Key`) |
| Wake word | one of the bundled microWakeWord models (Hey Jarvis (default), Okay Nabu, Alexa, Hey Mycroft), *Custom* (imported) or *Off* |
| Sensitivity | 0..1, 0.5 = threshold as trained; higher = more detections and more false alarms |

Use *Test connection* (calls `/api/health`), then *Save*. Then grant, in the Permissions block:
microphone, ignore battery optimisation, modify system settings (brightness), display over other apps
(needed so the boot receiver and `open_app` can start activities from the background).

Tap the orb at any time to talk without the wake word; tap again to end the conversation.
The gear (top right) reopens settings.

### Wake word (microWakeWord, free and offline)

The wake word runs entirely on the tablet with [microWakeWord](https://github.com/kahrendt/microWakeWord) models, the same
tiny streaming TFLite models ESPHome uses for its voice satellites. No account, no access key, no network.

* Bundled models (`app/src/main/assets/wakewords/`, copied unmodified from
  https://github.com/esphome/micro-wake-word-models `models/v2/`, Apache-2.0): `hey_jarvis` (default), `okay_nabu`, `alexa`,
  `hey_mycroft`. Each is a `.tflite` plus a `.json` manifest (`probability_cutoff`, `sliding_window_size`, `feature_step_size`).
* Pipeline: mic (16 kHz PCM16, own `AudioRecord`) -> TFLite Micro audio *microfrontend* (vendored C sources, built with the NDK;
  30 ms window, 10 ms step, 40 mel channels, noise reduction, PCAN, log scale: the exact training front end) -> features scaled to
  int8 with ESPHome's formula `((v * 256 + 333) / 666) - 128` -> the streaming model (LiteRT / TFLite `Interpreter`; the model keeps
  its state in TFLite resource variables across calls, `stride` = 3 slices per invoke) -> uint8 probability -> average of the last
  `sliding_window_size` outputs `>` `int(cutoff * 255)` -> wake. After a detection (and after every start of the listener) the detector
  is blocked for 100 slices (about 1 s) exactly like ESPHome's `ignore_windows`, so one utterance triggers once.
  The engine is rebuilt on every start, which resets the model state.
* **Sensitivity** slider moves the cutoff by up to +-0.20 around the manifest value (0.5 = as trained, so Hey Jarvis 0.97 -> 0.77 at
  the right end, 0.995 at the left end). Raise it if the wake word is not heard (the Tab A mic is weak), lower it on false alarms.
* **Import custom model**: Settings > Wake word > *Import .tflite + .json* and select **both** files at once. The app checks the
  `TFL3` header, the manifest, and that TFLite loads the model with input `[1, N, 40]` int8 / output `[1, 1]` uint8 before accepting
  it (stored in `files/wakewords/custom.*`), then offers *Custom: <wake_word>* in the list.
* Tap-to-talk always works; *Off* disables listening for a wake word (the mic is then only used inside a session).
* Native libraries are built for `arm64-v8a` and `armeabi-v7a` (the SM-T515 is arm64 hardware, but some firmwares run a 32-bit userspace).

#### Training a custom wake word (e.g. "Hey Frizz")

1. Open the microWakeWord training notebook (Google Colab) linked from https://github.com/kahrendt/microWakeWord
   (`notebooks/basic_training_notebook.ipynb`). Use a GPU runtime.
2. Set the target phrase (spell it phonetically if needed, e.g. `hey frizz`), run the cells: it synthesises thousands of positive
   clips with Piper TTS, augments them with noise/reverb, downloads the negative-speech/background datasets and trains.
3. The last cell exports a quantised streaming model `<name>.tflite` and a manifest `<name>.json`. If the notebook did not write the
   manifest, create it by hand (this is what the app reads):
   ```json
   { "type": "micro", "wake_word": "Hey Frizz", "version": 2,
     "micro": { "probability_cutoff": 0.9, "sliding_window_size": 5, "feature_step_size": 10 } }
   ```
   `probability_cutoff` is the notebook's reported best cutoff for your false-accept budget; `feature_step_size` must be the step
   (ms) used when training (10 for the stock notebook). Do not change the audio settings in the notebook: the app's frontend is fixed
   to the microWakeWord defaults.
4. Copy both files to the tablet (`adb push hey_frizz.tflite hey_frizz.json /sdcard/Download/`) and import them in Settings.
   Tune with the sensitivity slider.

#### Verifying the pipeline

* `./gradlew testDebugUnitTest` checks the manifests/`TFL3` magic of the bundled models, the sensitivity-to-cutoff math and the
  detector against golden probability sequences produced by the reference pipeline (Python `ai-edge-litert` + the same C frontend).
* Debug builds bundle a few synthetic clips and a receiver that pushes a WAV through the very same engine the microphone uses:
  ```bash
  adb shell am broadcast -a dev.frizz.tablet.debug.WAKE_SELFTEST -p dev.frizz.tablet \
      --es model hey_jarvis --es wav hey_jarvis__lessac_en_US_1.0.wav
  adb logcat -s WakeSelfTest        # detections=[...] maxProb=255 ...
  ```
* `app/src/androidTest/.../WakeWordInstrumentedTest.kt` asserts detections/no false alarms on those clips on a device or emulator
  (`./gradlew connectedDebugAndroidTest`; for an x86_64 emulator add `-PwithX86`).

#### Licences and attribution

* Models and manifests: Copyright Open Home Foundation / Kevin Ahrendt, Apache License 2.0
  (`assets/wakewords/LICENSE-*.txt`, `NOTICE-*.txt`). "Hey Jarvis", "Alexa" etc. are names of third-party products/characters used
  only to say what a model detects; no affiliation is claimed.
* Audio frontend: TensorFlow Lite Micro `microfrontend` (Apache-2.0, The TensorFlow Authors) and kissfft (BSD-3-Clause, Mark
  Borgerding), vendored from `pymicro-features` 2.0.2 in `app/src/main/cpp/third_party/microfrontend` (see its `NOTICE.md`).
* Inference: LiteRT / TensorFlow Lite (`com.google.ai.edge.litert:litert`, Apache-2.0).
* Debug-only test clips were synthesised with Piper TTS voices (`en_US-lessac-medium`, `en_US-ryan-medium`, `en_GB-alan-medium`).

## How a conversation works

Wake word (microWakeWord, own `AudioRecord`) -> chime -> `GET /api/session` -> WebSocket to `ws_url` -> send
`{"setup":...}` -> wait for `setupComplete` -> stream mic (16 kHz PCM16, VOICE_COMMUNICATION + AEC/NS) as
`realtimeInput.audio` -> play 24 kHz PCM16 from `serverContent.modelTurn`. Wake engine and session mic are never open
together; the wake `AudioRecord` is released before the session recorder starts and restarted afterwards.
The session ends after the configured silence time (default 12 s), on `stop_listening`, on `goAway`, or on tap.
Unexpected socket drops reconnect up to twice with a fresh `/api/session`.

Device tools implemented locally: `set_timer`, `cancel_timer`, `set_volume` (STREAM_MUSIC), `set_brightness`
(system if *Modify system settings* is granted, otherwise this app's window brightness only), `open_app`
(fuzzy match on launcher labels), `stop_listening`, `get_device_status`. Every other tool goes to
`POST {hub}/api/tools/{name}` per `tool_targets`. Reminders are polled from `/api/events` every 30 s and spoken with
Android TTS.

## Samsung Galaxy Tab A tips

- **Battery optimisation**: Settings > Apps > Frizz > Battery > *Unrestricted* (and accept the in-app prompt).
- **Never sleeping apps**: Settings > Device care (Battery) > Battery > Background usage limits > *Never sleeping apps* > add Frizz;
  remove it from *Sleeping apps* / *Deep sleeping apps*. Turn off *Put unused apps to sleep*.
- **Protect battery**: Settings > Battery > More battery settings > *Protect battery* (limit to 85 %) if the tablet stays plugged in 24/7.
- **Keep the screen on**: the app holds `FLAG_KEEP_SCREEN_ON` while it is in the foreground. Also set
  Settings > Display > Screen timeout to the maximum (30 min) as a fallback, and leave Frizz open (pin it with
  Recents > app icon > *Keep open*, or Screen pinning).
- **Auto-start**: the app starts its service from `BOOT_COMPLETED`. Grant *Display over other apps* so it can also bring its
  screen up. Android 11 may silence the mic of a microphone service that was started purely in the background; if the screen
  shows "Microphone blocked ... open the app once", opening the app (it re-starts the wake listener) fixes it. Launching Frizz after a
  reboot (or leaving it as the foreground app) is the reliable setup.
- **Spotify**: install Spotify and log in on the tablet. While it is installed and logged in the tablet shows up as a Spotify
  Connect device named after the tablet (Settings > About tablet > Device name), which the hub's music plugin can target.
  Open Spotify once after boot so its connect service is running.
- **Wi-Fi**: Settings > Wi-Fi > Advanced > *Switch to mobile data* off; keep Wi-Fi on during sleep (Advanced > *Keep Wi-Fi on during sleep: Always*).
  The service also holds a high-performance Wi-Fi lock and a partial wake lock while running.
- **Volume**: voice output uses the media stream; `set_volume` changes STREAM_MUSIC.
- The device has a poor speaker/mic geometry. *Mute mic while Frizz speaks* (default on) avoids Frizz hearing itself,
  at the cost of voice barge-in; turn it off if echo cancellation works well on your unit.

## UI

Smart-display style, designed for a wall/table tablet viewed from across the room (reference: SM-T515, 1920x1200). Landscape and portrait
have separate layouts (`BoxWithConstraints`); the activity handles `configChanges`, so rotating never restarts the service or a session.

* **Home (idle)**: huge thin clock (fixed-width glyph cells = tabular digits), greeting, date, weather glance (hub tool `get_weather`,
  refreshed every 30 min by the controller), now-playing card, timer ring/chips, small orb with "Say "Hey Jarvis"".
* **Conversation**: the orb becomes the hero, an audio-reactive blob driven by mic RMS (listening) and output RMS (speaking), both exposed as
  `AssistantState.micLevel / outLevel` (separate StateFlows, so level updates never recompose the screen). Live transcript (user + assistant lines),
  cards below, dimmed mini clock.
* **Aurora background** tinted by state (idle indigo, listening teal, thinking violet, speaking magenta/amber, error red) and by the album art colour
  while music plays (own hue histogram, no extra dependency). Drawn at ~15 fps, draw-phase only.
* **Cards**: now_playing (large art, shadow, glass panel), list, text, timer ring. Reminders and finished timers show a full-screen alert with Dismiss.
* **Night mode** (Settings > Display, default 22:00-07:00): minimal dim amber clock, window brightness ~1 %, no animation; tap wakes the normal UI for 20 s.
  It overrides the theme. **Burn-in**: the clock block drifts a few dp every ~4 minutes.
* **Theme**: Dark (default), Light (warm off-white, pastel aurora, light glass) or System; applied instantly, persisted.
* Tap the orb = talk, long-press = settings (the small gear in the status row also opens them). Status row: hub dot, mic/wake word, battery when not charging.
* Settings: grouped sections (Connection, Wake word, Display & Night mode, Audio, Permissions, About); two-pane in landscape, one scroll in portrait.
* Typeface: Manrope (SIL OFL 1.1), `res/font/manrope.ttf`, licence in `assets/licenses/OFL-Manrope.txt`.
* Performance: the orb runs a ~30 fps frame loop that rebuilds two preallocated Paths in place and draws cached brushes; the aurora is throttled;
  night mode runs no animation loops.
* Debug builds only: `adb shell am broadcast -n dev.frizz.tablet/.debug.DemoReceiver -a dev.frizz.tablet.debug.DEMO --es state speaking`
  (states: idle, idle_full, listening, thinking, speaking, speaking_card, music, error, alarm, reminder; extras `theme`, `night_start`, `night_end`,
  `hub`, `shot <name>` = PixelCopy screenshot to `files/shots/`). Screenshots live in `android/screenshots/`.

## Code map

```
app/src/main/java/dev/frizz/tablet/
  FrizzApp.kt
  data/Settings.kt              SharedPreferences settings (readable from boot receiver)
  net/HubClient.kt, Models.kt   /api/session, /api/tools/{name}, /api/events, /api/health + JSON parsing
  live/LiveSession.kt           OkHttp WebSocket to Gemini Live (text + binary frames)
  live/LiveMessages.kt          pure JSON builders/parsers (setup, audio chunk, toolResponse, server messages)
  audio/MicStreamer.kt          16 kHz capture, AEC/NS
  audio/PcmPlayer.kt            24 kHz streaming AudioTrack with flush
  audio/Sounds.kt               generated chimes, alarm ringtone, TextToSpeech
  wake/WakeWordEngine.kt        own AudioRecord loop -> MicroWakeEngine (mic is released before a session starts)
  wake/MicroWakeEngine.kt       JNI frontend + TFLite streaming model + detector
  wake/MicroWakeDetector.kt     ESPHome sliding-window / cutoff / refractory logic (pure Kotlin, unit tested)
  wake/MicroFrontend.kt         JNI wrapper of the vendored TFLite Micro audio frontend (src/main/cpp)
  wake/WakeManifest.kt, WakeModels.kt  manifest parsing, sensitivity->cutoff, bundled/custom model catalogue + import
  tools/ToolRouter.kt           device/hub routing + ToolDispatcher
  tools/DeviceTools.kt, TimerManager.kt, AppMatcher.kt
  service/AssistantService.kt   foreground service (microphone), wake/wifi locks
  service/AssistantController.kt  state machine: wake -> session -> tools -> wake; reminder poller
  service/AssistantState.kt     StateFlow<UiState> consumed by the UI
  service/BootReceiver.kt
  ui/MainActivity.kt, AmbientScreen.kt (home/conversation/night/alert layouts), Orb.kt, Aurora.kt, Clock.kt, Cards.kt, Glyphs.kt,
     SettingsScreen.kt, Theme.kt (dark/light palettes, Manrope), Permissions.kt
app/src/test/...                JSON parsing/building, tool routing, fuzzy app match, wake word manifests/detector
app/src/main/cpp/               microfrontend C sources + JNI (CMake, NDK 27)
app/src/debug, app/src/androidTest  wake word self-test receiver, instrumented test
```
