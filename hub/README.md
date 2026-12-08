# Frizz hub

FastAPI service that sits between the Frizz tablet app and Gemini. It

* mints **ephemeral Gemini Live tokens** and returns the full Live `setup` (`GET /api/session`);
* executes **hub tools** for the model (`POST /api/tools/{name}`): Spotify, memory, reminders, web search, weather, time,
  YouTube, articles, on-screen panels, a free-form `display` screen and a read-only LifeOS view;
* serves due **reminders** to the tablet (`GET /api/events`), plus panels (`/api/panels`).

The interface with the tablet is defined in `../CONTRACT.md`. All requests need header `X-Frizz-Key: <FRIZZ_DEVICE_KEY>`
(only the Spotify browser routes also accept `?key=`). With `FRIZZ_DEVICE_KEY` unset every route fails closed (503).

## Layout

```
api/index.py        Vercel entrypoint (exposes `app`)
app.py              routes: /api/health /api/session /api/keys /api/keys/report /api/tools/{name} /api/events (+ plugin routers)
safefetch.py        SSRF-safe https fetcher (every redirect hop re-resolved, size/time caps) used by articles
registry.py         BasePlugin + auto-discovery of plugins/*
keypool.py          Gemini key pool: usage ledger, selection, cooldowns, failover (GEMINI_API_KEYS)
session.py          system prompt + Live `setup` builder (JSON Schema -> Gemini schema)
gemini.py           ephemeral token minting, text/JSON generation, opt-in Google Search grounding
tavily.py           Tavily web search client (cache, monthly credit counter, spoken errors)
device_tools.py     declarations of tablet-side tools (target "device")
store.py            KV: Upstash Redis REST, else .data/store.json (or /tmp on Vercel)
plugins/            spotify  memory  reminders  search  weather  info  youtube  articles  panels  display  lifeos  _template
scripts/live_test.py  talk to Gemini Live from your PC, tools routed to the hub
scripts/profile_session.py  offline /api/session profile (fake Upstash + Gemini, counts round trips, no real calls)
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
   `GEMINI_API_KEY` (and optionally `GEMINI_API_KEYS`, `GEMINI_KEY_LIMITS`), `FRIZZ_TZ`, `HOME_LOCATION` (or `HOME_LAT`/`HOME_LON`), and the Spotify ones below. See `.env.example`.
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

* Models (env): ordered fallback lists `GEMINI_TEXT_MODELS` and `GEMINI_LIVE_MODELS` (see "Model fallback" below). The legacy
  single `GEMINI_LIVE_MODEL` / `GEMINI_TEXT_MODEL` still work (they become the first entry).
* `/api/session` mints a single-use token (30 min expiry, 2 min to start the session) via `client.auth_tokens.create`.
  The token is **locked to the model and AUDIO output**; the rest of the setup (system prompt, tools, voice) is supplied by the client
  as in CONTRACT.md. If a locked token is rejected the hub retries unlocked; `FRIZZ_LOCK_TOKEN=0` or `?lock=false` forces unlocked.
  The response includes `token_info: {api_version, locked}` for debugging.
* API version: current docs say ephemeral tokens work on **v1beta** (default, `GEMINI_API_VERSION`); the hub retries `v1alpha`
  automatically. `ws_url` uses whichever version succeeded, so the tablet should always use the returned `ws_url`.
* `gemini-4-live` runs function calls NON_BLOCKING by default; the hub marks every declaration `behavior: BLOCKING` so the model waits
  for the tablet's tool response (`FRIZZ_TOOL_BEHAVIOR` to change/omit).
* `web_search` is a hub tool (one Tavily search, no extra Gemini call). Never put `googleSearch` in the Live setup: Google Search has no free quota and Live then closes with 1011.

## Multiple Gemini keys (rotation + failover)

Set `GEMINI_API_KEYS=keyA,keyB,keyC` (the old single `GEMINI_API_KEY` still works and is merged in; duplicates are ignored).
Every Gemini call (the ephemeral Live token for `/api/session`, `web_search`, Spotify `recommend`) goes through `keypool`:

* **Selection**: see "Model fallback" below. Within one model, keys that are cooling down, flagged invalid, or at/over their
  limit are skipped; of the rest the hub picks the lowest utilisation (max of minute% and day%, plus sessions% when minting a
  Live token), ties go to the least recently used key.
* **Limits**: `GEMINI_KEY_LIMITS=rpm=10,rpd=500,sessions_per_day=200` is the default budget per key (`0` = unlimited; built-in
  `rpm=10,rpd=250,sessions_per_day=100`), used for every model without its own entry in `GEMINI_MODEL_LIMITS`. They are the hub's
  own conservative budget, not Google's: check the AI Studio rate limit page for your real numbers. Daily counters use the
  **America/Los_Angeles** day because Google resets daily quotas at midnight Pacific time.
* **Errors** (scoped to the (key, model) pair that failed): 429 / `RESOURCE_EXHAUSTED` -> cooldown of the error's `retryDelay`
  (else 60 s), or until next Pacific midnight for daily quotas; 5xx -> 15 s. 401/403/"API key not valid" cools the **whole key**
  (all models) for 6 h and shows `invalid` in `/api/keys`. 404 / `NOT_FOUND` / "is not found" / "not supported for generateContent"
  marks the **model** unavailable for 24 h for all keys (a warning is logged; keys are not blamed). A failed call is retried
  automatically on the next key, then the next model. When nothing is usable `/api/session` answers
  `503 All Gemini keys are rate limited; next available in N s`.
* **Tablet failures**: the Live WebSocket goes straight from the tablet to Google, so the hub cannot see its errors. The
  tablet calls `POST /api/keys/report` and retries with `GET /api/session?exclude=<key_id>` (see `../CONTRACT.md`). The report
  may carry `model`; if it does not, the hub uses the model it last minted for that `key_id` (remembered ~35 min).
* **Ledger**: counters (`INCR` + `EXPIRE`) and key state live in the store, so all serverless instances share them
  (use Upstash on Vercel; the `/tmp` fallback is per instance). Check it with `GET /api/keys` or `/api/health`.
* **Secrecy**: keys are identified only by `key_id` = first 8 hex chars of sha256(key); raw keys are never stored, logged
  or returned (and are scrubbed from error messages).
* **Important**: Gemini rate limits are per Google Cloud *project*, not per key. Keys created in the same project share one
  quota and rotating them achieves nothing. Create each key in its own project (see `../SETUP.md`), and make sure your
  usage complies with Google's Gemini API terms.

## Model fallback

Gemini free-tier quotas are per (project, **model**), so the pool rotates over (key, model) pairs. Order of preference:
**quality first, then keys, then models**: the hub takes the first model in the list and uses its least-utilised usable key; only
when no key can serve that model does it move to the next one. Applies to text calls (`generate_text`, `web_search`, Spotify
`recommend`) and to Live session minting (the minted token is locked to the chosen model and `setup.model` matches it;
`/api/session` also returns `model`).

| Env | Default |
|---|---|
| `GEMINI_TEXT_MODELS` | `gemini-3.5-flash-lite,gemini-3.8-flash,gemini-4-hydrogen,gemini-3.6-flash,gemini-3-flash-preview` |
| `GEMINI_LIVE_MODELS` | `gemini-4-live,gemini-3.8-live,gemini-3.1-flash-live-preview` |
| `GEMINI_MODEL_LIMITS` | `gemini-3.5-flash-lite:rpm=12,rpd=400;gemini-3.8-flash:rpm=4,rpd=16;gemini-4-hydrogen:rpm=4,rpd=16;gemini-3.6-flash:rpm=4,rpd=16;gemini-3-flash-preview:rpm=4,rpd=16` (+ Live models unlimited) |

* The lists are yours to edit; the defaults deliberately exclude Gemma, 2.x and every "lite" model except 3.5 Flash Lite.
* Back-compat: `GEMINI_TEXT_MODEL` / `GEMINI_LIVE_MODEL` (singular) still work: when the list var is unset the single model
  becomes the first entry, followed by the defaults (minus duplicates).
* The default limits are about 80% of the free-tier dashboard (3.5 Flash Lite 15 RPM / 500 RPD; the other text models 5 RPM /
  20 RPD; Live models have no request caps). `GEMINI_MODEL_LIMITS` entries override the built-ins field by field.
* IDs were checked against `GET /v1beta/models` (Dec 2026). The API has no `gemini-3-flash` or `gemini-3-flash-live`: the
  "3 Flash" text model is `gemini-3-flash-preview` and the 3.x Flash Live model is `gemini-3.1-flash-live-preview`. To check
  yours: `curl -H "x-goog-api-key: $KEY" "https://generativelanguage.googleapis.com/v1beta/models?pageSize=1000"` and look at
  `supportedGenerationMethods` (`generateContent` for text, `bidiGenerateContent` for Live).
* `GET /api/keys` shows each key's usage / limits / cooldown per model, plus `models: [{model, available_keys,
  unavailable_reason, active}]`; `/api/health` reports `active_text_model` / `active_live_model` (what would be picked now).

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
| search | web_search (needs `TAVILY_API_KEY`; Google grounding only with `FRIZZ_GOOGLE_SEARCH=1` on a paid key) |
| weather | get_weather (Open-Meteo, no key) |
| info | get_time |
| youtube | youtube_play (YouTube Data API v3, needs `YOUTUBE_API_KEY`; embeddable videos only) |
| articles | find_articles, open_article (needs `SUBSTACK_FEEDS` and/or `TAVILY_API_KEY`) |
| panels | show_panel, manage_panels; `GET /api/panels`, `POST /api/panels/{id}/check` |
| display | display(title, html): free-form screen, sanitised and wrapped by the hub (no route, nothing stored) |
| lifeos | lifeos_read (READ ONLY; needs `LIFEOS_URL`, `LIFEOS_EMAIL`, `LIFEOS_PASSWORD`) |
| device (tablet) | set_timer, cancel_timer, set_volume, set_brightness, open_app, stop_listening, get_device_status, open_url, media_control, close_screen, set_guest_mode |

Tool declarations are sent with every session start, so they are kept short: `tests/test_tool_budget.py` fails if the
Live `setup` with everything enabled grows beyond 12 KB (currently about 12.0 KB with 42 tools; it was 9.6 KB with 29).

### Guest mode

The tablet sends `X-Frizz-Guest: 1` while guest mode is on. The hub then hides and refuses private tools
(`memory`, `lifeos`, `manage_panels`, and anything a plugin marks via `guest_blocked`) and adds a note to the
system prompt. `display` stays available to guests (nothing is stored).

### LifeOS (read only)

`lifeos_read(section)` with `today|week|tasks|habits|goals|health|money|family|appointments`. The hub only ever sends
`POST /api/login` and `GET /api/state` to your LifeOS server (a test asserts nothing else can be sent). The login cookie is
cached in the store, re-login happens once on a 401, and `locked`/`error` replies back off for hours. People, approaches
and sexual-health entries are filtered out of every summary. The tool is blocked in guest mode.

### Articles

`find_articles(topic?, publication?, open_best?)` and `open_article(ref)`. Candidates come only from the feeds in
`SUBSTACK_FEEDS` and from Tavily search results (Substack first via `include_domains`, the open web in a second search only if needed); every candidate is fetched and checked before being offered,
freely readable posts are preferred, and a small reading history avoids repeats. At most one text-model call per request.
All fetching goes through `safefetch.py` (https only, every hop resolved and checked against private/loopback/link-local
ranges, size and time caps). Article text is untrusted and the tool result says so. Paywalls are never bypassed: a truncated
article is reported as truncated together with its URL.

### Web search (Tavily)

`web_search` does ONE basic Tavily search (`Authorization: Bearer`, `search_depth=basic`, `include_answer=basic`, at most 5 results). Questions
about recent events (news, today, scores, results ...) use `topic=news` with `time_range` day or week. The tool returns Tavily's short answer plus
3 to 5 trimmed snippets (title, site, date, text) marked as untrusted web content, about 3 KB in total, straight to the Live model. Results are
cached 10 minutes; a monthly credit counter in the store refuses further searches above `TAVILY_MONTHLY_CAP` (default 950 of the free 1,000) and
errors are spoken plainly (missing key, key rejected, allowance used up, rate limit, timeout). Without `TAVILY_API_KEY` the tool is not offered,
the system prompt does not mention it, and `GET /api/health` shows `search.missing` and the plugin's `missing_env`.

Google Search grounding is opt-in (`FRIZZ_GOOGLE_SEARCH=1`, paid Gemini keys only). Grounded calls run outside the key pool (one key, one model,
no failover, nothing written to the ledger), so a grounding 429 can no longer put keys and models on cooldown for ordinary text calls.

### YouTube quota

`search.list` has its own 100 calls/day bucket, so results are cached and the hub counts its own searches
(`YOUTUBE_SEARCH_DAILY`, default 90). On `quotaExceeded` YouTube is switched off until Pacific midnight.
`videos.list` (embeddable + syndicated check) costs 1 unit from the 10,000/day pool. No scraping.

### Display (free-form screen)

`display(title, html)`: the Live model writes a compact body fragment (HTML, inline SVG, `<style>`, CSS animation; under 4 KB is typical, hard
limit 40 KB) and the hub answers `{"result":{"shown":title},"ui":{"type":"display","title","html":"<!DOCTYPE html>..."}}`. There is no build job,
no second model call, no saved state and no JavaScript.

* `plugins/display/sanitize.py` rebuilds the fragment from a parse tree (html.parser, stdlib): allowlisted elements and attributes only, SVG with its
  own allowlist (no `foreignObject`, `image`, `filter`, `script`; `use` and animation only toward `#fragments`, animations may only target plain
  presentation attributes), images only as small `data:image/...;base64` URIs, a CSS parser for `<style>` and `style=""` (no `url()` except
  `url(#id)`, no `@import`, `@font-face`, escapes, `expression`, `behavior`), size, depth, element and rule limits. Dangerous elements disappear with
  their content, harmless unknown wrappers (links, forms, buttons) are unwrapped. The output is escaped by us, never by regex stripping.
* `plugins/display/style.py` is the house stylesheet and the page wrapper: `<html data-theme="auto">` (the tablet swaps in `light` or `dark`), a CSP
  meta tag, large type that scales with the screen (`vmin`), neutrals plus one blue accent, no gradients, shadows or glow. Helper classes the model
  can use (also listed in the system prompt): `big`, `label`, `stat`, `cols`/`cols-2`/`cols-3`, `card`, `row`, `center`, `fig`, `tag`, `bar`, `steps`,
  `muted accent good warn bad`, SVG fills/strokes (`fill-*`, `stroke-*`, `f1`-`f6`, `s1`-`s6`, `t-mid`), animations (`spin pulse bob`), and CSS
  variables `--fg --bg --muted --line --card --accent --c1..--c6`. Changing the stylesheet changes every screen without a new APK.
* An empty fragment, or one that is empty after cleaning, returns an error so the model can retry; over 40 KB returns an error too.

## Session latency and prefetch

`GET /api/session` reports a `Server-Timing` header (`ledger`, `mint`, `setup`, `bookkeeping`, `total`), so the tablet can
log where time goes. What changed: one shared keep-alive HTTP client per event loop (was a new TLS handshake per call),
Upstash writes pipelined into one `/pipeline` round trip, the setup is built concurrently with the token mint, the token is
minted by plain REST (no `google-genai` import on this path; `GEMINI_MINT_VIA=sdk` switches back), and the setup uses the
model that was actually minted, also when the first choice fell back. Offline profile with `.venv/bin/python
scripts/profile_session.py`: Upstash round trips per call 9 to 4, about 1050 ms to 480 ms of hub overhead (excluding the
Google mint itself).

Prefetch: the response contains `new_session_expires_at` (latest time a NEW session may be opened with this token) and
`expires_at` (when an open session is cut off), both in epoch milliseconds. Defaults are 240 min and 30 min, so the tablet
can fetch a token ahead of time. Verified with real tokens: Google accepts windows up to just below 20 h (the documented
maximum), a token minted with 240/270 min windows was still accepted for a session opened 15 minutes after minting
(`setupComplete` received), and unused mints are counted only against the Live model, never against text-model rpm/rpd.
