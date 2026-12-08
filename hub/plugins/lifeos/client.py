"""Minimal READ-ONLY LifeOS client. It can only ever send two requests: POST /api/login and GET /api/state.
Anything else raises before a socket is opened (see ALLOWED), and tests assert it.

Login: form fields email/password, never follow the 303. `Location` with `locked=1` (rate limited) or `error=1` (bad
credentials) puts the hub into a long back-off, because every attempt counts against LifeOS's 5-per-15-minutes limit.
The lifeos_auth cookie is cached in the store; a 401 triggers exactly one re-login.
"""
from __future__ import annotations

import asyncio
import http.cookies
import time
from typing import Any, Optional
from urllib.parse import urlparse

import httpx

import config

ALLOWED = {("POST", "/api/login"), ("GET", "/api/state")}
COOKIE_KEY = "lifeos:cookie"
BACKOFF_KEY = "lifeos:backoff"
LOGIN_LOCK = "lifeos:login-lock"
COOKIE_TTL = 30 * 86400
BACKOFF_LOCKED_S = 2 * 3600       # server says rate limited: stay away well past its 15 min window
BACKOFF_BADCRED_S = 12 * 3600     # wrong email/password: retrying can only lock the user out
BACKOFF_OTHER_S = 120
STATE_CACHE_S = 20

_state_cache: dict[str, Any] = {"at": 0.0, "state": None}


class LifeOSError(Exception):
    """Message is safe to read to the user (never contains the cookie, password or full URL)."""


def base_url() -> str:
    u = (config.env("LIFEOS_URL") or "").strip().rstrip("/")
    if u and "://" not in u:
        u = "https://" + u  # pasted without the scheme ("my-app.vercel.app")
    p = urlparse(u)
    if p.scheme == "https" or (p.scheme == "http" and p.hostname in ("localhost", "127.0.0.1")):
        return u
    raise LifeOSError("LIFEOS_URL must be an https:// address")


async def _send(method: str, path: str, *, cookie: Optional[str] = None, form: Optional[dict] = None) -> httpx.Response:
    if (method, path) not in ALLOWED:
        raise LifeOSError("the hub only reads LifeOS")  # defence in depth: no other call can be made from here
    import util

    headers = {"Cookie": f"lifeos_auth={cookie}"} if cookie else {}
    try:
        async with util.http_client(follow_redirects=False, timeout=15.0) as c:
            return await c.request(method, base_url() + path, headers=headers, data=form)
    except httpx.HTTPError as e:
        raise LifeOSError(f"LifeOS is not reachable ({type(e).__name__})") from None


def _cookie_from(r: httpx.Response) -> Optional[str]:
    for h in r.headers.get_list("set-cookie"):
        c = http.cookies.SimpleCookie()
        try:
            c.load(h)
        except http.cookies.CookieError:
            continue
        if "lifeos_auth" in c and c["lifeos_auth"].value:
            return c["lifeos_auth"].value
    return None


async def _backoff_left(store) -> tuple[int, str]:
    b = await store.get(BACKOFF_KEY)
    if isinstance(b, dict) and float(b.get("until", 0)) > time.time():
        return int(b["until"] - time.time()), str(b.get("reason", ""))
    return 0, ""


async def login(store) -> str:
    left, reason = await _backoff_left(store)
    if left:
        what = {"locked": "LifeOS rate-limited the login", "error": "LifeOS rejected the saved email or password"}.get(reason, "LifeOS login failed")
        raise LifeOSError(f"{what}; the hub will not try again for about {max(1, left // 60)} minutes")
    if await store.incr(LOGIN_LOCK, ttl=30) > 1:  # another call is logging in right now: use its result
        for _ in range(10):
            await asyncio.sleep(0.5)
            ck = await store.get(COOKIE_KEY)
            if ck:
                return ck
        raise LifeOSError("LifeOS login is already in progress, try again in a moment")
    try:
        email, password = config.env("LIFEOS_EMAIL"), config.env("LIFEOS_PASSWORD")
        r = await _send("POST", "/api/login", form={"email": email or "", "password": password or ""})
        loc = r.headers.get("location", "")
        if "locked=1" in loc:
            await store.set(BACKOFF_KEY, {"until": time.time() + BACKOFF_LOCKED_S, "reason": "locked"}, ttl=BACKOFF_LOCKED_S)
            raise LifeOSError("LifeOS rate-limited the login; the hub will wait about two hours before trying again")
        if "error=1" in loc:
            await store.set(BACKOFF_KEY, {"until": time.time() + BACKOFF_BADCRED_S, "reason": "error"}, ttl=BACKOFF_BADCRED_S)
            raise LifeOSError("LifeOS rejected LIFEOS_EMAIL / LIFEOS_PASSWORD; fix them on the hub (the hub will not retry for 12 hours)")
        if "vercel.com" in loc:
            raise LifeOSError("LifeOS is behind Vercel Deployment Protection; turn it off for that URL")
        token = _cookie_from(r) if r.status_code in (301, 302, 303, 307, 308) else None
        if not token:
            await store.set(BACKOFF_KEY, {"until": time.time() + BACKOFF_OTHER_S, "reason": "other"}, ttl=BACKOFF_OTHER_S)
            raise LifeOSError(f"LifeOS login did not return a session (HTTP {r.status_code}); check LIFEOS_URL")
        await store.set(COOKIE_KEY, token, ttl=COOKIE_TTL)
        return token
    finally:
        await store.delete(LOGIN_LOCK)


async def get_state(store, fresh: bool = False) -> dict:
    """GET /api/state with the cached cookie; one re-login on 401. Cached in memory for a few seconds."""
    if not fresh and _state_cache["state"] is not None and time.time() - _state_cache["at"] < STATE_CACHE_S:
        return _state_cache["state"]
    cookie = await store.get(COOKIE_KEY) or await login(store)
    r = await _send("GET", "/api/state", cookie=cookie)
    if r.status_code == 401:
        await store.delete(COOKIE_KEY)
        r = await _send("GET", "/api/state", cookie=await login(store))
    if r.status_code == 401:
        raise LifeOSError("LifeOS still says unauthorized after logging in again")
    if 300 <= r.status_code < 400:
        raise LifeOSError("LifeOS redirected the request: LIFEOS_URL is wrong or Deployment Protection is on")
    if r.status_code != 200:
        raise LifeOSError(f"LifeOS answered HTTP {r.status_code}")
    try:
        state = r.json()
    except ValueError:
        raise LifeOSError("LifeOS returned something that is not JSON") from None
    if not isinstance(state, dict):
        raise LifeOSError("LifeOS returned an unexpected state")
    _state_cache.update(at=time.time(), state=state)
    return state
