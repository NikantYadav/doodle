"""Declarations of tools executed ON THE TABLET (target "device").

The hub owns these declarations so adding a device tool only needs an app update for the
execution side. Parameters use plain JSON Schema; they are converted for Gemini in session.py.
"""
from __future__ import annotations

_NONE = {"type": "object", "properties": {}}


def _int(desc: str = "") -> dict:
    return {"type": "integer", **({"description": desc} if desc else {})}


DEVICE_TOOLS: list[dict] = [
    {
        "name": "set_timer",
        "description": "Start a countdown timer that rings when finished.",
        "parameters": {"type": "object", "properties": {"seconds": _int(), "label": {"type": "string"}}, "required": ["seconds"]},
    },
    {"name": "cancel_timer", "description": "Cancel the running timer.", "parameters": _NONE},
    {
        "name": "set_volume",
        "description": "Set tablet volume 0-100 (Spotify has its own).",
        "parameters": {"type": "object", "properties": {"level": _int()}, "required": ["level"]},
    },
    {
        "name": "set_brightness",
        "description": "Set screen brightness 0-100.",
        "parameters": {"type": "object", "properties": {"level": _int()}, "required": ["level"]},
    },
    {
        "name": "open_app",
        "description": "Open an installed app by name.",
        "parameters": {"type": "object", "properties": {"name": {"type": "string"}}, "required": ["name"]},
    },
    {
        "name": "stop_listening",
        "description": "End the conversation (goodbye, thanks, stop).",
        "parameters": _NONE,
    },
    {"name": "get_device_status", "description": "Battery, charging and wifi status.", "parameters": _NONE},
    {"name": "identify_song", "description": "'What song is this?': name any music that can be heard. Do not speak first.", "parameters": _NONE},
    {
        "name": "open_url",
        "description": "Open an https page in the in-app web view.",
        "parameters": {"type": "object", "properties": {"url": {"type": "string"}, "title": {"type": "string"}}, "required": ["url"]},
    },
    {
        "name": "media_control",
        "description": "Control the on-screen video.",
        "parameters": {"type": "object", "properties": {
            "action": {"type": "string", "enum": ["play", "pause", "stop", "forward", "back", "fullscreen"]},
            "seconds": _int()}, "required": ["action"]},
    },
    {"name": "close_screen", "description": "Close the current screen and go home.", "parameters": _NONE},
    {
        "name": "set_guest_mode",
        "description": "Guest mode on hides private data. Off is done in Settings.",
        "parameters": {"type": "object", "properties": {"on": {"type": "boolean"}}, "required": ["on"]},
    },
    {
        "name": "show_lyrics",
        "description": "Show or hide lyrics of the playing song.",
        "parameters": {"type": "object", "properties": {"on": {"type": "boolean"}}, "required": ["on"]},
    },
    {
        "name": "set_home",
        "description": "Change the look; only named fields change. accent = theme colour of the whole app. reset: defaults.",
        "parameters": {"type": "object", "properties": {
            "clock": {"type": "string", "enum": ["small", "normal", "large", "hidden", "smaller", "larger"]},
            "position": {"type": "string", "enum": ["left", "center", "right"]},
            "weather": {"type": "boolean"}, "greeting": {"type": "boolean"}, "date": {"type": "boolean"}, "pinned": {"type": "boolean"},
            "accent": {"type": "string", "enum": ["default", "teal", "green", "blue", "amber", "red"]},
            "theme": {"type": "string", "enum": ["dark", "light", "system"]}, "reset": {"type": "boolean"}}},
    },
]
