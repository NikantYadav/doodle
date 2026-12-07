"""Gemini helpers: ephemeral Live tokens + plain text/JSON generation (with optional search grounding)."""
from __future__ import annotations

import asyncio
import datetime as dt
import json
import re
import weakref
from typing import Any, Optional

import config
import keypool
import util


class GeminiError(RuntimeError):
    """A failed Gemini call. Carries the structured fields of the SDK error (when there were any) so that
    keypool can classify it (429 / quota / invalid key / 5xx) without parsing a truncated message."""

    def __init__(self, message: str = "", *, code: Optional[int] = None, status: Optional[str] = None,
                 details: Any = None, raw: str = ""):
        super().__init__(message)
        self.code = code
        self.status = status
        self.details = details
        self.raw = raw


def _wrap(e: BaseException, prefix: str = "") -> GeminiError:
    """Turn an SDK/network exception into a GeminiError (keys scrubbed from the message)."""
    code = getattr(e, "code", None)
    return GeminiError(
        keypool.scrub(f"{prefix}{type(e).__name__}: {str(e)[:300]}"),
        code=code if isinstance(code, int) else None,
        status=getattr(e, "status", None),
        details=getattr(e, "details", None),
        raw=keypool.scrub(str(e))[:4000],
    )


def _api_key() -> str:
    """The key chosen by keypool for the running call, else the first configured key."""
    k = keypool.current_key()
    if not k:
        keys = keypool.configured_keys()
        k = keys[0] if keys else None
    if not k:
        raise GeminiError("GEMINI_API_KEY is not set on the hub")
    return k


# --------------------------------------------------------------------------- clients
_SDK_CLIENTS: dict[tuple, tuple] = {}  # (id(loop), key, version) -> (weakref(loop), client)


def _sdk_client(api_version: Optional[str] = None):
    """google-genai client for TEXT generation. Cached per (event loop, key, api version): the SDK client owns an
    HTTP pool bound to the loop that first used it, so it is reused only on that loop."""
    key = _api_key()
    try:
        loop = asyncio.get_running_loop()
    except RuntimeError:
        loop = None
    ck = (id(loop), key, api_version)
    ent = _SDK_CLIENTS.get(ck)
    if ent is not None and loop is not None and ent[0]() is loop and not loop.is_closed():
        return ent[1]
    from google import genai  # slow import: only text generation needs it, never GET /api/session
    from google.genai import types

    opts = types.HttpOptions(api_version=api_version) if api_version else None
    c = genai.Client(api_key=key, http_options=opts)
    if loop is not None:
        for k in [k for k, (ref, _c) in _SDK_CLIENTS.items() if ref() is None or ref().is_closed()]:
            _SDK_CLIENTS.pop(k, None)
        _SDK_CLIENTS[ck] = (weakref.ref(loop), c)
    return c


class _RestError(Exception):
    """Error from a direct REST call, shaped like the SDK's APIError (code/status/details) so keypool.classify works."""

    def __init__(self, message: str, code: Optional[int] = None, status: Optional[str] = None, details: Any = None,
                 transient: bool = False):
        super().__init__(message)
        self.code, self.status, self.details, self.message, self.transient = code, status, details, message, transient


def _iso(v: Any) -> Any:
    if isinstance(v, dt.datetime):
        return v.astimezone(dt.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    return v


class _RestTokens:
    """auth_tokens.create over plain HTTPS (same request body the SDK builds; verified field by field). Skips the
    ~0.3 s google-genai import on cold starts and reuses the shared keep-alive connection."""

    def __init__(self, api_version: str, key: str):
        self.ver, self.key = api_version, key

    @staticmethod
    def body(cfg: dict) -> dict:
        body: dict[str, Any] = {"uses": cfg.get("uses", 1), "expireTime": _iso(cfg["expire_time"]),
                                "newSessionExpireTime": _iso(cfg["new_session_expire_time"])}
        lc = cfg.get("live_connect_constraints")
        if lc:
            setup: dict[str, Any] = {"model": lc["model"] if str(lc["model"]).startswith("models/") else f"models/{lc['model']}"}
            mask = ["model"]
            mods = (lc.get("config") or {}).get("response_modalities")
            if mods:
                setup["generationConfig"] = {"responseModalities": list(mods)}
                mask.append("generationConfig.responseModalities")
            body["bidiGenerateContentSetup"] = setup
            if cfg.get("lock_additional_fields") is not None and not cfg["lock_additional_fields"]:
                body["fieldMask"] = ",".join(mask)  # lock only these; the rest of the setup stays client-supplied
        return body

    async def create(self, config: dict):
        url = f"https://generativelanguage.googleapis.com/{self.ver}/auth_tokens"
        try:
            async with util.http_client() as c:
                r = await c.post(url, json=self.body(config), headers={"x-goog-api-key": self.key}, timeout=15.0)
        except Exception as e:  # noqa: BLE001  - never put the URL/headers in the message
            raise _RestError(f"network error: {type(e).__name__}", transient=True) from None
        try:
            data = r.json()
        except Exception:
            data = {}
        if r.status_code >= 400:
            err = data.get("error") if isinstance(data, dict) else None
            err = err if isinstance(err, dict) else {}
            code = err.get("code") if isinstance(err.get("code"), int) else r.status_code
            raise _RestError(f"{code} {err.get('status') or ''}. {json.dumps(data)[:1500]}", code, err.get("status"),
                             err.get("details"))
        return type("AuthToken", (), {"name": data.get("name") if isinstance(data, dict) else None})()


class _RestClient:
    def __init__(self, api_version: str, key: str):
        self.aio = type("Aio", (), {"auth_tokens": _RestTokens(api_version, key)})()


def _client(api_version: Optional[str] = None):
    """Client used to MINT tokens (always called with an api version). REST by default; GEMINI_MINT_VIA=sdk uses the SDK."""
    if config.env("GEMINI_MINT_VIA", "rest") == "sdk":
        return _sdk_client(api_version)
    return _RestClient(api_version or "v1beta", _api_key())


# --------------------------------------------------------------------------- ephemeral tokens
def _token_config(model: str, lock: bool, now: Optional[dt.datetime] = None, new_session_s: Optional[float] = None,
                  expire_s: Optional[float] = None) -> dict:
    """Without explicit windows: the legacy 30 min expiry / 2 min new-session window."""
    now = now or dt.datetime.now(tz=dt.timezone.utc)
    cfg: dict[str, Any] = {
        "uses": 1,
        "expire_time": now + dt.timedelta(seconds=expire_s if expire_s is not None else 30 * 60),
        "new_session_expire_time": now + dt.timedelta(seconds=new_session_s if new_session_s is not None else 2 * 60),
    }
    if lock:
        # Lock ONLY the model and output modality. Because lock_additional_fields=[] the other
        # setup fields (system prompt, tools, voice...) stay client-supplied, per CONTRACT.md.
        cfg["live_connect_constraints"] = {
            "model": model,
            "config": {"response_modalities": ["AUDIO"]},
        }
        cfg["lock_additional_fields"] = []
    return cfg


async def mint_token(model: str, lock: bool = True) -> dict:
    """Returns {"name", "api_version", "locked", "attempts", "new_session_expires_at", "expires_at"} (ms epochs).

    Tries the configured API version (default v1beta, per current docs) then the other one, and
    falls back from a locked to an unlocked token if the locked request is rejected.
    """
    pref = config.env("GEMINI_API_VERSION", "v1beta")
    versions = [pref] + [v for v in ("v1beta", "v1alpha") if v != pref]
    modes = [True, False] if lock else [False]
    attempts: list[str] = []
    ns_s, exp_s = config.token_windows()
    for ver in versions:
        client = _client(ver)
        for locked in modes:
            now = dt.datetime.now(tz=dt.timezone.utc)
            try:
                tok = await client.aio.auth_tokens.create(config=_token_config(model, locked, now, ns_s, exp_s))
                if not getattr(tok, "name", None):
                    raise GeminiError("empty token name in response")
                ms = int(now.timestamp() * 1000)
                return {"name": tok.name, "api_version": ver, "locked": locked, "attempts": attempts,
                        "new_session_expires_at": ms + int(ns_s * 1000), "expires_at": ms + int(exp_s * 1000)}
            except Exception as e:  # noqa: BLE001
                # Quota / auth / 5xx problems belong to the KEY, not to the version/lock combination:
                # stop here so keypool can cool the key down and fail over, instead of burning 3 more requests.
                # (A model-not-found is NOT in FAILOVER_KINDS on purpose: the model may exist on the other API version.)
                # A network failure says nothing about the variants either: do not repeat it 3 more times.
                if getattr(e, "transient", False) or keypool.classify(e).kind in keypool.FAILOVER_KINDS:
                    raise _wrap(e, "could not mint ephemeral token: ") from e
                attempts.append(keypool.scrub(f"{ver}/{'locked' if locked else 'unlocked'}: {type(e).__name__}: {str(e)[:200]}"))
    raise GeminiError("could not mint ephemeral token; " + " | ".join(attempts))


def ws_url(token: str, api_version: str) -> str:
    return (
        "wss://generativelanguage.googleapis.com/ws/"
        f"google.ai.generativelanguage.{api_version}.GenerativeService.BidiGenerateContentConstrained"
        f"?access_token={token}"
    )


# --------------------------------------------------------------------------- text generation
async def generate_text(
    prompt: str,
    system: Optional[str] = None,
    search: bool = False,
    json_mode: bool = False,
    model: Optional[str] = None,
    models: Optional[list] = None,
    max_tokens: Optional[int] = None,
    thinking: Optional[str] = None,
    first_token_s: Optional[float] = None,
    fast_fallback: bool = False,
) -> dict:
    """Returns {"text": str, "sources": [{"title","uri"}]}. Runs through the key pool: least-utilised usable key for
    the preferred model first, then the next model in GEMINI_TEXT_MODELS only if no key can serve it.
    An explicit `model` pins the call to that model (keys still rotate)."""
    if search:
        return await _grounded(prompt, system, model or config.text_model(), max_tokens)
    models = [model] if model else (models or config.text_models())
    extra = {k: v for k, v in (("max_tokens", max_tokens), ("thinking", thinking), ("first_token_s", first_token_s)) if v}
    try:
        return (await keypool.run_models(
            lambda m: _generate_text_once(prompt, system, search, json_mode, m, **extra), models, kind="text",
            max_keys=1 if fast_fallback else None))[0]
    except keypool.AllKeysExhausted as e:
        raise GeminiError(str(e)) from e


async def _grounded(prompt, system, model: str, max_tokens: Optional[int]) -> dict:
    """Google Search grounding: opt-in (FRIZZ_GOOGLE_SEARCH=1, paid keys only). It has no free quota (429), so it runs OUTSIDE the key
    pool: one key, one model, no failover, and nothing is written to the ledger. Smoke test found one failed grounded search walking
    every key and model and putting them all on cooldown for ordinary text calls."""
    import random

    if config.env("FRIZZ_GOOGLE_SEARCH", "0") not in ("1", "true", "yes", "on"):
        raise GeminiError("Google Search grounding is off (set FRIZZ_GOOGLE_SEARCH=1 on a paid key to enable it)")
    keys = keypool.configured_keys()
    if not keys:
        raise GeminiError("GEMINI_API_KEY is not set on the hub")
    tok = keypool._CURRENT_KEY.set(random.choice(keys))
    try:
        return await _generate_text_once(prompt, system, True, False, model, **({"max_tokens": max_tokens} if max_tokens else {}))
    finally:
        keypool._CURRENT_KEY.reset(tok)


async def _generate_text_once(prompt, system, search, json_mode, model, max_tokens: Optional[int] = None,
                              thinking: Optional[str] = None, first_token_s: Optional[float] = None) -> dict:
    from google.genai import types

    kwargs: dict[str, Any] = {}
    if system:
        kwargs["system_instruction"] = system
    if search:
        kwargs["tools"] = [types.Tool(google_search=types.GoogleSearch())]
    elif json_mode:  # JSON mime type is only used without search (not documented to combine)
        kwargs["response_mime_type"] = "application/json"
    if max_tokens:
        kwargs["max_output_tokens"] = max_tokens
    client = _sdk_client()
    use_thinking = thinking
    while True:
        cfg_kw = dict(kwargs)
        if use_thinking:  # less thinking = first token in ~1 s instead of ~6 s (measured on 3.5 Flash Lite)
            cfg_kw["thinking_config"] = types.ThinkingConfig(thinking_level=use_thinking)
        cfg = types.GenerateContentConfig(**cfg_kw)
        try:
            if first_token_s:
                return await _stream_text(client, model or config.text_model(), prompt, cfg, first_token_s)
            resp = await client.aio.models.generate_content(model=model or config.text_model(), contents=prompt, config=cfg)
            break
        except GeminiError:
            raise
        except Exception as e:  # noqa: BLE001
            if use_thinking and "thinking" in str(e).lower():  # a model that does not take thinking_level
                use_thinking = None
                continue
            raise _wrap(e) from e
    sources: list[dict] = []
    try:
        gm = resp.candidates[0].grounding_metadata
        for ch in (gm.grounding_chunks or [])[:5]:
            if ch.web:
                sources.append({"title": ch.web.title, "uri": ch.web.uri})
    except Exception:
        pass
    return {"text": (resp.text or "").strip(), "sources": sources}


async def _stream_text(client, model: str, prompt, cfg, first_token_s: float) -> dict:
    """Streamed generation that gives up on a model that sends nothing for `first_token_s` (a hung request would otherwise
    eat the whole time budget; the key pool then moves on to the next key or model)."""
    try:
        it = (await asyncio.wait_for(client.aio.models.generate_content_stream(model=model, contents=prompt, config=cfg),
                                     first_token_s)).__aiter__()
        parts: list[str] = []
        while True:
            try:
                ch = await asyncio.wait_for(it.__anext__(), first_token_s if not parts else 30)
            except StopAsyncIteration:
                break
            parts.append(ch.text or "")
    except asyncio.TimeoutError as e:
        raise GeminiError(f"model {model} sent nothing for {first_token_s:.0f}s", code=504, status="DEADLINE_EXCEEDED") from e
    except GeminiError:
        raise
    except Exception as e:  # noqa: BLE001
        raise _wrap(e) from e
    return {"text": "".join(parts).strip(), "sources": []}


def parse_json_loose(text: str) -> Any:
    t = text.strip()
    t = re.sub(r"^```(?:json)?\s*|\s*```$", "", t, flags=re.S)
    try:
        return json.loads(t)
    except Exception:
        m = re.search(r"(\{.*\}|\[.*\])", t, flags=re.S)
        if m:
            return json.loads(m.group(1))
        raise


async def generate_json(prompt: str, system: Optional[str] = None) -> Any:
    out = await generate_text(prompt, system=system, json_mode=True)
    try:
        return parse_json_loose(out["text"])
    except Exception as e:  # noqa: BLE001
        raise GeminiError(f"model did not return valid JSON: {out['text'][:200]}") from e
