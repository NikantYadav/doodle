"""Builds the BidiGenerateContentSetup body returned by GET /api/session."""
from __future__ import annotations

import asyncio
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


PERSONA = """You are Frizz, a friendly voice assistant on a home tablet. You are spoken aloud: reply in 1 to 3 short sentences, no markdown, lists, emoji or URLs; be warm, direct and a little witty; say numbers and times naturally.
Use tools straight away for simple requests without asking, then confirm briefly; if a tool errors, say so plainly with a one-sentence fix. Use web_search for anything current or uncertain, remember for lasting facts or preferences.
On goodbye, ending thanks or stop, reply very briefly and call stop_listening."""


async def build_system_prompt(ctx: Ctx, registry: Registry) -> str:
    n = ctx.now()
    parts = [
        PERSONA,
        # exactly ONE line starts with this prefix: the tablet swaps it for the device's time when it connects
        f"Current local date and time: {n.strftime('%A, %d %B %Y, %I:%M %p')} ({config.env('FRIZZ_TZ', 'Asia/Kolkata')}).",
    ]

    async def snippet(p):
        try:
            r = p.system_prompt_snippet(ctx)
            return await r if inspect.isawaitable(r) else r
        except Exception:  # noqa: BLE001
            return None

    plugins = [p for p in registry.enabled_plugins() if not (ctx.guest and p.guest_blocked == "all")]
    for sn in await asyncio.gather(*(snippet(p) for p in plugins)):
        if sn:
            parts.append(sn.strip())
    if ctx.guest:
        parts.append("Guest mode is on: other people are in the room. You have no access to the owner's private data "
                     "(memories, LifeOS); say so if asked.")
    return "\n\n".join(parts)


async def build_setup(ctx: Ctx, registry: Registry, model: Optional[str] = None) -> dict:
    """`model` = the Live model keypool chose for this session (must equal the token's locked model)."""
    voice = config.env("FRIZZ_VOICE", "Kore")
    decls = [declaration(t) for t in registry.all_tools(ctx.guest)]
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
