"""Environment-driven settings. Everything is read lazily so tests can monkeypatch os.environ."""
from __future__ import annotations

import os
import re
from datetime import datetime, timezone
from pathlib import Path
from typing import Optional
from zoneinfo import ZoneInfo

ROOT = Path(__file__).resolve().parent

if not os.environ.get("FRIZZ_NO_DOTENV"):
    try:
        from dotenv import load_dotenv

        load_dotenv(ROOT / ".env")
    except Exception:  # python-dotenv missing is fine on Vercel
        pass


def env(name: str, default: Optional[str] = None) -> Optional[str]:
    v = os.environ.get(name)
    if v is None or v.strip() == "":
        return default
    return v.strip()


def tz() -> ZoneInfo | timezone:
    try:
        return ZoneInfo(env("FRIZZ_TZ", "Asia/Kolkata"))
    except Exception:
        return timezone.utc


def now() -> datetime:
    return datetime.now(tz())


def now_ms() -> int:
    return int(datetime.now(timezone.utc).timestamp() * 1000)


# --------------------------------------------------------------------------- models
# Model IDs below were verified against GET /v1beta/models on the real API (Dec 2026).
# Order = priority: the hub always tries the first model on every key before it falls back to the next one.
# Deliberately NOT in the defaults: Gemma, 2.x, and "lite" models other than 3.5 Flash Lite (too weak).
# The lists are user-editable via GEMINI_TEXT_MODELS / GEMINI_LIVE_MODELS.
DEFAULT_TEXT_MODELS = (
    "gemini-3.5-flash-lite",
    "gemini-3.8-flash",
    "gemini-4-hydrogen",
    "gemini-3.6-flash",
    "gemini-3-flash-preview",  # the API lists "3 Flash" under this ID
)
DEFAULT_APP_MODELS = (  # generated apps (build_app): strongest first; each build is ONE call (+ at most one repair)
    "gemini-3.8-flash",
    "gemini-4-hydrogen",
    "gemini-3.6-flash",
    "gemini-3.5-flash-lite",
)
DEFAULT_LIVE_MODELS = (
    "gemini-4-live",
    "gemini-3.8-live",
    "gemini-3.1-flash-live-preview",  # the API has no "gemini-3-flash-live"; this is the 3.x Flash Live ID
)
# ~80% of the free-tier dashboard (3.5 Flash Lite 15 RPM / 500 RPD; the other text models 5 RPM / 20 RPD).
# Live models: no request caps (65K TPM only), so 0 = unlimited.
DEFAULT_MODEL_LIMITS = (
    "gemini-3.5-flash-lite:rpm=12,rpd=400;"
    "gemini-3.8-flash:rpm=4,rpd=16;"
    "gemini-4-hydrogen:rpm=4,rpd=16;"
    "gemini-3.6-flash:rpm=4,rpd=16;"
    "gemini-3-flash-preview:rpm=4,rpd=16;"
    "gemini-4-live:rpm=0,rpd=0,sessions_per_day=0;"
    "gemini-3.8-live:rpm=0,rpd=0,sessions_per_day=0;"
    "gemini-3.1-flash-live-preview:rpm=0,rpd=0,sessions_per_day=0"
)


def _clean_model(m: str) -> str:
    m = m.strip().strip("\"'")
    return m[len("models/"):] if m.startswith("models/") else m


def _model_list(list_env: str, single_env: str, defaults: tuple) -> list[str]:
    """GEMINI_*_MODELS (ordered, comma/space/semicolon separated) wins. Otherwise the legacy single
    GEMINI_*_MODEL becomes the first entry, followed by the defaults (minus duplicates)."""
    raw = env(list_env)
    if raw:
        items = [_clean_model(x) for x in re.split(r"[,;\s]+", raw)]
    else:
        single = env(single_env)
        items = ([_clean_model(single)] if single else []) + list(defaults)
    out: list[str] = []
    for m in items:
        if m and m not in out:
            out.append(m)
    return out or list(defaults)


def text_models() -> list[str]:
    return _model_list("GEMINI_TEXT_MODELS", "GEMINI_TEXT_MODEL", DEFAULT_TEXT_MODELS)


def live_models() -> list[str]:
    return _model_list("GEMINI_LIVE_MODELS", "GEMINI_LIVE_MODEL", DEFAULT_LIVE_MODELS)


def live_model() -> str:
    """The preferred (first) Live model. The model actually used is chosen per session by keypool."""
    return live_models()[0]


def text_model() -> str:
    """The preferred (first) text model. The model actually used is chosen per call by keypool."""
    return text_models()[0]


def app_models() -> list[str]:
    return _model_list("GEMINI_APP_MODELS", "GEMINI_APP_MODEL", DEFAULT_APP_MODELS)


# --------------------------------------------------------------------------- ephemeral token windows
# Gemini API reference (create auth token): expireTime and newSessionExpireTime must each be LESS THAN 20 HOURS in the
# future (defaults: 30 min and 60 s). The tablet holds one unused token, so the new-session window is hours, and
# expire_time = new_session window + the longest session we allow to start at the very end of it.
MAX_TOKEN_MIN = 20 * 60 - 5  # stay clear of the 20 h limit


def _int_env(name: str, default: int, lo: int, hi: int) -> int:
    try:
        v = int(float(env(name, str(default)) or default))
    except ValueError:
        v = default
    return max(lo, min(hi, v))


def token_windows() -> tuple[int, int]:
    """(new_session_window_s, expire_s) for ephemeral Live tokens (FRIZZ_TOKEN_NEW_SESSION_MIN default 240,
    FRIZZ_TOKEN_SESSION_MIN default 30), both below Google's 20 h maximum."""
    session = _int_env("FRIZZ_TOKEN_SESSION_MIN", 30, 5, 180)
    new_session = _int_env("FRIZZ_TOKEN_NEW_SESSION_MIN", 240, 1, MAX_TOKEN_MIN - session)
    return new_session * 60, (new_session + session) * 60
