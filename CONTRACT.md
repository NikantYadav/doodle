# Frizz — Hub ⇄ Tablet contract

## Architecture (why it looks like this)
Vercel functions are short-lived HTTP; they cannot hold the Gemini Live WebSocket.
So: **tablet ⇄ Gemini Live directly** (WebSocket, ephemeral token), and
**tablet ⇄ hub over plain HTTPS** for session config + tool execution.

```
Tablet ──GET /api/session──▶ Hub   (hub mints ephemeral Gemini token, returns setup msg)
Tablet ══WSS══ Gemini Live          (audio in/out, toolCall messages)
Tablet ──POST /api/tools/{name}──▶ Hub  (for tools with target "hub")
Tablet executes tools with target "device" locally.
```

## Auth
Every request from the tablet carries header `X-Frizz-Key: <FRIZZ_DEVICE_KEY>`.
Hub rejects with 401 otherwise (except OAuth browser routes, which use `?key=` query).

## GET /api/session[?exclude=<key_id>][&lock=false]
`exclude` (optional): `key_id` of a Gemini key that just failed on the tablet. The hub prefers any other key
(soft preference: if the excluded key is the only usable one it is still used).
Response 200 JSON:
```json
{
  "key_id": "1a2b3c4d",                     // which pooled Gemini key minted the token (first 8 hex of sha256(key)); null if the hub has no key ids. Optional for old clients.
  "model": "gemini-4-live",                 // the Live model chosen for this session (= setup.model without the "models/" prefix = the token's locked model). Optional for old clients.
  "token": "auth_tokens/....",              // ephemeral token (single use, ~30 min expiry, new-session window ~2 min)
  "ws_url": "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContentConstrained?access_token=<token>",
  "setup": { ... },                          // the exact BidiGenerateContentSetup body; tablet sends {"setup": setup} as first WS message
  "tool_targets": { "play_music": "hub", "set_timer": "device", ... }
}
```
Errors: `502 {"error"}` (Gemini failed), `503 {"error":"All Gemini keys are rate limited; next available in N s","retry_after":N}` (header `Retry-After: N`) when every key is cooling down / at its limit.

`setup` contains: `model` (`models/<chosen live model>`; the hub falls back along `GEMINI_LIVE_MODELS`, so it may differ between sessions; the tablet uses it verbatim), `generationConfig` (responseModalities ["AUDIO"], speechConfig voice),
`systemInstruction` (persona + current date/time in user TZ + memory facts),
`tools: [{functionDeclarations:[...]}]` = hub plugin tools + device tools (hub owns the device tool declarations list too, so new device tools only need an app update for execution), `realtimeInputConfig` default VAD,
`inputAudioTranscription: {}`, `outputAudioTranscription: {}`.

Audio: input PCM16 mono 16 kHz, sent as
`{"realtimeInput":{"audio":{"data":"<base64>","mimeType":"audio/pcm;rate=16000"}}}`.
Output: `serverContent.modelTurn.parts[].inlineData` PCM16 mono 24 kHz.
`serverContent.interrupted` → flush playback. `serverContent.turnComplete`.
Tool call: `{"toolCall":{"functionCalls":[{"id","name","args"}]}}` → reply
`{"toolResponse":{"functionResponses":[{"id","name","response":{...}}]}}`.

## POST /api/tools/{name}
Body: `{"args": {...}}` → 200 `{"result": {...}, "ui": {optional card}}` or `{"error": "...", "code"?: "..."}`.
`code` is set when the tablet can act on the error. `spotify_no_device`: no Spotify player is visible; for a request that
starts music the tablet opens Spotify, returns to Frizz and repeats the call (needs "Display over other apps").
`ui` card (optional, shown on tablet ambient screen):
`{"type":"now_playing"|"list"|"text","title":"...","subtitle":"...","image":"url","items":["..."]}`

## Device tools (executed on the tablet)
- `set_timer(seconds:int, label?:string)`
- `cancel_timer()`
- `set_volume(level:int 0-100)`
- `set_brightness(level:int 0-100)`
- `open_app(name:string)`
- `stop_listening()` — end the conversation session
- `get_device_status()` — battery %, charging, wifi
- `identify_song()` — name the music that can be heard, see "Song recognition"
Device result shape: `{"ok":true, ...}` / `{"ok":false,"error":"..."}`.

## Song recognition: POST /api/recognize
Body: raw PCM16 little-endian mono 16 kHz, 3 to 15 s (`application/octet-stream`; outside that: `400`). Replies like a tool
call: `{"result":{"found":true,"title","artist","album"},"ui":{"type":"song","title","subtitle","image"}}`,
`{"result":{"found":false}}` or `{"error"}`. The hub computes a fingerprint and asks Shazam (unofficial `shazamio`); the
audio is not stored. `/api/health` has `recognize: {ok, why, at}` for the last attempt.

Tablet `identify_song`: if a song on the tablet is playing (or was when the conversation began), answer from its media
session. Otherwise record for the time set in Settings > Music (5, 8 or 12 s) with the voice stream off and without echo or
noise processing, then post it. `ui.type "song"` is a card of its own, not the now-playing card.

## GET /api/events?since=<epoch_ms>
Tablet polls every 30 s. Returns `{"events":[{"id","type":"reminder","text","at"}], "now": epoch_ms}`
for due reminders. Tablet speaks/rings them.

### LifeOS: unasked reminders and "today" (opt-in by the tablet)
The tablet owns the settings (Settings > LifeOS) and sends them with every poll:
`&nudges=0|1&today=0|1&blocks=all|key|off&headsup=0|1&morning=HH:MM|off&checkins=HH:MM,...|off&quiet=HH:MM-HH:MM|off`
Without `nudges=1` or `today=1` the hub does not read LifeOS and adds nothing, so an older APK is unaffected. A missing or
unreadable value means the default (`all`, `1`, `08:35`, `14:00,20:30`, `00:45-08:15`). `quiet` holds back block starts and
heads-ups only, never the brief or check-ins. With `X-Frizz-Guest` nothing is added.

- `nudges=1`: events `{"id":"lifeos:...","type":"lifeos","text","at"}` (block starts, travel heads-ups, morning brief, "still left
  today"). They ignore `since`: an event stays listed from `at` until its grace period ends (blocks 10 min, brief and check-ins
  60 min), so the tablet MUST drop ids it has already handled.
- Response `"lifeos": {"status":"ok"|"off"|"error"}` ("off" = not set up on the hub). With `today=1` and status ok also
  `"date":"YYYY-MM-DD","blocks":[[epoch_ms,"title"]],"left":["..."],"tasks":N` (blocks of yesterday to tomorrow).

Tablet: one card and chime for all events of a poll; voice, chime only or silent as set (by default only a chime while music or
video plays); never a full-screen alert. Events wait while a conversation runs; they are dropped in guest mode, and those due
before guest mode was switched off are not read out afterwards. The home screen shows now / next / left, picking the block with
the tablet's own clock, and hides it in guest mode or when the data is more than 6 h old.

## Gemini key pool (multi-key rotation, per-model fallback)
The hub can hold several Gemini API keys (`GEMINI_API_KEYS`) and several models. Gemini free-tier quotas are per
(project, model), so the hub rotates over **(key, model) pairs**: for the preferred model it picks the least-utilised usable key;
only if no key can serve that model does it move to the next model in the ordered list (`GEMINI_TEXT_MODELS` for text calls,
`GEMINI_LIVE_MODELS` for `/api/session`). Weak models (Gemma, 2.x, other "lite") are never in the defaults; the lists are
user-editable. Keys are only ever referred to by `key_id` (first 8 hex chars of sha256(key)); raw keys are never returned, stored or logged.

### POST /api/keys/report
Tablet calls this when the Live WebSocket fails with a quota / rate-limit / invalid-key / model error, then retries with
`GET /api/session?exclude=<key_id>`.
Body: `{"key_id":"1a2b3c4d", "error":"<close reason or error text>", "code": 1011, "model":"gemini-4-live"}` (`code` and `model` optional;
`code` = WS close code or HTTP status). If `model` is absent (or not one of the configured models) the hub uses the model it last
minted for that `key_id` (remembered ~35 min); if that is unknown too, a quota/5xx cooldown applies to the whole key.
Response 200: `{"ok":true,"key_id":"...","kind":"rate_limit|daily_quota|invalid|server|model_unavailable|other","cooldown_s":60,"model":"..."}`
(`model` present only when known); `404 {"error":"unknown key_id"}`. The hub classifies the error and applies it:

| error | effect |
|---|---|
| 429 / RESOURCE_EXHAUSTED / quota / rate limit | that (key, model) cools for `retryDelay` from the error details if present, else 60 s |
| same, but a daily quota ("per day", `...PerDay...`) | that (key, model) only, until the next midnight in America/Los_Angeles (Google resets daily quotas then) |
| 401 / 403 / PERMISSION_DENIED / "API key not valid" | the WHOLE key (all models) for 6 h, flagged `invalid` |
| 404 / NOT_FOUND / "is not found" / "not supported" that names the model | that model is unavailable for 24 h for ALL keys (logged as a warning); keys are not blamed. A 404 that does not name the model changes nothing |
| 5xx | that (key, model) for 15 s |
| anything else | none |

### GET /api/keys
```json
{"keys":[{"id":"1a2b3c4d","enabled":true,"unavailable_reason":null,"available_in_s":0,
          "minute":{"used":2,"limit":10},"day":{"used":40,"limit":250},"sessions_today":{"used":3,"limit":100},
          "utilisation":0.16,"cooldown_remaining_s":0,"consecutive_errors":0,"last_used":1781000000.0,
          "last_error":null,"last_error_at":null,"invalid":false,
          "models":[{"model":"gemini-3.5-flash-lite","kind":"text","enabled":true,"unavailable_reason":null,"available_in_s":0,
                     "minute":{"used":2,"limit":12},"day":{"used":40,"limit":400},"sessions_today":{"used":0,"limit":100},
                     "utilisation":0.1,"cooldown_remaining_s":0,"consecutive_errors":0,"last_used":1781000000.0,
                     "last_error":null,"last_error_at":null}, ...]}],
 "models":[{"model":"gemini-3.5-flash-lite","kind":"text","available_keys":2,"unavailable_reason":null,"available_in_s":0,
            "unavailable_for_s":null,"limits":{"rpm":12,"rpd":400,"sessions_per_day":100},"active":true}, ...],
 "active_models":{"text":"gemini-3.5-flash-lite","live":"gemini-4-live"},
 "summary":{"total":3,"available":2,"in_cooldown":1,"invalid":0,"next_available_in_s":0},
 "limits":{"rpm":10,"rpd":250,"sessions_per_day":100},"day_timezone":"America/Los_Angeles","day":"2026-12-06"}
```
Key-level `minute`/`day`/`sessions_today` `used` are totals over all models (`limit` = the `GEMINI_KEY_LIMITS` default); per-model usage and
limits (`GEMINI_MODEL_LIMITS`) are in `keys[].models[]`. Key-level `enabled` = not invalid / not in a key-wide cooldown AND usable for the
preferred (first available) text and Live model; `models[].enabled` is the exact per-(key, model) answer. `unavailable_reason` is one of
`cooldown | invalid | minute_limit | day_limit | sessions_limit | model_unavailable` (per-model summary also `no_keys`). A limit of 0 means
unlimited. `models[].active` marks the model that would be picked right now for its kind; `active_models.*` is null when nothing is usable.

## GET /api/health → `{"ok":true,"plugins":[...],"gemini_key":true,"gemini_keys":{"total":3,"available":2,"in_cooldown":1,"invalid":0,"next_available_in_s":0},"live_model":"gemini-4-live","text_model":"gemini-3.5-flash-lite","active_live_model":"gemini-4-live","active_text_model":"gemini-3.8-flash","live_models":[...],"text_models":[...], ...}`
`live_model` / `text_model` are the preferred (first) models; `active_*` are the models that would be used right now (null if none is usable).

# v2 additions (prefetch, media, panels, LifeOS)

## Session prefetch
`GET /api/session` also returns `"new_session_expires_at": <epoch_ms>` (last moment the token can OPEN a session),
`"expires_at": <epoch_ms>`, and a `Server-Timing` header. The token is still single use.
- The tablet keeps ONE unused session in memory (never on disk). It refills after a session ends, and when the cached one is
  within 2 min of `new_session_expires_at`. No other polling; back off on errors (1, 5, 15 min). Never loop on 503.
- The system prompt contains exactly one line starting `Current local date and time: `. The tablet replaces that line with
  the device's current time when it connects, because a prefetched setup may be old.
- If a cached session fails to open, drop it and fetch a fresh one once, silently.
- The mic starts at the wake event. PCM is buffered (max 10 s, drop oldest) and flushed in order after `setupComplete`.

## UI cards: POST /api/tools/{name} may return these `ui` types as well
- `{"type":"video","video_id":"<11 chars>","title","subtitle","image"}`: open the full-screen YouTube player.
- `{"type":"article","title","subtitle","image","url":"https://...","text":"plain text paragraphs separated by \n\n"}`:
  open the native reader; `text` may be empty, then offer/open `url` in the web view.
- `{"type":"panel","panel":<Panel>}`: answer elements on the normal screen, see "Adaptive screen".
- `{"type":"mood","mood":"..."}`: only tint the screen, see "Adaptive screen".
Unknown types fall back to a text card.

## Panel (Frizz-generated UI): data only, fixed depth, rendered natively. No HTML, no scripts.
```json
{"id":"slug","title":"...","subtitle":"...","accent":"blue|teal|violet|amber|rose|green",
 "sections":[{"kind":"text|list|checklist|stats|table|progress|timeline|steps|image|bars|actions",
              "title":"...","text":"...","image":"https://...","columns":["..."],
              "items":[{"title":"...","detail":"...","value":"...","number":0,"max":0,"done":false,"cells":["..."],
                        "say":"text sent to Frizz as if the user said it, when tapped"}]}]}
```
Limits: 8 sections, 20 items each, strings 500 chars. Unknown kinds render as `list`. `number`/`max` drive progress and bars.
Hub tools: `show_panel(title, subtitle?, accent?, sections[])` (create or replace on screen), `manage_panels(action: list|open|pin|unpin|delete, name?)`.
`GET /api/panels` → `{"pinned":[Panel]}` for the home screen (tablet reads at start and after any manage_panels call).
Checklist ticks are sent with `POST /api/panels/{id}/check {"section":0,"item":1,"done":true}` → `{"ok":true}`.

## New device tools (declared by the hub, executed on the tablet)
- `open_url(url, title?)`: https only, in-app web view.
- `media_control(action: play|pause|stop|forward|back|fullscreen, seconds?)`: the on-screen VIDEO only (music stays with Spotify tools).
- `close_screen()`: close the video, article, web page or panel and go home.
- `set_guest_mode(on: bool)`: turning ON works by voice; turning OFF needs a tap in Settings, so return
  `{"ok":false,"error":"Turn guest mode off in Settings"}`.

## Hub media tools
- `youtube_play(query)` → `video` card.
- `find_articles(topic?, publication?, open_best=false)`: the user names a TOPIC or mood, not a title ("find a good article on X",
  "recommend me something to read"). Ranks real candidates for quality and fit. With `open_best` it returns the `article` card of
  the best readable one plus the runners-up in the result; otherwise a `list` card with a one-line reason for each.
  With no topic it recommends from remembered interests and reading history, and avoids repeats.
- `open_article(ref)`: url, or "2"/a title from the last results → `article` card.

## LifeOS: READ ONLY (user decision, replaces the earlier proposal design)
- The only LifeOS tool is `lifeos_read(section)`: today|week|tasks|habits|goals|health|money|family|appointments.
- The hub only ever calls `POST /api/login` and `GET /api/state` on LifeOS. No propose/apply tools, no proposal card, no gate.
  If asked to change LifeOS, Frizz says it can only read it and to use the LifeOS app.
- Guest mode: every request carries `X-Frizz-Guest: 1`. The hub then omits lifeos_read and memory tools/facts from the session,
  refuses those tools with `{"error":"Guest mode is on"}`, and returns no pinned panels or saved apps. Toggling it discards the
  prefetched session.

## Adaptive screen: Frizz's own frontend changes with the answer (user decision, replaces "Display")
No drawing tool, no HTML, no WebView for generated content, no generated apps. Frizz composes NATIVE elements; the normal talking/home
screen rearranges around them. `display` is removed from hub and tablet (an old `display` card falls back to a text card).

### Answer elements: hub tool `show_panel(title?, subtitle?, mood?, sections?)`
- Same tool name, `ui` type and Panel JSON as above, so old and new hub/APK work together. `accent` is no longer declared to the model but is
  still accepted and stored; without it the hub derives it from the mood (warm, sunny: amber; cool: blue; fresh: green; calm: teal; alert: rose).
- Panel gains optional `"mood":"neutral|warm|cool|fresh|sunny|calm|alert"` (unknown or missing = neutral).
- Section gains optional `"width":"half|full"` (missing = the tablet decides). Two consecutive halves sit side by side when there is room.
- New section kinds: `hero` (one large value: first item's value, title = caption, detail = small line, optional icon),
  `tiles` (a horizontal row of small tiles such as a forecast: each item title, value, detail, icon),
  `compare` (2 to 4 options side by side: each item title = option, value = headline, cells = its points, `columns` = label of each point).
- Item gains optional `"icon":"sun|cloud|rain|snow|storm|fog|wind|moon"`; anything else is dropped.
- Mood only: `sections` empty or missing with a non-neutral `mood` -> `{"result":{"mood":"..."},"ui":{"type":"mood","mood":"..."}}`; nothing stored.
- The model uses it for nearly every answer with information (one fact: a hero); small talk and news get a mood only. Not for timers,
  device controls, goodbyes or music/video requests. It chooses the kinds that fit the question, keeps it short, and speaks only a brief summary.

### Tablet behaviour
- A `panel` card becomes `UiState.answer` (with its mood), NOT a full-screen screen. While talking: the orb and transcript shrink and move aside
  and the elements take the main area (landscape: orb column at the side; portrait: orb on top). Elements enter one after another; a panel with
  the same id updates in place.
- It outlives the conversation: on the idle home screen the clock shrinks and the elements stay. Removed by the NEXT answered request that
  does not show or keep a panel (checklists and steps too; saved panels can be reopened), except requests that only call set_timer,
  cancel_timer, set_volume, set_brightness, set_home, get_device_status, stop_listening, close_screen or manage_panels. A tool's own preview
  card leaves with it, and is dropped as soon as a panel arrives. Also removed by its close button, `close_screen`, a
  new panel, guest toggle, or timeout: 5 min after the conversation ended or the last touch; 45 min if it has a checklist or steps.
- Expand opens the full-screen panel view (also used by pinned panels). Ticks and `say` taps work everywhere.
- If a video, article, web page or panel view is open, it stays open and the answer shows as a sheet over it until closed or the conversation ends.
  `close_screen` closes that sheet first, then the screen, then the answer.
- Lyrics never cover an answer. Timers, reminders and the song card stay reachable.
- `show_panel(keep: true)` without sections -> `{"ui":{"type":"keep","mood"?}}`: a follow-up, the elements stay.
- A new panel while the full-screen panel view is open closes that view instead of showing as a sheet over it.
- Results of get_weather, web_search and lifeos_read carry `"screen"`, a note telling the model to call show_panel.
- Mood recolours the WHOLE app smoothly (background, cards, controls, lines, accent, orb, aurora; every screen), in both themes, then returns to the user's theme colour when the answer goes
  (mood only: 2 min after the conversation). Album tint applies only when there is no mood. Error colours always win. Text contrast is never reduced.
- `show_panel` and `set_home` never count as "something else was asked" for the rule that songs and videos take the room.

### Home look: device tool `set_home(clock?, position?, weather?, greeting?, date?, pinned?, accent?, theme?, reset?)`
- `clock`: small|normal|large|hidden|smaller|larger. `position`: left|center|right (the clock; landscape moves the orb column to the other side).
  `weather|greeting|date|pinned`: bool (false hides). `accent`: default|teal|green|blue|amber|red. `theme`: dark|light|system. `reset`: true restores
  all defaults first (theme included). `accent` is the theme colour of the whole app (background, cards, controls, lines, accent, orb,
  aurora), not only of marks. Main text, error, warning and ok colours never change; dim text gets stronger.
- Stored on the tablet, kept across restarts; applies at once. Only named fields change. Returns `{"ok":true,"look":{...all current values}}`, or
  `{"ok":false,"error":"..."}` if nothing valid was given. No purple or pink: an unknown accent is an error listing the choices.
- The orb can not be hidden (it is the tap-to-talk button). Settings > Display has "Reset home look".

## Lyrics (tablet only; the hub just declares the tool)
- Device tool `show_lyrics(on: bool)` → `{"ok":true,"synced":bool}` or `{"ok":false,"error":"No lyrics found for this song"}`.
- Track, position and play state come from Android media sessions (notification access), not from polling the Spotify API.
- Lyrics come from `https://lrclib.net/api/get` (track_name, artist_name, album_name, duration in seconds), then `/api/search`.
  No key. Generic User-Agent, no user data. Lyric text is display-only: never sent to Gemini or the hub, never in tool results.
