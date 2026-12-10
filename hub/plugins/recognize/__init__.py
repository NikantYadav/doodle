"""Names a song heard by the tablet's microphone (POST /api/recognize), using Shazam through the unofficial `shazamio`.

Not a model tool: `identify_song` runs on the tablet, which records and posts the audio here. The audio is not stored; the
fingerprint is computed here and only that goes to Shazam. All of the provider is in `shazam()`, so it can be swapped.
"""
from __future__ import annotations

import asyncio
import io
import logging
import time
import wave

from fastapi import APIRouter, Depends, Request
from fastapi.responses import JSONResponse

from auth import require_key
from registry import BasePlugin

log = logging.getLogger("frizz")

RATE = 16_000
MIN_BYTES = RATE * 2 * 3   # 3 s
MAX_BYTES = RATE * 2 * 15  # Shazam looks at 12 s
TIMEOUT_SECONDS = 15.0
LAST_KEY = "recognize:last"  # for /api/health: what happened the last time

router = APIRouter()


async def shazam(wav: bytes) -> dict:
    """Shazam's own answer for a WAV file."""
    # Imported here: all routes share one function, and this must not slow down (or break) the others.
    from aiohttp_retry import ExponentialRetry
    from shazamio import Shazam
    from shazamio.client import HTTPClient

    # The library's default is 20 attempts. We close the client we pass in ourselves.
    # 429 is not retried: asking again at once only prolongs it.
    async with HTTPClient(retry_options=ExponentialRetry(attempts=2, statuses={500, 502, 503, 504})) as http:
        return await Shazam(http_client=http).recognize(wav)


def to_wav(pcm: bytes) -> bytes:
    out = io.BytesIO()
    with wave.open(out, "wb") as w:
        w.setnchannels(1)
        w.setsampwidth(2)
        w.setframerate(RATE)
        w.writeframes(pcm[: len(pcm) // 2 * 2])
    return out.getvalue()


def song_of(answer: dict) -> dict | None:
    track = answer.get("track") or {}
    if not track.get("title"):
        return None
    album = next((m.get("text") for s in track.get("sections") or [] for m in s.get("metadata") or []
                  if m.get("title") == "Album"), None)
    images = track.get("images") or {}
    return {"title": track["title"], "artist": track.get("subtitle") or "", "album": album,
            "image": images.get("coverarthq") or images.get("coverart")}


async def _note(ok: bool, why: str) -> None:
    from ctx import make_ctx

    try:
        await make_ctx().store.set(LAST_KEY, {"ok": ok, "why": why, "at": int(time.time())}, ttl=30 * 86400)
    except Exception:  # noqa: BLE001  - only a note for /api/health
        pass


async def last_status(store) -> dict | None:
    return await store.get(LAST_KEY)


@router.post("", dependencies=[Depends(require_key)])
async def recognize(request: Request):
    """Body: raw PCM16 little-endian mono 16 kHz. Replies like a tool call: {"result", "ui"?} or {"error"}."""
    pcm = await request.body()
    if not MIN_BYTES <= len(pcm) <= MAX_BYTES:
        return JSONResponse({"error": "Send 3 to 15 seconds of 16 kHz mono PCM16 audio."}, status_code=400)
    try:
        song = song_of(await asyncio.wait_for(shazam(to_wav(pcm)), TIMEOUT_SECONDS))
    except Exception as e:  # noqa: BLE001  - unofficial service: anything can happen
        log.warning("recognize: Shazam failed: %s: %s", type(e).__name__, e)
        await _note(False, f"{type(e).__name__}: {e}"[:200])
        if type(e).__name__ == "RateLimited":
            return {"error": "Shazam is refusing requests for now (too many). Try again in a few minutes."}
        return {"error": "Song recognition isn't working right now."}
    await _note(True, "match" if song else "no match")
    if song is None:
        return {"result": {"found": False}}
    image = song.pop("image")
    return {"result": {"found": True, **song},
            "ui": {"type": "song", "title": song["title"], "subtitle": song["artist"], "image": image}}


class Plugin(BasePlugin):
    name = "recognize"
    description = "Names songs heard by the tablet."
    router = router
