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
Body: `{"args": {...}}` → 200 `{"result": {...}, "ui": {optional card}}` or `{"error": "..."}`.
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
Device result shape: `{"ok":true, ...}` / `{"ok":false,"error":"..."}`.

## GET /api/events?since=<epoch_ms>
Tablet polls every 30 s. Returns `{"events":[{"id","type":"reminder","text","at"}], "now": epoch_ms}`
for due reminders. Tablet speaks/rings them.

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
