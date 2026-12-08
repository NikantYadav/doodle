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
* **Sensitivity** slider (Settings > Wake word): middle = the default threshold, left = almost never (threshold 99.5 %), right =
  wakes easily (50 %). The middle is 0.10 *below* the cutoff the model ships with (Hey Jarvis 0.97 -> 0.87), because on 2 h of real
  read speech (LibriSpeech) there were no false accepts down to 0.70 while real voices score lower than the TTS the model was
  trained on. Custom models keep their own cutoff in the middle. The 10-attempt test (below) suggests a value for your voice.
* **Gain**: *Auto* (default) raises quiet speech up to +24 dB before the frontend and never clips loud speech; fixed 0..+30 dB is
  selectable on the diagnostics screen. **Audio source**: VOICE_RECOGNITION (default), MIC, VOICE_COMMUNICATION (echo cancelled,
  meant for music playing) or UNPROCESSED, also chosen there. Both are stored in `frizz_wake` preferences.
* **Warm-up**: the detector is blocked for 20 slices (0.2 s) after every (re)start instead of ESPHome's 1 s. With the 1 s block a
  phrase that starts within ~0.4 s of a restart (right after the end-of-session chime) was swallowed completely (40 % detected at
  t = 0). After a detection the 1 s refractory period is unchanged.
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

#### Listener lifecycle (why it used to stop for good) and the watchdog

The old engine ran one thread that, on `AudioRecord.read() < 0` (dead object, mic taken by another client) or any exception, set
`running = false` and exited without telling anyone; the controller only looked at that flag when the UI came back to the
foreground, and the screen kept saying "Hey Jarvis" was active. Other holes: `start()` failing after a session (mic not free yet)
was shown once and never retried, a cancelled session job could leave `sessionRunning` stuck (wake never re-armed), a stale
thread could clobber the `running` flag of its replacement, and an Android 11 silenced microphone (all-zero audio) was reported
once and then ignored.

`WakeSupervisor` (pure Kotlin, JVM-tested with a virtual clock) now owns the listener:

* every end of the capture thread reports a reason: `WAKE`, `READ_ERROR`, `EXCEPTION`, `STALLED` (or `STOPPED` on request);
* a watchdog (every 0.5 s) checks the last audio frame (3 s without = wedged, 5 s for the first frame), all-zero audio (3 s) and
  `AudioRecordingCallback.isClientSilenced`; a silenced/zero microphone is reopened every 20 s, and after 15 s the app asks to be
  brought to the foreground (needs *display over other apps*; at most once per 10 min), which un-silences a background-started
  microphone service on Android 11;
* a dead listener is restarted with backoff 0, 0.5, 1, 2, 4, 8, 15, 30 s (reset after 10 s of healthy audio) forever; fatal
  errors (model missing, native library missing) are shown and not retried;
* a wake that no session takes over (not configured, ...) re-arms itself after 6 s; the session coroutine is started `ATOMIC`
  so a cancel cannot skip its `finally` (which re-arms the wake word); the UI coming back calls `kick()`;
* the status row and the orb follow `WakeWordEngine.health` (LISTENING only after real audio frames arrived), not the return
  value of `start()`;
* all events are kept in a ring-buffer log (`files/wake-events.log`, survives process death; first line of every process start)
  that the diagnostics screen shows.

#### Wake word diagnostics (Settings > Wake word > *Wake word diagnostics*)

Pauses the normal listener (mic released), runs its own probe through the same engine, and resumes the listener when closed.

* live mic level (dBFS, with a -60 dBFS "hard for the model" line), live wake probability with a 2 s peak hold and the threshold line;
* **Say it 10 times**: records the peak probability of each attempt (a missed attempt shows as ~0 %), then suggests a sensitivity
  (highest threshold that still catches 9 of 10 with a 10 % margin, never below 60 %) with an *Apply* button;
* audio source and gain selectors (persisted);
* **Self-test**: bundled clips (`app/src/debug/assets/selftest`, so in the normal debug APK, expected values from
  `tools/wake/make_selftest.py`) through the real on-device engine, expected vs actual (max probability, peak window average,
  detections) plus the loaded native ABI. *All pass* = native code and TFLite behave on this ABI exactly like the PC reference, so a
  failed wake is acoustic (level, noise, accent, music), the threshold, or the listener lifecycle (see the log). *Probabilities
  differ or crash* = an ARM/runtime problem, not tuning;
* throughput: frames/s (expect 25), feature slices/s (100), audio seconds per second (1.00; less = dropped audio), engine ms per
  40 ms frame (CPU headroom);
* the event log.

#### Verifying the pipeline

* `./gradlew testDebugUnitTest` checks the manifests/`TFL3` magic of the bundled models, the sensitivity-to-cutoff math and the
  detector against golden probability sequences produced by the reference pipeline (Python `ai-edge-litert` + the same C frontend). Host evaluation tools: `tools/wake/gen_corpus.py` (Piper voices incl. Indian-accented CMU ARCTIC/VCTK speakers), `sweep.py` (level/noise/reverb/voice), `fa_libri.py` (false accepts per hour on real speech), `longrun.py` (hours of continuous audio incl. music), `startup.py` (warm-up), `make_selftest.py`.
* Debug builds bundle a few synthetic clips and a receiver that pushes a WAV through the very same engine the microphone uses:
  ```bash
  adb shell am broadcast -a dev.frizz.tablet.debug.WAKE_SELFTEST -p dev.frizz.tablet \
      --es model hey_jarvis --es wav hey_jarvis__lessac_en_US_1.0.wav
  adb logcat -s WakeSelfTest        # detections=[...] maxProb=255 ...
  ```
* `WakeSupervisorTest` covers every listener failure path (read error, exception, wedged thread, no first frame, zero audio, silenced flag, open failures, fatal error, stale events, unclean stop, pause/resume, kick) and 160 wake -> session -> re-arm cycles with random failures.
* `app/src/androidTest/.../WakeWordInstrumentedTest.kt` asserts detections/no false alarms on those clips, the self-test against the host reference, and that the supervisor reports an honest state and releases the mic, on a device or emulator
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
* **Background**: a faint, slow, single-hue tone (idle almost neutral grey, listening teal, thinking cool grey-blue, speaking warm amber, error red); with music playing the album-art colour may tint it, but desaturated, very subtle, and purple/pink hues fall back to neutral (`DominantColor.subdue`). No purple, violet, indigo, magenta or pink anywhere (unit-tested in `ColourPolicyTest`).
* **Cards**: now_playing (large art, quiet solid card), list, text, timer ring. Reminders and finished timers show a full-screen alert with Dismiss.
* **Theme**: Dark (default), Light (cool pale grey, faint pastel tone, white cards) or System; applied instantly, persisted. The screen always runs at the system brightness (there is no night mode; only an explicit `set_brightness` voice command changes it).
* **Burn-in protection**: the clock block drifts a few dp every ~4 minutes.
* Tap the orb = talk, long-press = settings (the small gear in the status row also opens them). Status row: hub dot, mic/wake word, battery when not charging.
* **Music while talking** (Settings > Audio > "When I'm talking to Frizz": Lower music (default) / Pause music / Do nothing). Decision logic is the pure class
  `audio/DuckPolicy.kt` (unit tested), Android side `audio/DuckController.kt`:
  focus is requested at the very start of `beginSession()` (before the wake engine is released, the chime and any network work): transient may-duck for
  Lower, transient for Pause (`FocusHelper`). Lower additionally caps `STREAM_MUSIC` (about 20 % of the range, never below 1) while LISTENING, only if other
  media is really playing (`isMusicActive` or an active MEDIA/GAME playback configuration, sampled before the chime) and the output is not fixed-volume.
  The cap ramps in over ~150 ms starting after the chime (so the chime stays audible), is lifted while SPEAKING (Frizz's own voice is on the music stream; focus keeps
  the music ducked) and re-applied when listening resumes; a phase must be stable for 120 ms (speaking) / 500 ms (listening) before a ramp starts, so brief phase
  changes do not pump. Any volume we did not write (hardware keys, `set_volume`, `set_spotify_volume`) is detected through `VOLUME_CHANGED_ACTION` (own ramp echoes and
  one step of Bluetooth absolute-volume rounding are ignored) and wins: we stop touching the stream and restore nothing over it. The original level is persisted while
  lowered and repaired at the next service start after a crash or kill. If a Spotify `pause` tool ran during the conversation, the transient focus is replaced by a
  permanent one for 15 s before being abandoned, so the player does not auto-resume what the user just paused. Timers, alarms and reminders use their own streams.
* Settings: grouped sections (Connection, Wake word, Display, Audio, Permissions, About); two-pane in landscape, one scroll in portrait.
* Typeface: Manrope (SIL OFL 1.1), `res/font/manrope.ttf`, licence in `assets/licenses/OFL-Manrope.txt`.
* Performance: the orb runs a ~30 fps frame loop that rebuilds two preallocated Paths in place and draws cached brushes;
  the aurora is throttled.
* Debug builds only: `adb shell am broadcast -n dev.frizz.tablet/.debug.DemoReceiver -a dev.frizz.tablet.debug.DEMO --es state speaking`
  (states: idle, idle_full, listening, thinking, speaking, speaking_card, music, error, alarm, reminder, plus the adaptive-screen states listed below; extras `theme`,
  `hub`, `shot <name>` = PixelCopy screenshot to `files/shots/`). Screenshots live in `android/screenshots/`.

## v2 additions (CONTRACT.md "v2 additions")

* **Fast start**: `net/SessionPrefetcher.kt` keeps ONE prefetched session (refill at start, after a session, at `new_session_expires_at` minus 2 min, discarded on guest or config change, back-off 1/5/15 min, 503 Retry-After; an old hub without `new_session_expires_at` never gets a cached session, only buffering). The session mic starts at the wake event, `live/AudioGate.kt` buffers up to 10 s and flushes in order after setupComplete, replays unacknowledged audio on reconnect, and masks the chime. Timings are shown in Settings > About.
* **Screens** (`ui/screens/`, state in `AssistantState.screen`, logic in `service/ScreenManager.kt`): video (YouTube IFrame player, voice via `media_control`, fallback intent for errors 101/150/153, paused during a conversation and resumed unless told to stop), reader (adjustable text size, Open original), web view (`open_url`, https only, no JS bridge, no file access), panels (all section kinds, `say` taps, optimistic checklist ticks, pinned panels as compact home cards) (the full-screen panel view is what "Expand" opens). Back gesture and `close_screen` return home (see the close order below); WebViews are destroyed when closed. The model-drawn HTML `display` feature was removed; an old `display` card is shown as a plain text card.
* **Adaptive screen** (CONTRACT.md "Adaptive screen"; Frizz's own native frontend, no HTML, no WebView for generated content):
  * *Answer elements*: a `panel` card becomes `UiState.answer` (`service/AnswerLogic.kt`), never a full-screen screen. All section kinds render
    natively (`ui/screens/PanelScreen.kt` `SectionCard`, shared with the expanded view): `hero` (one big number, caption, icon), `tiles` (forecast row, scrolls
    sideways when narrow), `compare` (2 to 4 options, 2x2 or stacked when narrow), item `icon` (sun, cloud, rain, snow, storm, fog, wind, moon), section
    `width` (`ui/screens/PanelLayout.kt`: two consecutive halves share a row when the pane is >= 640 dp, a lone half is full width, a missing width is chosen by
    kind). The pane (`ui/AnswerElements.kt`) has a fixed header (title, expand, close) over its own scroll area, so long content never pushes the orb or the
    close button away. Sections enter one after another (graphicsLayer only); an update with the same panel id happens in place (one flash, no replay).
  * *Layout*: while an answer is on screen, talking and idle are ONE composition (`AnswerLandscape` / `AnswerPortrait` in `AmbientScreen.kt`): the orb and the
    clock only resize (animated), the elements keep place and scroll position when the conversation ends. Landscape: orb column at the side; portrait:
    orb on top while talking (the clock takes that place when idle). Timers and the song card stay visible; lyrics never cover an answer.
  * *Lifetime* (pure, `AnswerLogic.expired`; all state is inside `Answer`): never while a conversation runs; then 5 min after the conversation ended or the last
    touch, 45 min with a checklist or steps, mood only 2 min. Removed by its close button, `close_screen`, a new panel, guest toggle, or timeout (checked every 10 s).
    Same id = update in place. Ticks and `say` taps work everywhere (ticks also update the answer's own panel).
  * *Sheet*: with a video, article, web page or panel view open, it stays open and the answer shows as a sheet (`AnswerSheet`, 62 % of the height) until closed or
    the conversation ends (the answer then stays for the home screen). Close order for `close_screen` and Back: sheet, then screen, then the answer
    (`AnswerLogic.closeStep`); a screen's own X button closes that screen directly. Expand moves the answer into the full-screen panel view.
  * *Mood* (`ui/MoodColors.kt`): warm, cool, fresh, sunny, calm, alert tint the aurora background, the orb and the elements' accent smoothly, in both themes
    (stronger in dark, gentler in light so text contrast is never reduced; `ColourPolicyTest` checks it at the strongest point of the tint). The album tint only
    applies when there is no mood, and an error always wins. A `mood` card (or `show_panel` without sections) only tints.
  * *Home look* (`set_home`, pure logic `data/HomeLook.kt`, persisted in Settings, applied at once): clock small|normal|large|hidden|smaller|larger, position
    left|center|right (right also moves the landscape orb column), weather/greeting/date/pinned on or off, accent default|teal|green|blue|amber|red (also
    colours the listening orb, the aurora and the Material controls), theme dark|light|system, `reset` first restores everything including the theme (dark).
    Validation is all-or-nothing: any invalid value (an accent like purple or pink does not exist) returns `{"ok":false,"error":"... choose one of: ..."}` and changes
    nothing. Settings > Display > "Reset home look". The orb can not be hidden (it is the tap-to-talk button).
  * *Media rule kept*: `service/MediaRule.kt` holds the rule of the previous commit as pure code. `show_panel` and `set_home` never count as "something else was
    asked": next to a song or video request they are ignored, and a tool message made only of them leaves the quiet state untouched (so a panel sent after the song
    started does not bring the speech back).
* **LifeOS** (Settings > LifeOS, applied at once; `data/Nudges.kt`, `data/Today.kt`, `ui/LifeSettings.kt`, `ui/TodayCard.kt`): the settings go to the hub as `/api/events` parameters. `lifeos` events become one chime, spoken line and "LifeOS" card (`onNudges` in `AssistantController`), only a chime while media plays unless turned off, never the full-screen reminder alert. The home screen shows now / next / left under the clock (tap asks Frizz). All of it is ignored in guest mode. Tests: `NudgeTest`; demo states `today`, `today_full`.
* **Guest mode**: Settings toggle and `set_guest_mode` tool (off by voice is refused), `X-Frizz-Guest: 1` on every hub request, indicator in the status row, turning it on clears card/panels/transcript and discards the prefetched session.
* **Music while talking**: Settings > Audio "When I'm talking to Frizz" (Lower music / Pause music / Do nothing), see `audio/DuckPolicy.kt`, `audio/DuckController.kt` (documented above in the UI notes).
* **Look**: flat quiet cards, one teal-green accent, one hue per orb state, no purple/violet/indigo/magenta/pink anywhere (`ColourPolicyTest`). Night mode was removed; clock drift and `set_brightness` stay.
* **Songs and videos take the room**: once a requested song or video starts, the mic is no longer sent, the volume is restored at once, the reply is shown but not spoken (unless something else was asked too), and the conversation closes after about 1.5 s (`VideoMicPolicy`, `MusicTools.startsMusic`).
* **Tests**: `./gradlew assembleDebug testDebugUnitTest` (via `tools/heavy.sh`). Unit tests for the new screen: `AdaptiveScreenTest` (parsing, layout, lifetime, sheet, close order), `HomeLookTest` (set_home), `MediaRuleTest`, `ColourPolicyTest` (no purple/pink in any mood or accent, text contrast in both themes). Instrumented: `WakeWordInstrumentedTest` (`connectedDebugAndroidTest -PwithX86`).
* Debug demo states for screenshots (`DemoReceiver`): `ans_weather|compare|recipe|schedule` (idle) and `ans_*_talk` (while talking), `sheet_video`, `mood_<warm|cool|fresh|sunny|calm|alert>[_talk]`, `reader`, `panel_trip|week|recipe|habits`, `video`, `web`, `pinned`, `pinned_card`, `guest`; extras `mood`, `home "clock=large,position=right,..."` (runs the set_home logic), `reset_home`. `screenshots/before/` holds the earlier look, `screenshots/after/` the current one.

## Code map

```
app/src/main/java/dev/frizz/tablet/
  FrizzApp.kt
  data/Settings.kt              SharedPreferences settings (readable from boot receiver)
  data/HomeLook.kt              set_home logic (pure) and the home look value
  service/AnswerLogic.kt        answer elements: lifetime, sheet, close order (pure)
  service/MediaRule.kt          "songs and videos take the room" decision (pure)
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
  ui/MainActivity.kt, AmbientScreen.kt (home/conversation/alert layouts), Orb.kt, Aurora.kt, Clock.kt, Cards.kt, Glyphs.kt,
     SettingsScreen.kt, Theme.kt (dark/light palettes, Manrope), Permissions.kt
app/src/test/...                JSON parsing/building, tool routing, fuzzy app match, wake word manifests/detector
app/src/main/cpp/               microfrontend C sources + JNI (CMake, NDK 27)
app/src/debug, app/src/androidTest  wake word self-test receiver, instrumented test
```
