"""Gemini API key pool: spreads load over several keys, tracks usage and fails over on rate limits.

Keys come from env `GEMINI_API_KEYS` (comma separated) plus the legacy single `GEMINI_API_KEY`
(merged, de-duplicated). A key is identified everywhere (store, logs, API output) ONLY by
`key_id` = first 8 hex chars of sha256(key). The raw key is never stored or logged.

Usage ledger (in the shared store, so it works across Vercel serverless instances; counters use
atomic INCR):
  kp:<id>:m:<epoch-minute>   requests in that minute        (TTL 120 s)
  kp:<id>:d:<YYYY-MM-DD>     requests that day              (TTL 2 days)
  kp:<id>:s:<YYYY-MM-DD>     live sessions minted that day  (TTL 2 days)
  kp:<id>:state              {last_used, consecutive_errors, cooldown_until, last_error, invalid, ...}

"Day" means the America/Los_Angeles (Pacific) calendar day, because Google resets daily Gemini API
quotas at midnight Pacific time (not UTC and not the hub's FRIZZ_TZ).

Gemini rate limits are enforced per Google Cloud PROJECT, not per key, so extra keys only help when
each one was created in a different project.
"""
from __future__ import annotations

import contextvars
import hashlib
import math
import re
from dataclasses import dataclass, field
from datetime import date, datetime, time as dtime, timedelta, timezone
from typing import Any, Awaitable, Callable, Optional
from zoneinfo import ZoneInfo

import config
import store as store_mod

# ----------------------------------------------------------------------------- constants
DEFAULT_LIMITS = {"rpm": 10, "rpd": 250, "sessions_per_day": 100}  # conservative; 0 = unlimited
RATE_COOLDOWN_S = 60
INVALID_COOLDOWN_S = 6 * 3600
SERVER_COOLDOWN_S = 15
PACIFIC_NAME = "America/Los_Angeles"

KIND_RATE = "rate_limit"
KIND_DAILY = "daily_quota"
KIND_INVALID = "invalid"
KIND_SERVER = "server"
KIND_OTHER = "other"
FAILOVER_KINDS = (KIND_RATE, KIND_DAILY, KIND_INVALID, KIND_SERVER)

_CURRENT_KEY: contextvars.ContextVar[Optional[str]] = contextvars.ContextVar("frizz_gemini_key", default=None)


class AllKeysExhausted(RuntimeError):
    """No key can be used right now. `retry_after` = seconds until the soonest one is usable."""

    def __init__(self, message: str, retry_after: int = 0):
        super().__init__(message)
        self.retry_after = retry_after


# ----------------------------------------------------------------------------- time helpers
def _now() -> datetime:
    """Aware UTC 'now'. Tests monkeypatch this."""
    return datetime.now(timezone.utc)


def _pacific() -> Any:
    try:
        return ZoneInfo(PACIFIC_NAME)
    except Exception:  # tzdata missing: fixed PST is closer than UTC
        return timezone(timedelta(hours=-8))


def pacific_day(now: Optional[datetime] = None) -> str:
    return (now or _now()).astimezone(_pacific()).date().isoformat()


def next_pacific_midnight(now: Optional[datetime] = None) -> datetime:
    now = now or _now()
    tz = _pacific()
    nxt: date = now.astimezone(tz).date() + timedelta(days=1)
    return datetime.combine(nxt, dtime(0, 0), tzinfo=tz)  # wall-clock midnight, DST-correct


def seconds_to_pacific_midnight(now: Optional[datetime] = None) -> int:
    now = now or _now()
    return max(1, math.ceil((next_pacific_midnight(now) - now).total_seconds()))


# ----------------------------------------------------------------------------- config
def key_id(key: str) -> str:
    return hashlib.sha256(key.encode("utf-8")).hexdigest()[:8]


def configured_keys() -> list[str]:
    """GEMINI_API_KEYS (comma/space/newline separated) + GEMINI_API_KEY (+ GOOGLE_API_KEY), de-duplicated, ordered."""
    raw: list[str] = []
    multi = config.env("GEMINI_API_KEYS") or ""
    raw += re.split(r"[,\s]+", multi)
    raw.append(config.env("GEMINI_API_KEY") or "")
    raw.append(config.env("GOOGLE_API_KEY") or "")
    out: list[str] = []
    for k in raw:
        k = k.strip().strip("\"'")
        if k and k not in out:
            out.append(k)
    return out


def key_map() -> dict[str, str]:
    """id -> raw key (internal use only; never serialise)."""
    return {key_id(k): k for k in configured_keys()}


def limits() -> dict[str, int]:
    """Per-key limits from GEMINI_KEY_LIMITS, e.g. `rpm=10,rpd=500,sessions_per_day=200` (0 = unlimited)."""
    lim = dict(DEFAULT_LIMITS)
    aliases = {"rpm": "rpm", "rpd": "rpd", "sessions_per_day": "sessions_per_day", "sessions": "sessions_per_day",
               "spd": "sessions_per_day"}
    for part in re.split(r"[,\s;]+", config.env("GEMINI_KEY_LIMITS") or ""):
        if "=" not in part:
            continue
        name, _, val = part.partition("=")
        name = aliases.get(name.strip().lower())
        try:
            n = int(val.strip())
        except ValueError:
            continue
        if name and n >= 0:
            lim[name] = n
    return lim


def current_key() -> Optional[str]:
    """The raw key chosen for the Gemini call currently running inside `run()` (None outside)."""
    return _CURRENT_KEY.get()


# ----------------------------------------------------------------------------- scrubbing
_KEY_RE = re.compile(r"AIza[0-9A-Za-z_\-]{20,}")


def scrub(text: Any) -> str:
    """Replace any raw key (configured ones, or anything key-shaped) with its short id / a placeholder."""
    s = str(text)
    for k in configured_keys():
        if k and k in s:
            s = s.replace(k, f"key:{key_id(k)}")
    return _KEY_RE.sub("[redacted-key]", s)


# ----------------------------------------------------------------------------- error classification
@dataclass
class ErrorInfo:
    kind: str  # rate_limit | daily_quota | invalid | server | other
    cooldown_s: int = 0
    reason: str = ""


_RE_429 = re.compile(r"(?<!\d)429(?!\d)")
_RE_AUTH = re.compile(r"(?<!\d)40[13](?!\d)")
_RE_5XX = re.compile(r"(?<!\d)5\d\d(?!\d)")
_RE_RETRY_TEXT = re.compile(r"retry(?:\s+\w+)?\s+in\s+([\d.]+)\s*s", re.I)
_INVALID_PHRASES = (
    "api key not valid", "api_key_invalid", "invalid api key", "api key invalid", "api key is invalid",
    "api key expired", "permission_denied", "permission denied", "unauthenticated", "api key not found",
    "api key was reported as leaked",
)
_RATE_PHRASES = ("resource_exhausted", "resource exhausted", "quota", "rate limit", "rate-limit", "ratelimit",
                 "too many requests")
_DAILY_PHRASES = ("per day", "perday", "per_day", "daily", "requests_per_day", "per-day")


def _walk(o: Any, out: dict) -> None:
    """Collect retryDelay / quotaId / quotaMetric values anywhere in the (nested) error details."""
    if isinstance(o, dict):
        for k, v in o.items():
            if k == "retryDelay" and isinstance(v, (str, int, float)):
                out.setdefault("retry", []).append(v)
            elif k in ("quotaId", "quotaMetric") and isinstance(v, str):
                out.setdefault("quota", []).append(v)
            else:
                _walk(v, out)
    elif isinstance(o, list):
        for v in o:
            _walk(v, out)


def _parse_delay(v: Any) -> Optional[float]:
    if isinstance(v, (int, float)):
        return float(v)
    m = re.match(r"^\s*([\d.]+)\s*(ms|s)?\s*$", str(v))
    if not m:
        return None
    n = float(m.group(1))
    return n / 1000 if m.group(2) == "ms" else n


def classify(err: Any, code: Optional[int] = None, now: Optional[datetime] = None) -> ErrorInfo:
    """Classify a Gemini/Live failure (exception, or plain text from the tablet) into a cooldown decision."""
    status = None
    details: Any = None
    if isinstance(err, BaseException):
        c = getattr(err, "code", None)
        if code is None and isinstance(c, int):
            code = c
        status = getattr(err, "status", None)
        details = getattr(err, "details", None)
        text = " ".join(str(x) for x in (getattr(err, "raw", None), getattr(err, "message", None), err) if x)
    else:
        text = str(err or "")
    low = text.lower()
    st = (str(status) if status else "").upper()
    found: dict = {}
    _walk(details, found)
    quota_ids = " ".join(found.get("quota", [])).lower()

    def rate() -> ErrorInfo:
        if any(p in low for p in _DAILY_PHRASES) or "perday" in quota_ids or "per_day" in quota_ids:
            return ErrorInfo(KIND_DAILY, seconds_to_pacific_midnight(now), "daily quota exhausted")
        delay: Optional[float] = None
        for v in found.get("retry", []):
            delay = _parse_delay(v)
            if delay is not None:
                break
        if delay is None:
            m = _RE_RETRY_TEXT.search(text) or re.search(r'retryDelay"?\s*[:=]\s*"?([\d.]+)s', text)
            if m:
                delay = float(m.group(1))
        cd = max(1, math.ceil(delay)) if delay else RATE_COOLDOWN_S
        return ErrorInfo(KIND_RATE, cd, "rate limited")

    if code == 429 or st == "RESOURCE_EXHAUSTED" or "resource_exhausted" in low or _RE_429.search(text):
        return rate()
    if code in (401, 403) or st in ("UNAUTHENTICATED", "PERMISSION_DENIED") or any(p in low for p in _INVALID_PHRASES) \
            or (code is None and _RE_AUTH.search(text)):
        return ErrorInfo(KIND_INVALID, INVALID_COOLDOWN_S, "API key rejected")
    if any(p in low for p in _RATE_PHRASES):
        return rate()
    if (isinstance(code, int) and 500 <= code <= 599) or st in ("INTERNAL", "UNAVAILABLE", "DEADLINE_EXCEEDED") \
            or (code is None and _RE_5XX.search(text)):
        return ErrorInfo(KIND_SERVER, SERVER_COOLDOWN_S, "server error")
    return ErrorInfo(KIND_OTHER, 0, "")


# ----------------------------------------------------------------------------- ledger
def _mk(id_: str, what: str) -> str:
    return f"kp:{id_}:{what}"


@dataclass
class KeyStatus:
    id: str
    minute_used: int = 0
    day_used: int = 0
    sessions_used: int = 0
    state: dict = field(default_factory=dict)
    limits: dict = field(default_factory=dict)
    cooldown_remaining: int = 0
    reason: Optional[str] = None  # why it is not selectable right now
    available_in: int = 0
    utilisation: float = 0.0

    @property
    def usable(self) -> bool:
        return self.reason is None


def _pct(used: int, limit: int) -> float:
    return used / limit if limit and limit > 0 else 0.0


async def snapshot(kind: str = "text", now: Optional[datetime] = None) -> list[KeyStatus]:
    """Read the ledger for every configured key (one batched store call) and compute availability."""
    now = now or _now()
    ids = list(key_map())
    if not ids:
        return []
    lim = limits()
    minute = int(now.timestamp() // 60)
    day = pacific_day(now)
    keys: list[str] = []
    for i in ids:
        keys += [_mk(i, f"m:{minute}"), _mk(i, f"d:{day}"), _mk(i, f"s:{day}"), _mk(i, "state")]
    vals = await store_mod.get_store().get_many(keys)
    out: list[KeyStatus] = []
    ts = now.timestamp()
    for n, i in enumerate(ids):
        mu, du, su, state = vals[n * 4: n * 4 + 4]
        st = KeyStatus(id=i, minute_used=int(mu or 0), day_used=int(du or 0), sessions_used=int(su or 0),
                       state=state if isinstance(state, dict) else {}, limits=lim)
        cd = int(math.ceil(float(st.state.get("cooldown_until") or 0) - ts))
        st.cooldown_remaining = max(0, cd)
        waits: list[tuple[str, int]] = []
        if st.cooldown_remaining > 0:
            waits.append(("invalid" if st.state.get("invalid") else "cooldown", st.cooldown_remaining))
        to_midnight = seconds_to_pacific_midnight(now)
        if lim["rpm"] and st.minute_used >= lim["rpm"]:
            waits.append(("minute_limit", max(1, 60 - int(ts % 60))))
        if lim["rpd"] and st.day_used >= lim["rpd"]:
            waits.append(("day_limit", to_midnight))
        if kind == "session" and lim["sessions_per_day"] and st.sessions_used >= lim["sessions_per_day"]:
            waits.append(("sessions_limit", to_midnight))
        if waits:
            st.available_in = max(w[1] for w in waits)
            st.reason = "invalid" if any(w[0] == "invalid" for w in waits) else max(waits, key=lambda w: w[1])[0]
        parts = [_pct(st.minute_used, lim["rpm"]), _pct(st.day_used, lim["rpd"])]
        if kind == "session":
            parts.append(_pct(st.sessions_used, lim["sessions_per_day"]))
        st.utilisation = max(parts)
        out.append(st)
    return out


async def _get_state(id_: str) -> dict:
    s = await store_mod.get_store().get(_mk(id_, "state"))
    return s if isinstance(s, dict) else {}


async def _put_state(id_: str, state: dict) -> None:
    await store_mod.get_store().set(_mk(id_, "state"), state, ttl=14 * 86400)


def exhausted_error(statuses: list[KeyStatus]) -> AllKeysExhausted:
    wait = min((s.available_in for s in statuses if s.available_in), default=RATE_COOLDOWN_S)
    if statuses and all(s.reason == "invalid" for s in statuses):
        return AllKeysExhausted(
            f"All Gemini keys were rejected as invalid; check GEMINI_API_KEYS. Next retry in {wait} s", wait)
    return AllKeysExhausted(f"All Gemini keys are rate limited; next available in {wait} s", wait)


async def pick(kind: str = "text", exclude: Optional[str] = None, skip: Optional[set] = None,
               now: Optional[datetime] = None) -> tuple[str, str]:
    """Choose the best usable key -> (key_id, raw_key). Reserves one request in the minute/day counters.

    Lowest utilisation (max of minute% / day%, plus sessions% for session mints) wins; ties go to the least
    recently used. `exclude` is a soft preference (the key is used if nothing else is usable); `skip` is hard.
    """
    now = now or _now()
    skip = skip or set()
    sts = await snapshot(kind, now)
    cand = [s for s in sts if s.usable and s.id not in skip]
    pref = [s for s in cand if s.id != exclude]
    pool = pref or cand
    if not pool:
        raise exhausted_error([s for s in sts if s.id not in skip] or sts)
    best = min(pool, key=lambda s: (s.utilisation, float(s.state.get("last_used") or 0)))
    store = store_mod.get_store()
    minute = int(now.timestamp() // 60)
    await store.incr(_mk(best.id, f"m:{minute}"), ttl=120)
    await store.incr(_mk(best.id, f"d:{pacific_day(now)}"), ttl=2 * 86400)
    state = dict(best.state)
    state["last_used"] = now.timestamp()
    await _put_state(best.id, state)
    return best.id, key_map()[best.id]


async def record_success(id_: str, kind: str = "text", now: Optional[datetime] = None) -> None:
    now = now or _now()
    if kind == "session":
        await store_mod.get_store().incr(_mk(id_, f"s:{pacific_day(now)}"), ttl=2 * 86400)
    state = await _get_state(id_)
    if state.get("consecutive_errors") or state.get("invalid") or state.get("cooldown_until"):
        state["consecutive_errors"] = 0
        state["invalid"] = False
        state["cooldown_until"] = 0
        await _put_state(id_, state)


async def record_error(id_: str, info: ErrorInfo, message: str, now: Optional[datetime] = None) -> dict:
    """Apply a classified error to a key's state (cooldown / invalid flag). Returns the new state."""
    now = now or _now()
    state = await _get_state(id_)
    state["consecutive_errors"] = int(state.get("consecutive_errors") or 0) + 1
    state["last_error"] = scrub(message)[:300]
    state["last_error_at"] = now.timestamp()
    state["last_error_kind"] = info.kind
    if info.kind == KIND_INVALID:
        state["invalid"] = True
    if info.cooldown_s:
        state["cooldown_until"] = max(float(state.get("cooldown_until") or 0), now.timestamp() + info.cooldown_s)
    await _put_state(id_, state)
    return state


# ----------------------------------------------------------------------------- calling Gemini
async def run(fn: Callable[[], Awaitable[Any]], *, kind: str = "text", exclude: Optional[str] = None) -> tuple[Any, Optional[str]]:
    """Run `fn` (an async callable that talks to Gemini) with a pooled key. Returns (result, key_id).

    Inside `fn`, `gemini._api_key()` yields the selected key. On a rate-limit / invalid-key / 5xx error the
    key gets a cooldown and the call is retried with the next best key (at most once per configured key).
    With no keys configured `fn` runs anyway (and fails with its own "not set" error).
    """
    n = len(configured_keys())
    if n == 0:
        return await fn(), None
    tried: set[str] = set()
    last: Optional[BaseException] = None
    for _ in range(n):
        kid, raw = await pick(kind, exclude, tried)  # AllKeysExhausted says when the next key is usable
        tried.add(kid)
        tok = _CURRENT_KEY.set(raw)
        try:
            result = await fn()
        except Exception as e:  # noqa: BLE001
            info = classify(e)
            await record_error(kid, info, str(e))
            if info.kind in FAILOVER_KINDS:
                last = e
                continue
            raise
        finally:
            _CURRENT_KEY.reset(tok)
        await record_success(kid, kind)
        return result, kid
    assert last is not None
    raise last


async def call(fn: Callable[[], Awaitable[Any]], *, kind: str = "text", exclude: Optional[str] = None) -> Any:
    """Like `run` but returns only the result."""
    return (await run(fn, kind=kind, exclude=exclude))[0]


# ----------------------------------------------------------------------------- reports / status
async def report(id_: str, error: str, code: Optional[int] = None) -> Optional[dict]:
    """The tablet reports a Live WebSocket failure for key `id_`. None when the id is unknown."""
    if id_ not in key_map():
        return None
    info = classify(error, code=code)
    await record_error(id_, info, error or f"reported error (code {code})")
    return {"ok": True, "key_id": id_, "kind": info.kind, "cooldown_s": info.cooldown_s}


def public_status(s: KeyStatus) -> dict:
    lim = s.limits
    st = s.state
    return {
        "id": s.id,
        "enabled": s.usable,
        "unavailable_reason": s.reason,
        "available_in_s": s.available_in,
        "minute": {"used": s.minute_used, "limit": lim.get("rpm", 0)},
        "day": {"used": s.day_used, "limit": lim.get("rpd", 0)},
        "sessions_today": {"used": s.sessions_used, "limit": lim.get("sessions_per_day", 0)},
        "utilisation": round(s.utilisation, 3),
        "cooldown_remaining_s": s.cooldown_remaining,
        "consecutive_errors": int(st.get("consecutive_errors") or 0),
        "last_used": st.get("last_used"),
        "last_error": st.get("last_error"),
        "last_error_at": st.get("last_error_at"),
        "invalid": bool(st.get("invalid")),
    }


def summarise(statuses: list[KeyStatus]) -> dict:
    usable = [s for s in statuses if s.usable]
    waits = [s.available_in for s in statuses if not s.usable and s.available_in]
    return {
        "total": len(statuses),
        "available": len(usable),
        "in_cooldown": sum(1 for s in statuses if s.cooldown_remaining > 0 and not s.state.get("invalid")),
        "invalid": sum(1 for s in statuses if s.state.get("invalid") and s.cooldown_remaining > 0),
        "next_available_in_s": 0 if usable or not statuses else (min(waits) if waits else 0),
    }


async def keys_report(kind: str = "session") -> dict:
    sts = await snapshot(kind)
    return {
        "keys": [public_status(s) for s in sts],
        "summary": summarise(sts),
        "limits": limits(),
        "limits_note": "Per-key limits are the hub's own conservative budget (GEMINI_KEY_LIMITS); check AI Studio's "
                       "rate limit page for the real numbers.",
        "day_timezone": PACIFIC_NAME,
        "day": pacific_day(),
    }
