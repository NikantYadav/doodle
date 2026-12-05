"""Environment-driven settings. Everything is read lazily so tests can monkeypatch os.environ."""
from __future__ import annotations

import os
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


# Model defaults were verified against the Gemini API docs in Dec 2026.
def live_model() -> str:
    return env("GEMINI_LIVE_MODEL", "gemini-4-live")


def text_model() -> str:
    return env("GEMINI_TEXT_MODEL", "gemini-4-hydrogen")
