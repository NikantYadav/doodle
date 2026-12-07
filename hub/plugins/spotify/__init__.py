"""spotify: OAuth (Authorization Code) + playback control, library, playlists, AI recommendations.

Notes on the Spotify Web API as of the Feb 2026 changes (verified from the changelog):
  * Library save/remove/contains moved to PUT/DELETE/GET /me/library (uris= param, max 40).
  * Playlist tracks endpoints are now /playlists/{id}/items; playlist items are under `item` (was `track`)
    and playlist objects expose `items.total` (was `tracks.total`). Both shapes are handled below.
  * /search limit is max 10 (default 5). /recommendations is not available to new apps, so
    `recommend` builds a taste profile and asks Gemini for suggestions, then resolves them via /search.
  * Development-mode apps need the app OWNER to have Premium, and <=5 allow-listed users.
"""
from __future__ import annotations

import asyncio
import base64
import random
import secrets
import time
import urllib.parse
from typing import Any, Optional

from fastapi import APIRouter, Depends, Query, Request
from fastapi.responses import HTMLResponse, RedirectResponse

import config
import fuzzy
import gemini
import util
from auth import require_key_header_or_query
from registry import BasePlugin

AUTH_URL = "https://accounts.spotify.com"
API = "https://api.spotify.com/v1"
TOKEN_KEY = "spotify:tokens"
TASTE_KEY = "spotify:taste"
TASTE_TTL = 6 * 3600
DEVICE_SETTLE_SECONDS = 0.7  # tests set this to 0

SCOPES = " ".join(
    [
        "user-read-playback-state",
        "user-modify-playback-state",
        "user-read-currently-playing",
        "user-library-read",
        "user-library-modify",
        "playlist-read-private",
        "playlist-read-collaborative",
        "playlist-modify-public",
        "playlist-modify-private",
        "user-top-read",
        "user-read-recently-played",
    ]
)


class SpotifyError(Exception):
    """Message is spoken-friendly; it is returned to the model as the tool error."""


# ============================================================================ OAuth
router = APIRouter()


def redirect_uri(base_url: str) -> str:
    return config.env("SPOTIFY_REDIRECT_URI") or f"{base_url}/api/spotify/callback"


def _public_base(request: Request) -> str:
    proto = request.headers.get("x-forwarded-proto") or request.url.scheme
    host = request.headers.get("x-forwarded-host") or request.headers.get("host") or request.url.netloc
    return f"{proto}://{host}"


def _basic() -> str:
    raw = f"{config.env('SPOTIFY_CLIENT_ID')}:{config.env('SPOTIFY_CLIENT_SECRET')}"
    return "Basic " + base64.b64encode(raw.encode()).decode()


def _unconfigured() -> Optional[HTMLResponse]:
    if not (config.env("SPOTIFY_CLIENT_ID") and config.env("SPOTIFY_CLIENT_SECRET")):
        return HTMLResponse("<h3>Spotify plugin disabled: set SPOTIFY_CLIENT_ID and SPOTIFY_CLIENT_SECRET.</h3>", 503)
    return None


@router.get("/login")
async def login(request: Request, _: None = Depends(require_key_header_or_query)):
    from ctx import make_ctx

    if (bad := _unconfigured()) is not None:
        return bad

    ctx = make_ctx()
    uri = redirect_uri(_public_base(request))
    state = secrets.token_urlsafe(24)
    await ctx.store.set(f"spotify:state:{state}", {"redirect_uri": uri}, ttl=600)
    q = urllib.parse.urlencode(
        {
            "client_id": config.env("SPOTIFY_CLIENT_ID"),
            "response_type": "code",
            "redirect_uri": uri,
            "scope": SCOPES,
            "state": state,
            "show_dialog": "true",
        }
    )
    return RedirectResponse(f"{AUTH_URL}/authorize?{q}", status_code=302)


@router.get("/callback")
async def callback(
    code: Optional[str] = Query(default=None),
    state: Optional[str] = Query(default=None),
    error: Optional[str] = Query(default=None),
):
    from ctx import make_ctx

    if (bad := _unconfigured()) is not None:
        return bad
    ctx = make_ctx()
    if error:
        return HTMLResponse(f"<h3>Spotify authorization failed: {error}</h3>", status_code=400)
    saved = await ctx.store.get(f"spotify:state:{state}") if state else None
    if not saved or not code:
        return HTMLResponse("<h3>Invalid or expired login state. Start again from /api/spotify/login</h3>", 400)
    await ctx.store.delete(f"spotify:state:{state}")
    async with util.http_client() as c:
        r = await c.post(
            f"{AUTH_URL}/api/token",
            headers={"Authorization": _basic()},
            data={"grant_type": "authorization_code", "code": code, "redirect_uri": saved["redirect_uri"]},
        )
    if r.status_code != 200:
        return HTMLResponse(f"<h3>Token exchange failed ({r.status_code}): {r.text[:300]}</h3>", 400)
    j = r.json()
    await ctx.store.set(
        TOKEN_KEY,
        {
            "access_token": j["access_token"],
            "refresh_token": j.get("refresh_token"),
            "expires_at": time.time() + j.get("expires_in", 3600),
        },
    )
    return HTMLResponse("<h2>Spotify connected to Frizz.</h2><p>You can close this tab.</p>")


# ============================================================================ API client
class Spotify:
    def __init__(self, ctx):
        self.ctx = ctx
        self._tokens: Optional[dict] = None

    async def access_token(self, force: bool = False) -> str:
        t = self._tokens or await self.ctx.store.get(TOKEN_KEY)
        if not t or not t.get("refresh_token"):
            raise SpotifyError("Spotify isn't connected yet. Open /api/spotify/login on the hub once to connect it.")
        if force or t.get("expires_at", 0) - 60 <= time.time():
            async with util.http_client() as c:
                r = await c.post(
                    f"{AUTH_URL}/api/token",
                    headers={"Authorization": _basic()},
                    data={"grant_type": "refresh_token", "refresh_token": t["refresh_token"]},
                )
            if r.status_code != 200:
                raise SpotifyError(
                    "Spotify login expired or was revoked. Reconnect it by visiting /api/spotify/login on the hub."
                )
            j = r.json()
            t = {
                "access_token": j["access_token"],
                "refresh_token": j.get("refresh_token") or t["refresh_token"],
                "expires_at": time.time() + j.get("expires_in", 3600),
            }
            await self.ctx.store.set(TOKEN_KEY, t)
        self._tokens = t
        return t["access_token"]

    async def req(self, method: str, path: str, params: Optional[dict] = None, json: Any = None, _retry=True) -> Any:
        tok = await self.access_token()
        params = {k: v for k, v in (params or {}).items() if v is not None}
        async with util.http_client() as c:
            r = await c.request(
                method, f"{API}{path}", params=params, json=json, headers={"Authorization": f"Bearer {tok}"}
            )
        if r.status_code == 401 and _retry:
            await self.access_token(force=True)
            return await self.req(method, path, params, json, _retry=False)
        if r.status_code == 429:
            wait = r.headers.get("Retry-After", "a few")
            raise SpotifyError(f"Spotify is rate limiting me. Try again in {wait} seconds.")
        if r.status_code >= 400:
            raise self._error(r)
        if r.status_code == 204 or not r.content:
            return {}
        try:
            return r.json()
        except Exception:
            return {}

    @staticmethod
    def _error(r) -> SpotifyError:
        try:
            e = r.json().get("error", {})
        except Exception:
            e = {}
        msg = e.get("message", "") if isinstance(e, dict) else str(e)
        reason = e.get("reason", "") if isinstance(e, dict) else ""
        low = msg.lower()
        if reason == "NO_ACTIVE_DEVICE" or "no active device" in low or "device not found" in low:
            return SpotifyError("No Spotify device is active. Open Spotify on the tablet once so it appears.")
        if "premium" in low or reason == "PREMIUM_REQUIRED":
            return SpotifyError("Spotify Premium is required for playback control.")
        if "insufficient client scope" in low:
            return SpotifyError("Spotify is missing a permission. Reconnect it via /api/spotify/login.")
        if r.status_code == 403:
            return SpotifyError(
                f"Spotify refused the request (403: {msg or 'forbidden'}). In development mode the account must be "
                "added to the app's user list and the app owner needs Premium."
            )
        if r.status_code == 404:
            return SpotifyError(f"Spotify couldn't find that ({msg or '404'}).")
        return SpotifyError(f"Spotify error {r.status_code}: {msg or r.text[:150]}")

    # ------------------------------------------------------------------ devices
    async def pick_device(self) -> dict:
        devs = (await self.req("GET", "/me/player/devices")).get("devices", [])
        want = (config.env("SPOTIFY_DEVICE_NAME") or "").lower()
        target = None
        if want:
            named = [d for d in devs if want in (d.get("name") or "").lower() and not d.get("is_restricted")]
            target = next((d for d in named if d.get("is_active")), named[0] if named else None)
        if target is None:
            target = next((d for d in devs if d.get("is_active")), None)
        if target is None and devs and not want:
            target = next((d for d in devs if not d.get("is_restricted")), None)
        if target is None:
            where = f"'{config.env('SPOTIFY_DEVICE_NAME')}'" if want else "the tablet"
            raise SpotifyError(f"I can't see a Spotify player. Open Spotify on {where} once so it shows up.")
        if not target.get("is_active"):
            await self.req("PUT", "/me/player", json={"device_ids": [target["id"]], "play": False})
            await asyncio.sleep(DEVICE_SETTLE_SECONDS)
        return target

    async def current(self) -> dict:
        return await self.req("GET", "/me/player", params={"additional_types": "track"})

    async def current_track(self) -> dict:
        cur = await self.current()
        item = cur.get("item") if cur else None
        if not item or item.get("type") != "track":
            raise SpotifyError("Nothing is playing on Spotify right now.")
        return item

    async def search(self, q: str, types: str, limit: int = 5) -> dict:
        return await self.req("GET", "/search", params={"q": q, "type": types, "limit": min(limit, 10)})

    async def me(self) -> dict:
        return await self.req("GET", "/me")

    async def playlists(self, max_pages: int = 4) -> list[dict]:
        out: list[dict] = []
        for page in range(max_pages):
            d = await self.req("GET", "/me/playlists", params={"limit": 50, "offset": page * 50})
            out += [p for p in d.get("items", []) if p]
            if not d.get("next"):
                break
        return out

    async def playlist_tracks(self, pid: str, limit: int = 50) -> list[dict]:
        d = await self.req("GET", f"/playlists/{pid}/items", params={"limit": limit})
        tracks = []
        for it in d.get("items", []):
            t = (it or {}).get("item") or (it or {}).get("track")  # `item` since Feb 2026, `track` before
            if t and t.get("type", "track") == "track":
                tracks.append(t)
        return tracks


# ============================================================================ helpers
def artists_of(item: dict) -> str:
    return ", ".join(a["name"] for a in item.get("artists", []))


def image_of(item: dict) -> Optional[str]:
    imgs = (item.get("album") or item).get("images") or []
    return imgs[0]["url"] if imgs else None


def card(item: dict) -> dict:
    kind = item.get("type")
    if kind == "track":
        sub = artists_of(item)
    elif kind == "album":
        sub = f"Album - {artists_of(item)}"
    elif kind == "artist":
        sub = "Artist"
    else:
        sub = f"Playlist - {(item.get('owner') or {}).get('display_name', '')}".rstrip(" -")
    c = {"type": "now_playing", "title": item.get("name", ""), "subtitle": sub}
    img = image_of(item)
    if img:
        c["image"] = img
    return c


def playlist_total(p: dict) -> int:
    return ((p.get("items") or p.get("tracks") or {}) or {}).get("total", 0)


def match_playlist(name: str, playlists: list[dict], threshold: float = 0.6) -> Optional[dict]:
    """Fuzzy match a spoken playlist name against the user's playlists."""
    return fuzzy.best_match(name, playlists, key=lambda p: p.get("name", ""), threshold=threshold)


def _key(title: str, artist: str) -> str:
    return f"{fuzzy.norm(title)}|{fuzzy.norm(artist)}"


# ============================================================================ taste profile + recommend
async def taste_profile(sp: Spotify, force: bool = False) -> dict:
    cached = None if force else await sp.ctx.store.get(TASTE_KEY)
    if cached:
        return cached
    res = await asyncio.gather(
        sp.req("GET", "/me/top/artists", params={"limit": 20, "time_range": "medium_term"}),
        sp.req("GET", "/me/top/tracks", params={"limit": 25, "time_range": "medium_term"}),
        sp.req("GET", "/me/player/recently-played", params={"limit": 30}),
        sp.req("GET", "/me/tracks", params={"limit": 50}),
        return_exceptions=True,
    )
    ok = [r if not isinstance(r, Exception) else {} for r in res]
    top_artists, top_tracks, recent, liked = ok

    def trk(t):
        return {"name": t.get("name"), "artists": artists_of(t), "uri": t.get("uri")}

    profile = {
        "artists": [{"name": a["name"], "genres": a.get("genres", [])[:3]} for a in top_artists.get("items", [])],
        "top_tracks": [trk(t) for t in top_tracks.get("items", [])],
        "recent": [trk(i["track"]) for i in recent.get("items", []) if i.get("track")],
        "liked": [trk(i["track"]) for i in liked.get("items", []) if i.get("track")],
    }
    if not any(profile.values()):
        raise SpotifyError("I couldn't read your Spotify listening history, so I can't tune suggestions yet.")
    await sp.ctx.store.set(TASTE_KEY, profile, ttl=TASTE_TTL)
    return profile


def build_reco_prompt(request: str, profile: dict, seed_tracks: list[dict], n: int) -> str:
    def fmt(ts, cap):
        return "; ".join(f"{t['name']} - {t['artists']}" for t in ts[:cap]) or "none"

    genres = sorted({g for a in profile["artists"] for g in a["genres"]})[:15]
    return (
        f"Suggest {n} songs for this request: \"{request}\".\n"
        f"Listener's top artists: {', '.join(a['name'] for a in profile['artists'][:15]) or 'unknown'}.\n"
        f"Genres: {', '.join(genres) or 'unknown'}.\n"
        f"Top tracks: {fmt(profile['top_tracks'], 15)}.\n"
        f"Liked songs sample: {fmt(profile['liked'], 15)}.\n"
        f"Recently played: {fmt(profile['recent'], 10)}.\n"
        + (f"Seed playlist tracks (match this vibe): {fmt(seed_tracks, 25)}.\n" if seed_tracks else "")
        + "Rules: only real songs that exist on Spotify. Do NOT suggest any song already listed above. "
        "Mix a few familiar artists with discoveries unless the request says otherwise. "
        'Respond with JSON only: {"suggestions":[{"title":"...","artist":"..."}]}'
    )


async def resolve_suggestions(sp: Spotify, sugg: list[dict], known_uris: set, known_keys: set, want: int) -> list[dict]:
    sem = asyncio.Semaphore(4)

    async def one(s):
        title, artist = (s.get("title") or "").strip(), (s.get("artist") or "").strip()
        if not title:
            return None
        async with sem:
            try:
                d = await sp.search(f"track:{title} artist:{artist}" if artist else title, "track", 3)
            except SpotifyError:
                return None
        for t in (d.get("tracks") or {}).get("items", []):
            if t and fuzzy.score(title, t["name"]) >= 0.6:
                return t
        return None

    found = await asyncio.gather(*[one(s) for s in sugg])
    out, seen = [], set()
    for t in found:
        if not t or t["uri"] in known_uris or t["uri"] in seen:
            continue
        if _key(t["name"], artists_of(t).split(",")[0]) in known_keys:
            continue
        seen.add(t["uri"])
        out.append(t)
        if len(out) >= want:
            break
    return out


# ============================================================================ plugin
def _t(name, desc, props=None, required=None):
    return {
        "name": name,
        "description": desc,
        "parameters": {"type": "object", "properties": props or {}, **({"required": required} if required else {})},
    }


class Plugin(BasePlugin):
    name = "spotify"
    description = "Spotify playback, library, playlists and AI recommendations."
    required_env = ["SPOTIFY_CLIENT_ID", "SPOTIFY_CLIENT_SECRET"]
    router = router
    tools = [
        _t(
            "play",
            "Play music by search query and type, or uri.",
            {
                "query": {"type": "string"},
                "type": {"type": "string", "enum": ["track", "album", "artist", "playlist"]},
                "uri": {"type": "string"},
            },
        ),
        _t("pause", "Pause Spotify playback."),
        _t("resume", "Resume Spotify playback."),
        _t("next", "Next Spotify track."),
        _t("previous", "Previous Spotify track."),
        _t(
            "set_spotify_volume",
            "Set Spotify volume 0-100.",
            {"level": {"type": "integer"}},
            ["level"],
        ),
        _t("whats_playing", "What is playing on Spotify."),
        _t("like_current_song", "Like the current song."),
        _t("unlike_current_song", "Unlike the current song."),
        _t("list_my_playlists", "List the user's playlists."),
        _t(
            "play_my_playlist",
            "Play one of the user's playlists by approximate name (also 'liked songs').",
            {
                "name": {"type": "string"},
                "shuffle": {"type": "boolean"},
            },
            ["name"],
        ),
        _t(
            "add_current_to_playlist",
            "Add the current song to a playlist.",
            {"name": {"type": "string"}},
            ["name"],
        ),
        _t(
            "queue_songs",
            "Spotify queue: add songs after the current one, start a new set now, or show what's next.",
            {
                "action": {"type": "string", "enum": ["add", "play_now", "show"]},
                "songs": {"type": "array", "items": {"type": "string"}, "description": "'Title - Artist', in order, max 25"},
            },
            ["action"],
        ),
        _t(
            "recommend",
            "Recommend songs (mood, genre, 'like X'); optionally queue, play or save as a playlist.",
            {
                "request": {"type": "string"},
                "based_on_playlist": {"type": "string"},
                "count": {"type": "integer", "description": "Default 5, max 20."},
                "action": {
                    "type": "string",
                    "enum": ["queue", "play", "create_playlist", "just_tell"],
                },
                "playlist_name": {"type": "string"},
            },
            ["request"],
        ),
    ]

    async def system_prompt_snippet(self, ctx):
        return (
            "Music: play for a specific song/artist/album, play_my_playlist for own playlists, recommend for open requests "
            "('something chill'), queue_songs for named songs or a set you pick together. Never ask which device."
        )

    # ------------------------------------------------------------------ dispatch
    async def call(self, name, args, ctx):
        sp = Spotify(ctx)
        try:
            fn = getattr(self, f"_t_{name}", None)
            if fn is None:
                return {"error": f"unknown tool {name}"}
            return await fn(sp, args)
        except SpotifyError as e:
            return {"error": str(e)}

    # ------------------------------------------------------------------ playback
    async def _t_play(self, sp, a):
        uri, q = (a.get("uri") or "").strip(), (a.get("query") or "").strip()
        kind = a.get("type") or "track"
        if kind not in ("track", "album", "artist", "playlist"):
            kind = "track"
        item = None
        if not uri:
            if not q:
                raise SpotifyError("Tell me what to play.")
            d = await sp.search(q, kind, 5)
            items = [i for i in (d.get(f"{kind}s") or {}).get("items", []) if i]
            if not items:
                raise SpotifyError(f"I couldn't find any {kind} for '{q}' on Spotify.")
            item = items[0]
            uri = item["uri"]
        dev = await sp.pick_device()
        body = {"uris": [uri]} if uri.startswith("spotify:track:") else {"context_uri": uri}
        await sp.req("PUT", "/me/player/play", params={"device_id": dev["id"]}, json=body)
        if item is None:
            return {"result": {"playing": uri, "device": dev["name"]}}
        return {
            "result": {"playing": item["name"], "by": artists_of(item) or None, "type": kind, "device": dev["name"]},
            "ui": card(item),
        }

    async def _simple(self, sp, method, path, params=None, ok=None):
        dev = await sp.pick_device()
        await sp.req(method, path, params={**(params or {}), "device_id": dev["id"]})
        return {"result": {"ok": True, **(ok or {})}}

    async def _t_pause(self, sp, a):
        return await self._simple(sp, "PUT", "/me/player/pause", ok={"state": "paused"})

    async def _t_resume(self, sp, a):
        dev = await sp.pick_device()
        await sp.req("PUT", "/me/player/play", params={"device_id": dev["id"]})
        return {"result": {"ok": True, "state": "playing"}}

    async def _t_next(self, sp, a):
        return await self._simple(sp, "POST", "/me/player/next", ok={"skipped": "next"})

    async def _t_previous(self, sp, a):
        return await self._simple(sp, "POST", "/me/player/previous", ok={"skipped": "previous"})

    async def _t_set_spotify_volume(self, sp, a):
        try:
            lvl = max(0, min(100, int(a.get("level"))))
        except (TypeError, ValueError):
            raise SpotifyError("I need a volume between 0 and 100.")
        return await self._simple(sp, "PUT", "/me/player/volume", {"volume_percent": lvl}, {"volume": lvl})

    async def _t_whats_playing(self, sp, a):
        cur = await sp.current()
        item = cur.get("item") if cur else None
        if not item:
            return {"result": {"playing": False, "note": "Nothing is playing right now."}}
        res = {
            "playing": bool(cur.get("is_playing")),
            "title": item.get("name"),
            "artists": artists_of(item) or None,
            "album": (item.get("album") or {}).get("name"),
            "device": (cur.get("device") or {}).get("name"),
        }
        ui = card(item) if item.get("type") == "track" else {"type": "now_playing", "title": item.get("name", "")}
        return {"result": res, "ui": ui}

    async def _t_like_current_song(self, sp, a):
        t = await sp.current_track()
        await sp.req("PUT", "/me/library", params={"uris": t["uri"]})
        return {"result": {"liked": t["name"], "by": artists_of(t)}}

    async def _t_unlike_current_song(self, sp, a):
        t = await sp.current_track()
        await sp.req("DELETE", "/me/library", params={"uris": t["uri"]})
        return {"result": {"removed_from_liked": t["name"], "by": artists_of(t)}}

    # ------------------------------------------------------------------ playlists
    async def _t_list_my_playlists(self, sp, a):
        pls = await sp.playlists()
        names = [p["name"] for p in pls]
        return {
            "result": {"count": len(names), "playlists": names[:40]},
            "ui": {"type": "list", "title": "Your playlists", "items": names[:12]},
        }

    async def _t_play_my_playlist(self, sp, a):
        name, shuffle = (a.get("name") or "").strip(), bool(a.get("shuffle"))
        if not name:
            raise SpotifyError("Which playlist?")
        pls = await sp.playlists()
        p = match_playlist(name, pls)
        liked_words = fuzzy.score(name, "liked songs") >= 0.8 or fuzzy.norm(name) in ("liked", "favorites", "favourites")
        if p is None and liked_words:
            d = await sp.req("GET", "/me/tracks", params={"limit": 50})
            uris = [i["track"]["uri"] for i in d.get("items", []) if i.get("track")]
            if not uris:
                raise SpotifyError("You don't have any liked songs yet.")
            if shuffle:
                random.shuffle(uris)
            dev = await sp.pick_device()
            await sp.req("PUT", "/me/player/play", params={"device_id": dev["id"]}, json={"uris": uris})
            return {"result": {"playing": "Liked Songs", "shuffle": shuffle, "device": dev["name"]}}
        if p is None:
            have = ", ".join(x["name"] for x in fuzzy.ranked(name, pls, key=lambda x: x["name"], threshold=0.3)[:5])
            raise SpotifyError(
                f"I couldn't find a playlist called {name}." + (f" Closest ones: {have}." if have else "")
            )
        dev = await sp.pick_device()
        await sp.req("PUT", "/me/player/shuffle", params={"state": str(shuffle).lower(), "device_id": dev["id"]})
        await sp.req("PUT", "/me/player/play", params={"device_id": dev["id"]}, json={"context_uri": p["uri"]})
        ui = card({**p, "type": "playlist"})
        return {"result": {"playing": p["name"], "shuffle": shuffle, "device": dev["name"]}, "ui": ui}

    async def _t_add_current_to_playlist(self, sp, a):
        name = (a.get("name") or "").strip()
        if not name:
            raise SpotifyError("Which playlist?")
        t = await sp.current_track()
        me = await sp.me()
        pls = [p for p in await sp.playlists() if (p.get("owner") or {}).get("id") == me.get("id") or p.get("collaborative")]
        p = match_playlist(name, pls)
        if p is None:
            raise SpotifyError(f"I couldn't find one of your editable playlists called {name}.")
        await sp.req("POST", f"/playlists/{p['id']}/items", json={"uris": [t["uri"]]})
        return {"result": {"added": t["name"], "by": artists_of(t), "to": p["name"]}}

    # ------------------------------------------------------------------ recommendations
    async def _t_queue_songs(self, sp, a):
        action = a.get("action") or "add"
        if action == "show":
            d = await sp.req("GET", "/me/player/queue") or {}
            names = [f"{t['name']} by {artists_of(t)}" if artists_of(t) else t["name"] for t in d.get("queue") or [] if t and t.get("name")][:10]
            if not names:
                return {"result": {"up_next": [], "note": "Nothing is queued."}}
            return {"result": {"up_next": names}, "ui": {"type": "list", "title": "Up next", "items": names}}
        raw = a.get("songs") or []
        wanted = [str(x).strip()[:150] for x in ([raw] if isinstance(raw, str) else raw) if str(x).strip()][:25]
        if not wanted:
            raise SpotifyError("Tell me which songs to queue.")
        sem = asyncio.Semaphore(4)

        async def find(text):
            title, _, artist = text.rpartition(" - ") if " - " in text else (text, "", "")
            async with sem:
                d = await sp.search(f"{title} {artist}".strip(), "track", 5)
            items = [t for t in (d.get("tracks") or {}).get("items", []) if t]
            if not artist or not title.isascii():  # Spotify matches across scripts, our text comparison can't
                return items[0] if items else None
            good = [t for t in items if fuzzy.score(title, t["name"]) >= 0.6]
            return next((t for t in good if fuzzy.score(artist, artists_of(t)) >= 0.5), good[0] if good else None)

        found = await asyncio.gather(*[find(w) for w in wanted])
        missing = [w for w, t in zip(wanted, found) if not t]
        picks = list({t["uri"]: t for t in found if t}.values())
        if not picks:
            raise SpotifyError("I couldn't find any of those songs on Spotify.")
        dev = await sp.pick_device()
        if action == "play_now":
            await sp.req("PUT", "/me/player/play", params={"device_id": dev["id"]}, json={"uris": [t["uri"] for t in picks]})
        else:
            for i, t in enumerate(picks):  # one by one: Spotify keeps the order of the requests
                try:
                    await sp.req("POST", "/me/player/queue", params={"uri": t["uri"], "device_id": dev["id"]})
                except SpotifyError:
                    if i == 0:
                        raise
                    missing += [x["name"] for x in picks[i:]]
                    picks = picks[:i]
                    break
        names = [f"{t['name']} by {artists_of(t)}" for t in picks]
        res = {"playing_now" if action == "play_now" else "queued": names}
        if missing:
            res["not_added"] = missing
        ui = card(picks[0]) if action == "play_now" else {"type": "list", "title": "Added to queue", "items": names}
        return {"result": res, "ui": ui}

    async def _t_recommend(self, sp, a):
        request = (a.get("request") or "").strip() or "music I'd like"
        action = a.get("action") or "just_tell"
        if action not in ("queue", "play", "create_playlist", "just_tell"):
            action = "just_tell"
        try:
            count = max(1, min(20, int(a.get("count") or 5)))
        except (TypeError, ValueError):
            count = 5
        profile = await taste_profile(sp)
        seed: list[dict] = []
        if a.get("based_on_playlist"):
            p = match_playlist(a["based_on_playlist"], await sp.playlists())
            if p is None:
                raise SpotifyError(f"I couldn't find a playlist called {a['based_on_playlist']}.")
            seed = [{"name": t["name"], "artists": artists_of(t), "uri": t["uri"]} for t in await sp.playlist_tracks(p["id"])]
        known = profile["top_tracks"] + profile["liked"] + profile["recent"] + seed
        known_uris = {t["uri"] for t in known if t.get("uri")}
        known_keys = {_key(t["name"], (t["artists"] or "").split(",")[0]) for t in known if t.get("name")}
        try:
            out = await gemini.generate_json(build_reco_prompt(request, profile, seed, min(30, count * 2 + 2)))
        except gemini.GeminiError as e:
            raise SpotifyError(f"I couldn't come up with suggestions: {e}")
        sugg = out.get("suggestions", out) if isinstance(out, dict) else out
        if not isinstance(sugg, list):
            raise SpotifyError("I couldn't come up with suggestions this time.")
        picks = await resolve_suggestions(sp, [s for s in sugg if isinstance(s, dict)], known_uris, known_keys, count)
        if not picks:
            raise SpotifyError("I couldn't find any new songs to suggest on Spotify.")
        names = [f"{t['name']} by {artists_of(t)}" for t in picks]
        res: dict = {"suggestions": names, "action": action}
        ui = {"type": "list", "title": "Suggestions", "items": names}
        uris = [t["uri"] for t in picks]
        if action == "queue":
            dev = await sp.pick_device()
            for u in uris:
                await sp.req("POST", "/me/player/queue", params={"uri": u, "device_id": dev["id"]})
            res["queued"] = len(uris)
        elif action == "play":
            dev = await sp.pick_device()
            await sp.req("PUT", "/me/player/play", params={"device_id": dev["id"]}, json={"uris": uris})
            res["playing"] = names[0]
            ui = card(picks[0])
        elif action == "create_playlist":
            pname = (a.get("playlist_name") or f"Frizz: {request[:40]}").strip()
            pl = await sp.req(
                "POST", "/me/playlists",
                json={"name": pname, "public": False, "description": f"Made by Frizz for: {request[:100]}"},
            )
            await sp.req("POST", f"/playlists/{pl['id']}/items", json={"uris": uris})
            res["created_playlist"] = pname
            ui["title"] = pname
        return {"result": res, "ui": ui}
