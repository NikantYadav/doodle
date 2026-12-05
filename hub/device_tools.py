"""Declarations of tools executed ON THE TABLET (target "device").

The hub owns these declarations so adding a device tool only needs an app update for the
execution side. Parameters use plain JSON Schema; they are converted for Gemini in session.py.
"""
from __future__ import annotations

DEVICE_TOOLS: list[dict] = [
    {
        "name": "set_timer",
        "description": "Start a countdown timer on the tablet that rings when finished.",
        "parameters": {
            "type": "object",
            "properties": {
                "seconds": {"type": "integer", "description": "Timer length in seconds."},
                "label": {"type": "string", "description": "Optional name for the timer, e.g. 'pasta'."},
            },
            "required": ["seconds"],
        },
    },
    {
        "name": "cancel_timer",
        "description": "Cancel the currently running timer on the tablet.",
        "parameters": {"type": "object", "properties": {}},
    },
    {
        "name": "set_volume",
        "description": "Set the tablet's media/speaker volume (0-100). For Spotify volume use set_spotify_volume.",
        "parameters": {
            "type": "object",
            "properties": {"level": {"type": "integer", "description": "Volume percent 0-100."}},
            "required": ["level"],
        },
    },
    {
        "name": "set_brightness",
        "description": "Set the tablet screen brightness (0-100).",
        "parameters": {
            "type": "object",
            "properties": {"level": {"type": "integer", "description": "Brightness percent 0-100."}},
            "required": ["level"],
        },
    },
    {
        "name": "open_app",
        "description": "Open an app installed on the tablet by its name (e.g. 'YouTube', 'Settings').",
        "parameters": {
            "type": "object",
            "properties": {"name": {"type": "string", "description": "App name as the user says it."}},
            "required": ["name"],
        },
    },
    {
        "name": "stop_listening",
        "description": "End the conversation and go back to sleep. Call when the user says goodbye, thanks, "
        "stop, or otherwise clearly ends the conversation.",
        "parameters": {"type": "object", "properties": {}},
    },
    {
        "name": "get_device_status",
        "description": "Get tablet battery percentage, charging state and wifi status.",
        "parameters": {"type": "object", "properties": {}},
    },
]
