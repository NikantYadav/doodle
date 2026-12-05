# Frizz hub

FastAPI service that sits between the Frizz tablet app and Gemini. It

* mints **ephemeral Gemini Live tokens** and returns the full Live `setup` (`GET /api/session`);
* executes **hub tools** for the model (`POST /api/tools/{name}`): Spotify, memory, reminders, web search, weather, time;
* serves due **reminders** to the tablet (`GET /api/events`).

The interface with the tablet is defined in `../CONTRACT.md`. All requests need header `X-Frizz-Key: <FRIZZ_DEVICE_KEY>`
(only the Spotify browser routes also accept `?key=`). With `FRIZZ_DEVICE_KEY` unset every route fails closed (503).

## Layout

```
api/index.py        Vercel entrypoint (exposes `app`)
app.py              routes: /api/health /api/session /api/tools/{name} /api/events (+ plugin routers)
registry.py         BasePlugin + auto-discovery of plugins/*
session.py          system prompt + Live `setup` builder (JSON Schema -> Gemini schema)
gemini.py           ephemeral token minting, text/JSON generation, Google Search grounding
device_tools.py     declarations of tablet-side tools (target "device")
store.py            KV: Upstash Redis REST, else .data/store.json (or /tmp on Vercel)
plugins/            spotify  memory  reminders  search  weather  info  _template
scripts/live_test.py  talk to Gemini Live from your PC, tools routed to the hub
tests/              pytest suite (external HTTP mocked)
```

## Run locally

```bash
cd hub
python3 -m venv .venv && source .venv/bin/activate
pip install -r requirements-dev.txt
cp .env.example .env        # fill FRIZZ_DEVICE_KEY and GEMINI_API_KEY at least
uvicorn api.index:app --reload --port 8000
curl -H "X-Frizz-Key: $FRIZZ_DEVICE_KEY" localhost:8000/api/health
pytest -q                   # tests
```

Try the whole voice loop without the tablet (use headphones, or add `--half-duplex`):

```bash
python scripts/live_test.py --hub http://localhost:8000      # reads FRIZZ_DEVICE_KEY from .env
```

It calls `/api/session`, connects to Gemini Live with the ephemeral token, streams your mic (16 kHz PCM16), plays the
reply (24 kHz), sends hub tool calls to `/api/tools/...` and stubs device tools (timer, volume, ...).
Needs PortAudio for `sounddevice` (`sudo pacman -S portaudio` / `apt install libportaudio2`).

## Deploy on Vercel

1. `npm i -g vercel` then `vercel login`.
2. From `hub/`: `vercel link` (new project, framework "Other"). The included `vercel.json` rewrites `/api/*` to `api/index.py`
   and bundles `plugins/`.
3. **Storage**: Vercel dashboard -> Storage / Marketplace -> add **Upstash Redis** and connect it to the project. It injects
   `KV_REST_API_URL` and `KV_REST_API_TOKEN` automatically. (Without it the hub falls back to `/tmp`, which is wiped on
   cold starts: you would lose the Spotify login, reminders and memory. `/api/health` shows `"store": "ephemeral-tmp"` in that case.)
4. **Env vars** (Project Settings -> Environment Variables, or `vercel env add NAME production`): `FRIZZ_DEVICE_KEY`,
   `GEMINI_API_KEY`, `FRIZZ_TZ`, `HOME_LOCATION` (or `HOME_LAT`/`HOME_LON`), and the Spotify ones below. See `.env.example`.
5. `vercel --prod`. Check: `curl -H "X-Frizz-Key: ..." https://<domain>/api/health`.
6. Put `https://<domain>` and the same key into the tablet app.

### Connect Spotify

1. https://developer.spotify.com/dashboard -> create an app. Redirect URI: `https://<domain>/api/spotify/callback`
   (must match exactly; or set `SPOTIFY_REDIRECT_URI`). Add your Spotify account under *User management*.
2. Set `SPOTIFY_CLIENT_ID`, `SPOTIFY_CLIENT_SECRET`, `SPOTIFY_DEVICE_NAME` (a part of the tablet's Spotify Connect name), redeploy.
3. Visit `https://<domain>/api/spotify/login?key=<FRIZZ_DEVICE_KEY>` once in a browser and approve. The refresh token is kept in the store and refreshed automatically.
   Locally use `http://127.0.0.1:8000/api/spotify/callback` as the redirect URI (Spotify requires loopback IPs, not `localhost`)
   and open the login URL via `http://127.0.0.1:8000`.
4. Open the Spotify app on the tablet once so it appears as a Connect device.

Spotify notes (as of the Feb 2026 API changes): development-mode apps need the **app owner to have Premium** and allow at most
5 allow-listed users; `/recommendations` is unavailable so `recommend` builds a taste profile (top artists/tracks, liked
songs, recent plays, optional playlist), asks the Gemini text model for songs, resolves them with `/search` (max 10 results),
and then queues / plays / saves a playlist. Library calls use `/me/library`, playlist calls use `/playlists/{id}/items`.

## Gemini notes

* Models (env): `GEMINI_LIVE_MODEL` (default `gemini-4-live`), `GEMINI_TEXT_MODEL` (default `gemini-4-hydrogen`).
* `/api/session` mints a single-use token (30 min expiry, 2 min to start the session) via `client.auth_tokens.create`.
  The token is **locked to the model and AUDIO output**; the rest of the setup (system prompt, tools, voice) is supplied by the client
  as in CONTRACT.md. If a locked token is rejected the hub retries unlocked; `FRIZZ_LOCK_TOKEN=0` or `?lock=false` forces unlocked.
  The response includes `token_info: {api_version, locked}` for debugging.
* API version: current docs say ephemeral tokens work on **v1beta** (default, `GEMINI_API_VERSION`); the hub retries `v1alpha`
  automatically. `ws_url` uses whichever version succeeded, so the tablet should always use the returned `ws_url`.
* `gemini-4-live` runs function calls NON_BLOCKING by default; the hub marks every declaration `behavior: BLOCKING` so the model waits
  for the tablet's tool response (`FRIZZ_TOOL_BEHAVIOR` to change/omit).
* `web_search` is a hub tool (separate grounded `generate_content` call), so Live never needs native Search + functions together.

## Adding a plugin

1. Copy the template: `cp -r plugins/_template plugins/mything` and edit `plugins/mything/__init__.py`.
2. Set a unique `name`, list `required_env` (the plugin is auto-disabled and shown in `/api/health` if any is unset),
   declare `tools` (plain JSON Schema parameters), implement `async def call(name, args, ctx)`.
3. Restart. Tools are discovered, added to the Live `setup`, routed by `/api/tools/{name}`, and the tablet learns about them via `tool_targets`.

```python
from registry import BasePlugin

class Plugin(BasePlugin):
    name = "mything"
    required_env = ["MYTHING_API_KEY"]
    tools = [{"name": "do_thing", "description": "...",
              "parameters": {"type": "object", "properties": {"x": {"type": "string"}}, "required": ["x"]}}]

    async def call(self, name, args, ctx):
        return {"result": {"done": True},                                   # always an object
                "ui": {"type": "text", "title": "Done", "subtitle": "..."}} # optional tablet card
        # or {"error": "message the model can relay"}  (raised exceptions become errors too)

    async def system_prompt_snippet(self, ctx):  # optional
        return "You can do the thing with do_thing."
```

`ctx.store` (async `get/set(ttl=)/delete`), `ctx.env()`, `ctx.now()`; an optional `router = APIRouter()` is mounted at `/api/<name>/`
(you must do your own auth there, e.g. `Depends(auth.require_key_header_or_query)`). Folders starting with `_` are ignored.
Device tools (executed on the tablet) are declared in `device_tools.py`.

## Tools

| plugin | tools |
|---|---|
| spotify | play, pause, resume, next, previous, set_spotify_volume, whats_playing, like_current_song, unlike_current_song, list_my_playlists, play_my_playlist, add_current_to_playlist, recommend |
| memory | remember, forget, recall (facts also injected into the system prompt) |
| reminders | add_reminder, list_reminders, delete_reminder (served at `/api/events`) |
| search | web_search (needs `GEMINI_API_KEY`) |
| weather | get_weather (Open-Meteo, no key) |
| info | get_time |
| device (tablet) | set_timer, cancel_timer, set_volume, set_brightness, open_app, stop_listening, get_device_status |
