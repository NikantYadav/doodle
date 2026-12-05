"""info: get_time."""
from __future__ import annotations

from datetime import datetime
from zoneinfo import ZoneInfo

import config
from registry import BasePlugin


class Plugin(BasePlugin):
    name = "info"
    description = "Current date and time."
    tools = [
        {
            "name": "get_time",
            "description": "Get the current local date and time (or in another timezone).",
            "parameters": {
                "type": "object",
                "properties": {
                    "timezone": {
                        "type": "string",
                        "description": "Optional IANA timezone like 'America/New_York'. Defaults to the user's.",
                    }
                },
            },
        }
    ]

    async def call(self, name, args, ctx):
        tzname = args.get("timezone")
        try:
            now = datetime.now(ZoneInfo(tzname)) if tzname else config.now()
        except Exception:
            return {"error": f"unknown timezone '{tzname}'"}
        return {
            "result": {
                "time": now.strftime("%I:%M %p").lstrip("0"),
                "date": now.strftime("%A, %d %B %Y"),
                "iso": now.isoformat(timespec="seconds"),
                "timezone": tzname or config.env("FRIZZ_TZ", "Asia/Kolkata"),
            }
        }
