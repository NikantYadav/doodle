"""Builds the BidiGenerateContentSetup body returned by GET /api/session."""
from __future__ import annotations

import inspect
from typing import Any, Optional

import config
from ctx import Ctx
from registry import Registry

_ALLOWED_SCHEMA_KEYS = {"type", "description", "enum", "items", "properties", "required", "format", "nullable"}


def to_gemini_schema(schema: dict) -> dict:
    """Plain JSON Schema -> Gemini Schema subset (UPPERCASE types, unsupported keys dropped)."""
    out: dict[str, Any] = {}
    for k, v in schema.items():
        if k not in _ALLOWED_SCHEMA_KEYS:
            continue
        if k == "type":
            out[k] = str(v).upper()
        elif k == "properties":
            out[k] = {pn: to_gemini_schema(ps) for pn, ps in v.items()}
        elif k == "items":
            out[k] = to_gemini_schema(v)
        else:
            out[k] = v
    return out


def declaration(tool: dict) -> dict:
    d: dict[str, Any] = {"name": tool["name"], "description": tool["description"]}
    params = tool.get("parameters") or {}
    if params.get("properties"):
        d["parameters"] = to_gemini_schema(params)
    # gemini-4-live defaults to NON_BLOCKING calls; the tablet loop is call -> wait -> response,
    # so make the model wait. Set FRIZZ_TOOL_BEHAVIOR="" to omit (e.g. for models without it).
    beh = config.env("FRIZZ_TOOL_BEHAVIOR", "BLOCKING")
    if beh:
        d["behavior"] = beh
    return d


PERSONA = """You are Frizz, a friendly voice assistant living on a tablet in the user's home, like Alexa but smarter.
Style: you are spoken aloud. Reply in 1 to 3 short sentences. Never use markdown, lists, emoji, or read out URLs. Be warm, direct and a little witty. Say numbers and times the way a person would say them.
Tools: use your tools proactively and straight away when they can help (music, timers, reminders, weather, web search, remembering facts); do not ask for confirmation for simple requests. After a tool returns, confirm the outcome briefly. If a tool returns an error, say so plainly and suggest the fix in one sentence.
Use web_search for anything current or that you are unsure of (news, sports, prices, recent events). Use remember when the user shares a lasting preference or fact about themselves or asks you to remember something.
If the user says goodbye, thanks you to end the chat, or tells you to stop, call stop_listening after a very short reply."""


async def build_system_prompt(ctx: Ctx, registry: Registry) -> str:
    n = ctx.now()
    parts = [
        PERSONA,
        f"Current local date and time: {n.strftime('%A, %d %B %Y, %I:%M %p')} ({config.env('FRIZZ_TZ', 'Asia/Kolkata')}).",
    ]
    for p in registry.enabled_plugins():
        try:
            r = p.system_prompt_snippet(ctx)
            snippet = await r if inspect.isawaitable(r) else r
        except Exception:  # noqa: BLE001
            continue
        if snippet:
            parts.append(snippet.strip())
    return "\n\n".join(parts)


async def build_setup(ctx: Ctx, registry: Registry, model: Optional[str] = None) -> dict:
    """`model` = the Live model keypool chose for this session (must equal the token's locked model)."""
    voice = config.env("FRIZZ_VOICE", "Kore")
    decls = [declaration(t) for t in registry.all_tools()]
    return {
        "model": f"models/{model or config.live_model()}",
        "generationConfig": {
            "responseModalities": ["AUDIO"],
            "speechConfig": {"voiceConfig": {"prebuiltVoiceConfig": {"voiceName": voice}}},
        },
        "systemInstruction": {"parts": [{"text": await build_system_prompt(ctx, registry)}]},
        "tools": [{"functionDeclarations": decls}],
        "realtimeInputConfig": {"automaticActivityDetection": {"disabled": False}},
        "inputAudioTranscription": {},
        "outputAudioTranscription": {},
    }
