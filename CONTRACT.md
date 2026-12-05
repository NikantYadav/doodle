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

## GET /api/session
Response 200 JSON:
```json
{
  "token": "auth_tokens/....",              // ephemeral token (single use, ~30 min expiry, new-session window ~2 min)
  "ws_url": "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContentConstrained?access_token=<token>",
  "setup": { ... },                          // the exact BidiGenerateContentSetup body; tablet sends {"setup": setup} as first WS message
  "tool_targets": { "play_music": "hub", "set_timer": "device", ... }
}
```
`setup` contains: `model`, `generationConfig` (responseModalities ["AUDIO"], speechConfig voice),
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

## GET /api/health → `{"ok":true,"plugins":[...]}`
