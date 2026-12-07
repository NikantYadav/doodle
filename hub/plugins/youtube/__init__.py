"""youtube: find an embeddable video with the official YouTube Data API v3 and hand its id to the tablet's player.

Quota (verified in the docs, Dec 2026): search.list costs 1 unit but has its OWN bucket of 100 calls/day by default;
videos.list costs 1 unit from the 10,000/day pool. So every search is cached, a local daily counter stops us before the
bucket is empty, and a pasted link/id costs only one videos.list call. No scraping, no stream extraction: the tablet
plays the official embedded player. Needs YOUTUBE_API_KEY; without it the plugin is simply off.
"""
from __future__ import annotations

import hashlib
import re
from typing import Optional
from urllib.parse import parse_qs, urlsplit

import httpx

import keypool
import util
from registry import BasePlugin

API = "https://www.googleapis.com/youtube/v3"
ID_RE = re.compile(r"^[A-Za-z0-9_-]{11}$")
HOSTS = {"youtube.com", "www.youtube.com", "m.youtube.com", "music.youtube.com", "youtu.be", "www.youtu.be",
         "youtube-nocookie.com", "www.youtube-nocookie.com"}
SEARCH_TTL = 12 * 3600
VIDEO_TTL = 24 * 3600


def extract_id(text: str) -> Optional[str]:
    """Video id from a pasted URL or a bare id; None for ordinary search text."""
    t = (text or "").strip()
    if not t or " " in t:
        return None
    if "://" not in t and "." in t.split("/")[0]:
        t = "https://" + t
    if "://" in t:
        p = urlsplit(t)
        if (p.hostname or "").lower() not in HOSTS:
            return None
        if p.hostname.lower().endswith("youtu.be"):
            cand = p.path.strip("/").split("/")[0]
        else:
            cand = (parse_qs(p.query).get("v") or [""])[0]
            m = re.match(r"^/(?:shorts|embed|live|v)/([^/?#]+)", p.path)
            if not cand and m:
                cand = m.group(1)
        return cand if ID_RE.match(cand) else None
    # a bare 11-char token is an id only if it looks random (digit, '-', '_' or mixed case), not a word like "Interstellar"
    if ID_RE.match(t) and (re.search(r"[\d_-]", t) or (t != t.lower() and t != t.upper() and re.search(r"[a-z]", t) and re.search(r"[A-Z]", t[1:]))):
        return t
    return None


def _thumb(snippet: dict, vid: str) -> str:
    th = snippet.get("thumbnails") or {}
    for k in ("high", "medium", "standard", "default"):
        u = (th.get(k) or {}).get("url")
        if isinstance(u, str) and u.startswith("https://"):
            return u
    return f"https://i.ytimg.com/vi/{vid}/hqdefault.jpg"


def _duration(iso: str) -> str:
    m = re.fullmatch(r"P(?:(\d+)D)?T?(?:(\d+)H)?(?:(\d+)M)?(?:(\d+)S)?", iso or "")
    if not m:
        return ""
    d, h, mi, s = (int(x or 0) for x in m.groups())
    h += d * 24
    return f"{h}:{mi:02d}:{s:02d}" if h else f"{mi}:{s:02d}"


def playable(item: dict) -> bool:
    st, cd = item.get("status") or {}, item.get("contentDetails") or {}
    if not st.get("embeddable") or st.get("privacyStatus") not in ("public", "unlisted"):
        return False
    if st.get("uploadStatus") not in (None, "processed"):
        return False
    if (cd.get("contentRating") or {}).get("ytRating") == "ytAgeRestricted":
        return False  # needs a sign-in the embedded player does not have
    return True


class YouTubeError(Exception):
    pass


class Plugin(BasePlugin):
    name = "youtube"
    description = "Play YouTube videos."
    required_env = ["YOUTUBE_API_KEY"]
    tools = [
        {
            "name": "youtube_play",
            "description": "Play a YouTube video full screen from a search, link or id.",
            "parameters": {"type": "object", "properties": {"query": {"type": "string"}},
                           "required": ["query"]},
        }
    ]

    async def system_prompt_snippet(self, ctx):
        return "Video, tutorials, trailers or a YouTube link: youtube_play. Music: Spotify."

    # ------------------------------------------------------------------ API
    async def _api(self, ctx, path: str, params: dict) -> dict:
        key = ctx.env("YOUTUBE_API_KEY")
        try:
            async with util.http_client() as c:
                r = await c.get(f"{API}/{path}", params=params, headers={"x-goog-api-key": key})
        except httpx.HTTPError as e:
            raise YouTubeError(f"YouTube is not reachable ({type(e).__name__})") from None
        try:
            body = r.json()
        except ValueError:
            body = {}
        if r.status_code >= 400:
            err = (body.get("error") or {}) if isinstance(body, dict) else {}
            reasons = {e.get("reason") for e in err.get("errors") or [] if isinstance(e, dict)}
            if reasons & {"quotaExceeded", "dailyLimitExceeded", "rateLimitExceeded"}:
                await ctx.store.set(self._blocked_key(), 1, ttl=keypool.seconds_to_pacific_midnight())
                raise YouTubeError("the YouTube search quota for today is used up; paste a link or try tomorrow")
            if r.status_code in (400, 403) and ("keyInvalid" in reasons or "API key not valid" in str(err.get("message", ""))):
                raise YouTubeError("the YouTube API key was rejected; check YOUTUBE_API_KEY")
            raise YouTubeError(f"YouTube answered HTTP {r.status_code}")
        return body if isinstance(body, dict) else {}

    @staticmethod
    def _blocked_key() -> str:
        return f"yt:blocked:{keypool.pacific_day()}"

    async def _videos(self, ctx, ids: list[str]) -> dict[str, dict]:
        """videos.list (1 unit) for ids, with a per-video cache."""
        store = ctx.store
        cached = await store.get_many([f"yt:v:{i}" for i in ids])
        out = {i: c for i, c in zip(ids, cached) if isinstance(c, dict)}
        missing = [i for i in ids if i not in out]
        if missing:
            body = await self._api(ctx, "videos", {"part": "snippet,status,contentDetails", "id": ",".join(missing[:50])})
            got = {it.get("id"): it for it in body.get("items") or [] if isinstance(it, dict)}
            for i in missing:
                it = got.get(i)
                rec = {"ok": False} if not it else {
                    "ok": playable(it), "title": (it.get("snippet") or {}).get("title", "")[:200],
                    "channel": (it.get("snippet") or {}).get("channelTitle", "")[:100],
                    "image": _thumb(it.get("snippet") or {}, i),
                    "duration": _duration((it.get("contentDetails") or {}).get("duration", ""))}
                out[i] = rec
                await store.set(f"yt:v:{i}", rec, ttl=VIDEO_TTL)
        return out

    async def _search(self, ctx, query: str) -> list[str]:
        h = hashlib.sha1(re.sub(r"\s+", " ", query.lower().strip()).encode()).hexdigest()[:16]
        hit = await ctx.store.get(f"yt:q:{h}")
        if isinstance(hit, list) and hit:
            return hit
        if await ctx.store.get(self._blocked_key()):
            raise YouTubeError("the YouTube search quota for today is used up; paste a link or try tomorrow")
        limit = int(ctx.env("YOUTUBE_SEARCH_DAILY", "90") or 90)
        used = await ctx.store.incr(f"yt:searches:{keypool.pacific_day()}", ttl=2 * 86400)
        if used > limit:
            raise YouTubeError("the daily YouTube search limit is reached; paste a link or try tomorrow")
        params = {"part": "snippet", "type": "video", "q": query[:200], "maxResults": 5, "videoEmbeddable": "true",
                  "videoSyndicated": "true", "safeSearch": "moderate"}
        if ctx.env("YOUTUBE_REGION"):
            params["regionCode"] = ctx.env("YOUTUBE_REGION")
        body = await self._api(ctx, "search", params)
        ids = [((it.get("id") or {}).get("videoId")) for it in body.get("items") or []]
        ids = [i for i in ids if isinstance(i, str) and ID_RE.match(i)]
        if ids:
            await ctx.store.set(f"yt:q:{h}", ids, ttl=SEARCH_TTL)
        return ids

    async def call(self, name, args, ctx):
        query = str(args.get("query") or "").strip()
        if not query:
            return {"error": "say what to watch"}
        try:
            vid = extract_id(query)
            ids = [vid] if vid else []
            if vid:
                info = (await self._videos(ctx, ids))[vid]
                if not info.get("ok"):
                    if not (re.search(r"[/.]", query)):  # a bare token that was not a video: treat as a search
                        ids, vid = [], None
                    else:
                        return {"error": "that video cannot be played in the embedded player (private, removed, age-restricted or embedding disabled)"}
            if not vid:
                ids = await self._search(ctx, query)
                if not ids:
                    return {"error": f"no playable video found for '{query[:60]}'"}
                infos = await self._videos(ctx, ids)
                vid = next((i for i in ids if infos.get(i, {}).get("ok")), None)
                if not vid:
                    return {"error": "none of the results can be played in the embedded player"}
                info = infos[vid]
        except YouTubeError as e:
            return {"error": str(e)}
        return {"result": {"playing": info["title"], "channel": info["channel"], "duration": info["duration"]},
                "ui": {"type": "video", "video_id": vid, "title": info["title"], "subtitle": info["channel"], "image": info["image"]}}
