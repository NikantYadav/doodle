"""Gemini helpers: ephemeral Live tokens + plain text/JSON generation (with optional search grounding)."""
from __future__ import annotations

import datetime as dt
import json
import re
from typing import Any, Optional

import config
import keypool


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


def _client(api_version: Optional[str] = None):
    from google import genai
    from google.genai import types

    opts = types.HttpOptions(api_version=api_version) if api_version else None
    return genai.Client(api_key=_api_key(), http_options=opts)


# --------------------------------------------------------------------------- ephemeral tokens
def _token_config(model: str, lock: bool, now: Optional[dt.datetime] = None) -> dict:
    now = now or dt.datetime.now(tz=dt.timezone.utc)
    cfg: dict[str, Any] = {
        "uses": 1,
        "expire_time": now + dt.timedelta(minutes=30),
        "new_session_expire_time": now + dt.timedelta(minutes=2),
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
    """Returns {"name": "auth_tokens/...", "api_version": "v1beta", "locked": bool, "attempts": [...]}.

    Tries the configured API version (default v1beta, per current docs) then the other one, and
    falls back from a locked to an unlocked token if the locked request is rejected.
    """
    pref = config.env("GEMINI_API_VERSION", "v1beta")
    versions = [pref] + [v for v in ("v1beta", "v1alpha") if v != pref]
    modes = [True, False] if lock else [False]
    attempts: list[str] = []
    for ver in versions:
        client = _client(ver)
        for locked in modes:
            try:
                tok = await client.aio.auth_tokens.create(config=_token_config(model, locked))
                if not getattr(tok, "name", None):
                    raise GeminiError("empty token name in response")
                return {"name": tok.name, "api_version": ver, "locked": locked, "attempts": attempts}
            except Exception as e:  # noqa: BLE001
                # Quota / auth / 5xx problems belong to the KEY, not to the version/lock combination:
                # stop here so keypool can cool the key down and fail over, instead of burning 3 more requests.
                # (A model-not-found is NOT in FAILOVER_KINDS on purpose: the model may exist on the other API version.)
                if keypool.classify(e).kind in keypool.FAILOVER_KINDS:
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
) -> dict:
    """Returns {"text": str, "sources": [{"title","uri"}]}. Runs through the key pool: least-utilised usable key for
    the preferred model first, then the next model in GEMINI_TEXT_MODELS only if no key can serve it.
    An explicit `model` pins the call to that model (keys still rotate)."""
    models = [model] if model else config.text_models()
    try:
        return (await keypool.run_models(
            lambda m: _generate_text_once(prompt, system, search, json_mode, m), models, kind="text"))[0]
    except keypool.AllKeysExhausted as e:
        raise GeminiError(str(e)) from e


async def _generate_text_once(prompt, system, search, json_mode, model) -> dict:
    from google.genai import types

    kwargs: dict[str, Any] = {}
    if system:
        kwargs["system_instruction"] = system
    if search:
        kwargs["tools"] = [types.Tool(google_search=types.GoogleSearch())]
    elif json_mode:  # JSON mime type is only used without search (not documented to combine)
        kwargs["response_mime_type"] = "application/json"
    cfg = types.GenerateContentConfig(**kwargs)
    client = _client()
    try:
        resp = await client.aio.models.generate_content(
            model=model or config.text_model(), contents=prompt, config=cfg
        )
    except Exception as e:  # noqa: BLE001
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
