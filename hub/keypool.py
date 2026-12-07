"""Gemini API key pool: spreads load over several keys, tracks usage and fails over on rate limits.

Keys come from env `GEMINI_API_KEYS` (comma separated) plus the legacy single `GEMINI_API_KEY`
(merged, de-duplicated). A key is identified everywhere (store, logs, API output) ONLY by
`key_id` = first 8 hex chars of sha256(key). The raw key is never stored or logged.

Gemini free-tier quotas are per (project, MODEL), so everything below is tracked per (key, model).
Selection order is: quality first (the preferred model), then keys (least utilised usable key for that
model), then models (only when NO key can serve the preferred model does the next model in the list get a turn).

Usage ledger (in the shared store, so it works across Vercel serverless instances; counters use
atomic INCR). `<m>` is a model id; the model-less keys are the legacy / key-wide scope:
  kp:<id>:<m>:m:<epoch-minute>  requests to that model in that minute     (TTL 120 s)
  kp:<id>:<m>:d:<YYYY-MM-DD>    requests to that model that day           (TTL 2 days)
  kp:<id>:<m>:s:<YYYY-MM-DD>    live sessions minted for that model/day   (TTL 2 days)
  kp:<id>:<m>:state             {last_used, consecutive_errors, cooldown_until, last_error, ...}  per (key, model)
  kp:<id>:state                 key-wide: {invalid, cooldown_until, last_error, ...}. An invalid-key error cools the
                                whole key across all models. (Without a model, other errors land here too.)
  kp:model:<m>:unavail          {until, reason}: model not found / unsupported -> skipped for 24 h for ALL keys
  kp:mint:<id>                  {model, at}: which Live model was last minted for that key (TTL 35 min), so
                                the tablet's POST /api/keys/report can omit `model`

"Day" means the America/Los_Angeles (Pacific) calendar day, because Google resets daily Gemini API
quotas at midnight Pacific time (not UTC and not the hub's FRIZZ_TZ).

Gemini rate limits are enforced per Google Cloud PROJECT, not per key, so extra keys only help when
each one was created in a different project.
"""
from __future__ import annotations

import asyncio
import contextvars
import hashlib
import time
import logging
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
KIND_MODEL = "model_unavailable"  # 404 / NOT_FOUND / "is not found" / "not supported": a model problem, not a key problem
FAILOVER_KINDS = (KIND_RATE, KIND_DAILY, KIND_INVALID, KIND_SERVER)  # key-related: try the next key
MODEL_UNAVAILABLE_S = 24 * 3600
MINT_TTL_S = 35 * 60  # a minted token lives ~30 min

log = logging.getLogger("frizz.keypool")

_CURRENT_KEY: contextvars.ContextVar[Optional[str]] = contextvars.ContextVar("frizz_gemini_key", default=None)


_TIMING: contextvars.ContextVar[Optional[dict]] = contextvars.ContextVar("frizz_keypool_timing", default=None)


def start_timing() -> dict:
    """Begin collecting timings for the current request (used for the Server-Timing header). The returned dict gets
    `pick_ms` = reading the ledger and choosing a key, `fn_ms` = the Gemini call itself, `after_ms` = the bookkeeping
    writes that follow a successful call."""
    d = {"fn_ms": 0.0, "pick_ms": 0.0, "after_ms": 0.0}
    _TIMING.set(d)
    return d


class AllKeysExhausted(RuntimeError):
    """No key can be used right now. `retry_after` = seconds until the soonest one is usable.
    `reason` is "rate" (cooling down / at a limit), "invalid" (every key rejected) or "model" (model unavailable)."""

    def __init__(self, message: str, retry_after: int = 0, reason: str = "rate"):
        super().__init__(message)
        self.retry_after = retry_after
        self.reason = reason


class ModelUnavailable(AllKeysExhausted):
    """The model itself is not usable (404 / not found / unsupported); it is skipped for 24 h for all keys."""

    def __init__(self, model: str, retry_after: int = MODEL_UNAVAILABLE_S):
        super().__init__(f"Gemini model {model} is unavailable (not found / not supported); "
                         f"it is skipped for now", retry_after, "model")
        self.model = model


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
    raw += re.split(r"[,\s]+", config.env("GEMINI_API_KEY") or "")  # tolerate "k1,k2" pasted into the single var
    raw += re.split(r"[,\s]+", config.env("GOOGLE_API_KEY") or "")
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
    """Default limits from GEMINI_KEY_LIMITS, e.g. `rpm=10,rpd=500,sessions_per_day=200` (0 = unlimited). Applies to
    every model without its own entry in GEMINI_MODEL_LIMITS (see limits_for)."""
    lim = dict(DEFAULT_LIMITS)
    lim.update(_parse_fields((config.env("GEMINI_KEY_LIMITS") or "").replace(";", ",")))
    return lim


def _parse_fields(text: str) -> dict[str, int]:
    out: dict[str, int] = {}
    for part in re.split(r"[,\s]+", text or ""):
        if "=" not in part:
            continue
        name, _, val = part.partition("=")
        name = _LIMIT_ALIASES.get(name.strip().lower())
        try:
            n = int(val.strip())
        except ValueError:
            continue
        if name and n >= 0:
            out[name] = n
    return out


_LIMIT_ALIASES = {"rpm": "rpm", "rpd": "rpd", "sessions_per_day": "sessions_per_day", "sessions": "sessions_per_day",
                  "spd": "sessions_per_day"}


def model_limits_table() -> dict[str, dict[str, int]]:
    """Per-model overrides: shipped defaults (config.DEFAULT_MODEL_LIMITS) merged field by field with the env var
    GEMINI_MODEL_LIMITS, e.g. `gemini-3.8-flash:rpm=4,rpd=16;gemini-4-live:rpm=0`. Models are separated by `;`."""
    table: dict[str, dict[str, int]] = {}
    for src in (config.DEFAULT_MODEL_LIMITS, config.env("GEMINI_MODEL_LIMITS") or ""):
        for entry in re.split(r"[;\n]+", src):
            name, sep, fields = entry.partition(":")
            name = config._clean_model(name)
            if sep and name:
                table.setdefault(name, {}).update(_parse_fields(fields))
    return table


def limits_for(model: Optional[str]) -> dict[str, int]:
    """Effective limits for a model: GEMINI_KEY_LIMITS defaults overridden by the model's own entry (0 = unlimited)."""
    lim = limits()
    if model:
        lim.update(model_limits_table().get(model, {}))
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
    kind: str  # rate_limit | daily_quota | invalid | server | model_unavailable | other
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
_MODEL_PHRASES = ("is not found", "not_found", "model not found", "no such model")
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
    if code == 404 or st == "NOT_FOUND" or any(p in low for p in _MODEL_PHRASES) or (
            "not supported" in low and "model" in low and ("generatecontent" in low or "bidi" in low or "listmodels" in low)):
        return ErrorInfo(KIND_MODEL, MODEL_UNAVAILABLE_S, "model not found / not supported")
    if any(p in low for p in _RATE_PHRASES):
        return rate()
    if (isinstance(code, int) and 500 <= code <= 599) or st in ("INTERNAL", "UNAVAILABLE", "DEADLINE_EXCEEDED") \
            or (code is None and _RE_5XX.search(text)):
        return ErrorInfo(KIND_SERVER, SERVER_COOLDOWN_S, "server error")
    return ErrorInfo(KIND_OTHER, 0, "")


# ----------------------------------------------------------------------------- ledger
def _mk(id_: str, what: str, model: Optional[str] = None) -> str:
    """Store key for key `id_`. With `model` it is the per-(key, model) record, without it the key-wide / legacy one."""
    return f"kp:{id_}:{model}:{what}" if model else f"kp:{id_}:{what}"


def _unavail_key(model: str) -> str:
    return f"kp:model:{model}:unavail"


def _mint_key(id_: str) -> str:
    return f"kp:mint:{id_}"


@dataclass
class KeyStatus:
    id: str
    model: Optional[str] = None   # None = the key-wide / legacy scope
    minute_used: int = 0
    day_used: int = 0
    sessions_used: int = 0
    state: dict = field(default_factory=dict)   # key-wide state (invalid flag, key-wide cooldown, last error)
    mstate: dict = field(default_factory=dict)  # per-(key, model) state
    limits: dict = field(default_factory=dict)
    cooldown_remaining: int = 0
    reason: Optional[str] = None  # why it is not selectable right now
    available_in: int = 0
    utilisation: float = 0.0
    last_used: float = 0.0

    @property
    def usable(self) -> bool:
        return self.reason is None


def _pct(used: int, limit: int) -> float:
    return used / limit if limit and limit > 0 else 0.0


def _num(v: Any) -> int:
    try:
        return int(v or 0)
    except (TypeError, ValueError):
        return 0


Scope = tuple  # (model | None, kind "text" | "session")


async def _load(now: datetime, scopes: list) -> tuple[dict, dict]:
    """Read the ledger for every configured key and every (model, kind) scope with ONE batched store call.
    Returns ({(model, kind): [KeyStatus per key]}, {model: seconds the model stays unavailable})."""
    ids = list(key_map())
    models = sorted({m for m, _ in scopes if m})
    distinct = list(dict.fromkeys(m for m, _ in scopes))
    minute = int(now.timestamp() // 60)
    day = pacific_day(now)
    keys: list[str] = [_mk(i, "state") for i in ids] + [_unavail_key(m) for m in models]
    for m in distinct:
        for i in ids:
            keys += [_mk(i, f"m:{minute}", m), _mk(i, f"d:{day}", m), _mk(i, f"s:{day}", m)]
            if m:
                keys.append(_mk(i, "state", m))
    vals = dict(zip(keys, await store_mod.get_store().get_many(keys))) if keys else {}
    ts = now.timestamp()
    to_midnight = seconds_to_pacific_midnight(now)
    unavail: dict[str, int] = {}
    for m in models:
        u = vals.get(_unavail_key(m))
        if isinstance(u, dict) and float(u.get("until") or 0) > ts:
            unavail[m] = int(math.ceil(float(u["until"]) - ts))
    out: dict = {}
    table = model_limits_table()
    for model, kind in scopes:
        lim = limits_for(model)
        if kind == "session" and model and model not in table:
            # Minting an ephemeral token is not a model request: a Live model without its own entry must not inherit
            # the default rpm/rpd (that would let unused prefetched tokens eat a request budget). Sessions/day stays.
            lim["rpm"] = lim["rpd"] = 0
        rows: list[KeyStatus] = []
        for i in ids:
            state = vals.get(_mk(i, "state"))
            state = state if isinstance(state, dict) else {}
            mstate = vals.get(_mk(i, "state", model)) if model else None
            mstate = mstate if isinstance(mstate, dict) else {}
            st = KeyStatus(id=i, model=model, minute_used=_num(vals.get(_mk(i, f"m:{minute}", model))),
                           day_used=_num(vals.get(_mk(i, f"d:{day}", model))),
                           sessions_used=_num(vals.get(_mk(i, f"s:{day}", model))),
                           state=state, mstate=mstate, limits=lim,
                           last_used=float((mstate if model else state).get("last_used") or 0))
            waits: list[tuple[str, int]] = []
            kcd = int(math.ceil(float(state.get("cooldown_until") or 0) - ts))
            st.cooldown_remaining = max(0, kcd)
            if kcd > 0:
                waits.append(("invalid" if state.get("invalid") else "cooldown", kcd))
            mcd = int(math.ceil(float(mstate.get("cooldown_until") or 0) - ts))
            if mcd > 0:
                waits.append(("cooldown", mcd))
                st.cooldown_remaining = max(st.cooldown_remaining, mcd)
            if model in unavail:
                waits.append(("model_unavailable", unavail[model]))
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
            rows.append(st)
        out[(model, kind)] = rows
    return out, unavail


async def snapshot(kind: str = "text", now: Optional[datetime] = None, model: Optional[str] = None) -> list[KeyStatus]:
    """Availability of every configured key for one model (None = the key-wide / legacy scope)."""
    now = now or _now()
    if not key_map():
        return []
    return (await _load(now, [(model, kind)]))[0][(model, kind)]


async def _get_state(id_: str, model: Optional[str] = None) -> dict:
    s = await store_mod.get_store().get(_mk(id_, "state", model))
    return s if isinstance(s, dict) else {}


async def _put_state(id_: str, state: dict, model: Optional[str] = None) -> None:
    await store_mod.get_store().set(_mk(id_, "state", model), state, ttl=14 * 86400)


def exhausted_error(statuses: list[KeyStatus]) -> AllKeysExhausted:
    wait = min((s.available_in for s in statuses if s.available_in), default=RATE_COOLDOWN_S)
    if statuses and all(s.reason == "invalid" for s in statuses):
        return AllKeysExhausted(
            f"All Gemini keys were rejected as invalid; check GEMINI_API_KEYS. Next retry in {wait} s", wait, "invalid")
    return AllKeysExhausted(f"All Gemini keys are rate limited; next available in {wait} s", wait)


def _combine_errors(errs: list[AllKeysExhausted]) -> AllKeysExhausted:
    """One error for 'every model failed'. Model-unavailable ones only matter if nothing else is going on."""
    keyerrs = [e for e in errs if not isinstance(e, ModelUnavailable)]
    if not keyerrs:
        wait = min((e.retry_after for e in errs), default=MODEL_UNAVAILABLE_S)
        names = ", ".join(e.model for e in errs if isinstance(e, ModelUnavailable))
        return AllKeysExhausted(f"No Gemini model is available ({names} not found / not supported); "
                                f"check GEMINI_TEXT_MODELS / GEMINI_LIVE_MODELS. Next retry in {wait} s", wait, "model")
    if all(e.reason == "invalid" for e in keyerrs):
        wait = min(e.retry_after for e in keyerrs)
        return AllKeysExhausted(
            f"All Gemini keys were rejected as invalid; check GEMINI_API_KEYS. Next retry in {wait} s", wait, "invalid")
    wait = min(e.retry_after for e in keyerrs if e.reason != "invalid") or RATE_COOLDOWN_S
    return AllKeysExhausted(f"All Gemini keys are rate limited; next available in {wait} s", wait)


async def mark_model_unavailable(model: str, message: str = "", now: Optional[datetime] = None) -> None:
    """A model that does not exist / is not supported is skipped for 24 h for ALL keys."""
    now = now or _now()
    await store_mod.get_store().set(
        _unavail_key(model), {"until": now.timestamp() + MODEL_UNAVAILABLE_S, "at": now.timestamp(),
                              "reason": scrub(message)[:200]}, ttl=MODEL_UNAVAILABLE_S)
    log.warning("Gemini model %r was not found / is not supported by the API: it is disabled for 24 h for all keys "
                "and the hub falls back to the next model. Fix the ID in GEMINI_TEXT_MODELS / GEMINI_LIVE_MODELS "
                "(list valid ids: GET https://generativelanguage.googleapis.com/v1beta/models). Error: %s",
                model, scrub(message)[:200])


async def _choose(kind: str, exclude: Optional[str], skip: set, now: datetime, model: Optional[str]):
    """Select the best usable key for `model` (one batched ledger read). Returns (status, write_ops): the ops that
    reserve one request in that model's counters; the caller runs them (possibly while the Gemini call is in flight)."""
    snaps, unavail = await _load(now, [(model, kind)])
    sts = snaps[(model, kind)]
    if model in unavail:
        raise ModelUnavailable(model, unavail[model])
    cand = [s for s in sts if s.usable and s.id not in skip]
    pref = [s for s in cand if s.id != exclude]
    pool = pref or cand
    if not pool:
        raise exhausted_error([s for s in sts if s.id not in skip] or sts)
    best = min(pool, key=lambda s: (s.utilisation, s.last_used))
    minute = int(now.timestamp() // 60)
    state = dict(best.mstate if model else best.state)
    state["last_used"] = now.timestamp()
    ops = [("incr", _mk(best.id, f"m:{minute}", model), 120),
           ("incr", _mk(best.id, f"d:{pacific_day(now)}", model), 2 * 86400),
           ("set", _mk(best.id, "state", model), state, 14 * 86400)]
    return best, ops


async def pick(kind: str = "text", exclude: Optional[str] = None, skip: Optional[set] = None,
               now: Optional[datetime] = None, model: Optional[str] = None) -> tuple[str, str]:
    """Choose the best usable key for `model` -> (key_id, raw_key). Reserves one request in that model's counters.

    Lowest utilisation (max of minute% / day%, plus sessions% for session mints) wins; ties go to the least
    recently used. `exclude` is a soft preference (the key is used if nothing else is usable); `skip` is hard.
    `model=None` is the legacy key-wide scope (GEMINI_KEY_LIMITS).
    """
    best, ops = await _choose(kind, exclude, skip or set(), now or _now(), model)
    await store_mod.get_store().batch(ops)
    return best.id, key_map()[best.id]


async def record_success(id_: str, kind: str = "text", now: Optional[datetime] = None,
                         model: Optional[str] = None, prior: Optional[KeyStatus] = None,
                         extra_ops: Optional[list] = None) -> None:
    """Book a successful call. `prior` = the ledger row `pick` chose from: when it shows no errors / cooldowns the
    state records need no reset and everything goes out as ONE batched write (plus `extra_ops`)."""
    now = now or _now()
    ops: list = list(extra_ops or [])
    if kind == "session":
        ops.append(("incr", _mk(id_, f"s:{pacific_day(now)}", model), 2 * 86400))
    clean = prior is not None and not any(
        (st.get("consecutive_errors") or st.get("cooldown_until") or st.get("invalid"))
        for st in (prior.state, prior.mstate))
    if ops:
        await store_mod.get_store().batch(ops)
    if clean:
        return
    if model:
        ms = await _get_state(id_, model)
        if ms.get("consecutive_errors") or ms.get("cooldown_until"):
            ms["consecutive_errors"] = 0
            ms["cooldown_until"] = 0
            await _put_state(id_, ms, model)
    state = await _get_state(id_)
    if state.get("consecutive_errors") or state.get("invalid") or state.get("cooldown_until"):
        state["consecutive_errors"] = 0
        state["invalid"] = False
        state["cooldown_until"] = 0
        await _put_state(id_, state)


async def record_error(id_: str, info: ErrorInfo, message: str, now: Optional[datetime] = None,
                       model: Optional[str] = None) -> dict:
    """Apply a classified error. An invalid-key error cools the WHOLE key (all models). Quota / rate / 5xx errors cool
    only the (key, model) pair when `model` is known; without a model they cool the whole key. Returns the key-wide state."""
    now = now or _now()
    ts = now.timestamp()
    cooldown = 0 if info.kind == KIND_MODEL else info.cooldown_s  # a missing model never cools a key
    state = await _get_state(id_)
    state["consecutive_errors"] = int(state.get("consecutive_errors") or 0) + 1
    state["last_error"] = scrub(message)[:300]
    state["last_error_at"] = ts
    state["last_error_kind"] = info.kind
    if info.kind == KIND_INVALID:
        state["invalid"] = True
    if cooldown and (model is None or info.kind == KIND_INVALID):
        state["cooldown_until"] = max(float(state.get("cooldown_until") or 0), ts + cooldown)
    await _put_state(id_, state)
    if model and info.kind != KIND_INVALID:
        ms = await _get_state(id_, model)
        ms["consecutive_errors"] = int(ms.get("consecutive_errors") or 0) + 1
        ms["last_error"] = state["last_error"]
        ms["last_error_at"] = ts
        ms["last_error_kind"] = info.kind
        if cooldown:
            ms["cooldown_until"] = max(float(ms.get("cooldown_until") or 0), ts + cooldown)
        await _put_state(id_, ms, model)
    return state


# ----------------------------------------------------------------------------- calling Gemini
async def _attempt(fn: Callable[[], Awaitable[Any]], *, kind: str, exclude: Optional[str], model: Optional[str],
                   strict: bool, max_keys: Optional[int] = None) -> tuple[Any, str]:
    """Run `fn` on the best key for `model`, failing over to the next key (at most once per configured key).

    Latency: the ledger is read once (1 round trip), the counter reservation is written WHILE `fn` runs, and the
    success bookkeeping (session counter + minted-model note) is a single batched write."""
    tried: set[str] = set()
    last: Optional[BaseException] = None
    timing = _TIMING.get()
    for _ in range(min(max_keys or 99, len(configured_keys()))):
        t_pick = time.perf_counter()
        best, ops = await _choose(kind, exclude, tried, _now(), model)  # AllKeysExhausted says when the next key is usable
        if timing is not None:
            timing["pick_ms"] += (time.perf_counter() - t_pick) * 1000
        kid, raw = best.id, key_map()[best.id]
        tried.add(kid)
        reserve = asyncio.ensure_future(store_mod.get_store().batch(ops))
        tok = _CURRENT_KEY.set(raw)
        t0 = time.perf_counter()
        try:
            result = await fn()
        except Exception as e:  # noqa: BLE001
            await _settle(reserve)
            info = classify(e)
            if info.kind == KIND_MODEL and names_model(e, model):
                await mark_model_unavailable(model, str(e))  # not the key's fault: no point trying other keys
                raise ModelUnavailable(model) from e
            await record_error(kid, info, str(e), model=model)
            if info.kind in FAILOVER_KINDS:
                last = e
                continue
            raise
        finally:
            _CURRENT_KEY.reset(tok)
            if timing is not None:
                timing["fn_ms"] += (time.perf_counter() - t0) * 1000
        t_after = time.perf_counter()
        await _settle(reserve)
        extra = []
        if kind == "session" and model:
            extra.append(("set", _mint_key(kid), {"model": model, "at": _now().timestamp()}, mint_ttl()))
        await record_success(kid, kind, model=model, prior=best, extra_ops=extra)
        if timing is not None:
            timing["after_ms"] += (time.perf_counter() - t_after) * 1000
        return result, kid
    assert last is not None
    sts = await snapshot(kind, model=model)
    if strict or not any(s.usable for s in sts):  # every key just failed: say when one is usable again
        raise exhausted_error(sts) from last
    raise last


async def _settle(task: "asyncio.Future") -> None:
    """The counter reservation is advisory bookkeeping: a failed write must not turn a successful call into an error."""
    try:
        await task
    except Exception as e:  # noqa: BLE001
        log.warning("ledger write failed: %s", scrub(f"{type(e).__name__}: {e}")[:200])


async def run(fn: Callable[[], Awaitable[Any]], *, kind: str = "text", exclude: Optional[str] = None,
              model: Optional[str] = None) -> tuple[Any, Optional[str]]:
    """Run `fn` (an async callable that talks to Gemini) with a pooled key. Returns (result, key_id).

    Inside `fn`, `gemini._api_key()` yields the selected key. On a rate-limit / invalid-key / 5xx error the
    key gets a cooldown and the call is retried with the next best key (at most once per configured key).
    With no keys configured `fn` runs anyway (and fails with its own "not set" error).
    `model` scopes counters / cooldowns to that (key, model) pair; None = the legacy key-wide scope.
    """
    if not configured_keys():
        return await fn(), None
    return await _attempt(fn, kind=kind, exclude=exclude, model=model, strict=False)


async def run_models(fn: Callable[[str], Awaitable[Any]], models: list[str], *, kind: str = "text",
                     exclude: Optional[str] = None, max_keys: Optional[int] = None) -> tuple[Any, Optional[str], str]:
    """Quality first, then keys, then models. Tries `models` in order; for each, every usable key (least utilised
    first). Only when no key can serve a model does the next model get a turn. `fn(model)` talks to Gemini.
    Returns (result, key_id, model). A model that is not found is skipped for 24 h for all keys."""
    models = [m for m in models if m] or [config.text_model()]
    if not configured_keys():
        return await fn(models[0]), None, models[0]
    errs: list[AllKeysExhausted] = []
    for m in models:
        try:
            result, kid = await _attempt(lambda: fn(m), kind=kind, exclude=exclude, model=m, strict=True, max_keys=max_keys)
        except AllKeysExhausted as e:  # includes ModelUnavailable
            errs.append(e)
            continue
        if m != models[0]:
            log.info("Gemini %s call served by fallback model %s (preferred %s had no usable key)", kind, m, models[0])
        return result, kid, m
    raise _combine_errors(errs)


async def call(fn: Callable[[], Awaitable[Any]], *, kind: str = "text", exclude: Optional[str] = None,
               model: Optional[str] = None) -> Any:
    """Like `run` but returns only the result."""
    return (await run(fn, kind=kind, exclude=exclude, model=model))[0]


# ----------------------------------------------------------------------------- minted-model record
def mint_ttl() -> int:
    """How long the minted-model note is kept: as long as the token can still be used (prefetched tokens live hours)."""
    return max(MINT_TTL_S, config.token_windows()[1] + 300)


async def note_minted(id_: Optional[str], model: str) -> None:
    """Remember which Live model a key just minted a token for, so the tablet need not send `model`."""
    if id_:
        await store_mod.get_store().set(_mint_key(id_), {"model": model, "at": _now().timestamp()}, ttl=mint_ttl())


async def minted_model(id_: str) -> Optional[str]:
    rec = await store_mod.get_store().get(_mint_key(id_))
    if isinstance(rec, dict) and rec.get("model") and _now().timestamp() - float(rec.get("at") or 0) <= mint_ttl():
        return str(rec["model"])
    return None


def names_model(err: Any, model: Optional[str]) -> bool:
    """True when the error text names `model` (a real model-not-found says "models/<id> is not found"). A bare 404 /
    NOT_FOUND that does not mention the model (wrong API version, token endpoint...) must not disable the model."""
    return bool(model) and model in str(getattr(err, "raw", None) or "") + " " + str(err)


def known_models() -> list[str]:
    return list(dict.fromkeys(config.text_models() + config.live_models()))


# ----------------------------------------------------------------------------- reports / status
async def report(id_: str, error: str, code: Optional[int] = None, model: Optional[str] = None) -> Optional[dict]:
    """The tablet reports a Live WebSocket failure for key `id_` (optionally with the `model` it was using; otherwise
    the model last minted for that key is used). None when the id is unknown."""
    if id_ not in key_map():
        return None
    known = known_models()
    m = config._clean_model(model) if model else None
    if m not in known:
        m = await minted_model(id_)
        if m not in known:
            m = None
    info = classify(error, code=code)
    if info.kind == KIND_MODEL and not names_model(error, m):
        # a 404 that does not name the model says nothing about the model: do not disable it, do not blame the key
        log.warning("Tablet reported a not-found error for key %s that does not name a known model: %s",
                    id_, scrub(error)[:200])
        info = ErrorInfo(KIND_OTHER, 0, "")
    elif info.kind == KIND_MODEL:
        await mark_model_unavailable(m, error)
        info = ErrorInfo(KIND_MODEL, MODEL_UNAVAILABLE_S, info.reason)
    else:
        await record_error(id_, info, error or f"reported error (code {code})", model=m)
    res = {"ok": True, "key_id": id_, "kind": info.kind, "cooldown_s": info.cooldown_s}
    if m:
        res["model"] = m
    return res


def _unit(used: int, limit: int) -> dict:
    return {"used": used, "limit": limit}


def model_status(s: KeyStatus, kind: str) -> dict:
    lim, ms = s.limits, s.mstate
    return {
        "model": s.model,
        "kind": "live" if kind == "session" else "text",
        "enabled": s.usable,
        "unavailable_reason": s.reason,
        "available_in_s": s.available_in,
        "minute": _unit(s.minute_used, lim.get("rpm", 0)),
        "day": _unit(s.day_used, lim.get("rpd", 0)),
        "sessions_today": _unit(s.sessions_used, lim.get("sessions_per_day", 0)),
        "utilisation": round(s.utilisation, 3),
        "cooldown_remaining_s": s.cooldown_remaining,
        "consecutive_errors": int(ms.get("consecutive_errors") or 0),
        "last_used": ms.get("last_used"),
        "last_error": ms.get("last_error"),
        "last_error_at": ms.get("last_error_at"),
    }


def combine(legacy: KeyStatus, per_model: list[KeyStatus], reference: Optional[list[KeyStatus]] = None) -> KeyStatus:
    """Key-level view: usage summed over all models and the key-wide state. The key counts as usable only if the
    key-wide scope is usable AND it can serve the `reference` models (the preferred text and Live model that are not
    flagged unavailable); a key that can only serve fallback models is reported as not enabled (see models[] for those)."""
    seen: dict[str, KeyStatus] = {}
    for s in per_model:
        seen.setdefault(s.model, s)
    models = list(seen.values())
    out = KeyStatus(id=legacy.id, state=legacy.state, limits=legacy.limits,
                    minute_used=legacy.minute_used + sum(s.minute_used for s in models),
                    day_used=legacy.day_used + sum(s.day_used for s in models),
                    sessions_used=legacy.sessions_used + sum(s.sessions_used for s in models),
                    cooldown_remaining=legacy.cooldown_remaining, reason=legacy.reason, available_in=legacy.available_in,
                    last_used=max([legacy.last_used] + [s.last_used for s in models]),
                    utilisation=max([legacy.utilisation] + [s.utilisation for s in models]))
    if out.reason is None:
        bad = [s for s in (reference or []) if not s.usable]
        if bad:
            out.reason, out.available_in = bad[0].reason, bad[0].available_in
    return out


def public_status(s: KeyStatus, models: Optional[list] = None) -> dict:
    lim = s.limits
    st = s.state
    d = {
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
        "last_used": st.get("last_used") or (s.last_used or None),
        "last_error": st.get("last_error"),
        "last_error_at": st.get("last_error_at"),
        "invalid": bool(st.get("invalid")),
    }
    if models is not None:
        d["models"] = models
    return d


def summarise(statuses: list[KeyStatus]) -> dict:
    usable = [s for s in statuses if s.usable]
    waits = [s.available_in for s in statuses if not s.usable and s.available_in]
    invalid = [s for s in statuses if s.state.get("invalid") and s.cooldown_remaining > 0]
    return {
        "total": len(statuses),
        "available": len(usable),
        "in_cooldown": sum(1 for s in statuses if not s.usable and s not in invalid),
        "invalid": len(invalid),
        "next_available_in_s": 0 if usable or not statuses else (min(waits) if waits else 0),
    }


async def overview(now: Optional[datetime] = None) -> dict:
    """Everything /api/keys and /api/health need, from ONE batched ledger read."""
    now = now or _now()
    text, live = config.text_models(), config.live_models()
    scopes: list[Scope] = [(None, "session")] + [(m, "text") for m in text] + [(m, "session") for m in live]
    scopes = list(dict.fromkeys(scopes))
    snaps, unavail = await _load(now, scopes) if key_map() else ({sc: [] for sc in scopes}, {})
    legacy = snaps[(None, "session")]
    refs: list[Scope] = []  # preferred text + live model that is not flagged unavailable
    for group in ([(m, "text") for m in text], [(m, "session") for m in live]):
        refs.append(next((sc for sc in group if sc[0] not in unavail), group[0]))
    keys, key_rows = [], []
    for n, base in enumerate(legacy):
        rows = [(snaps[sc][n], sc[1]) for sc in scopes if sc[0]]
        comb = combine(base, [r for r, _ in rows], [snaps[sc][n] for sc in refs])
        key_rows.append(comb)
        keys.append(public_status(comb, [model_status(r, k) for r, k in rows]))
    models, active = [], {"text": None, "live": None}
    for sc in scopes:
        m, kind = sc
        if not m:
            continue
        label = "live" if kind == "session" else "text"
        rows = snaps[sc]
        avail = sum(1 for r in rows if r.usable)
        reason = None
        if avail == 0:
            if m in unavail:
                reason = "model_unavailable"
            elif not rows:
                reason = "no_keys"
            elif all(r.reason == "invalid" for r in rows):
                reason = "invalid"
            else:
                reason = min(rows, key=lambda r: r.available_in).reason
        entry = {"model": m, "kind": label, "available_keys": avail, "unavailable_reason": reason,
                 "available_in_s": 0 if avail or not rows else min(r.available_in for r in rows),
                 "unavailable_for_s": unavail.get(m), "limits": limits_for(m), "active": False}
        if avail and active[label] is None:
            active[label] = m
            entry["active"] = True
        models.append(entry)
    if not key_map():  # nothing to ration: report the preferred model
        active = {"text": text[0], "live": live[0]}
    return {"keys": keys, "key_rows": key_rows, "models": models, "active": active}


async def active_models(now: Optional[datetime] = None) -> dict:
    """{"text": model|None, "live": model|None}: the model each kind of call would use right now."""
    return (await overview(now))["active"]


async def keys_summary(now: Optional[datetime] = None) -> dict:
    return summarise((await overview(now))["key_rows"])


async def keys_report(kind: str = "session") -> dict:
    ov = await overview()
    return {
        "keys": ov["keys"],
        "models": ov["models"],
        "active_models": ov["active"],
        "summary": summarise(ov["key_rows"]),
        "limits": limits(),
        "limits_note": "`limits` is the default per-key budget (GEMINI_KEY_LIMITS) used for models without their own "
                       "entry; per-model limits (GEMINI_MODEL_LIMITS) are in `models[].limits`. They are the hub's own "
                       "budget (~80% of the free tier): check AI Studio's rate limit page for the real numbers.",
        "day_timezone": PACIFIC_NAME,
        "day": pacific_day(),
    }
