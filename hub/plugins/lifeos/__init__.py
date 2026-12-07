"""lifeos: READ-ONLY view of the user's LifeOS app (plan, tasks, habits, goals, health, money, family, appointments).

The hub only calls POST /api/login and GET /api/state (client.py enforces it). There is no way to change LifeOS from
here: Frizz says so and points to the LifeOS app. LifeOS rule: no blocking, focus or friction features.
"""
from __future__ import annotations

from registry import BasePlugin

from . import client, logic

SECTIONS = ["today", "week", "tasks", "habits", "goals", "health", "money", "family", "appointments"]


class Plugin(BasePlugin):
    name = "lifeos"
    description = "Read-only LifeOS summaries."
    required_env = ["LIFEOS_URL", "LIFEOS_EMAIL", "LIFEOS_PASSWORD"]
    guest_blocked = "all"
    tools = [
        {
            "name": "lifeos_read",
            "description": "Read the user's LifeOS plan (read only). today = now/next block and what is due.",
            "parameters": {
                "type": "object",
                "properties": {"section": {"type": "string", "enum": SECTIONS, "description": "Default today"}},
            },
        }
    ]

    async def call(self, name, args, ctx):
        if name != "lifeos_read":
            return {"error": "LifeOS is read only; use the LifeOS app to change anything"}
        section = str(args.get("section") or "today").strip().lower()
        if section not in SECTIONS:
            return {"error": f"unknown section; use one of {', '.join(SECTIONS)}"}
        try:
            state = await client.get_state(ctx.store)
        except client.LifeOSError as e:
            return {"error": str(e)}
        try:
            data = logic.summarise(section, state, ctx.now().replace(tzinfo=None))
        except Exception:  # noqa: BLE001  - a state shape we do not understand must not leak a traceback
            return {"error": "could not read that part of LifeOS"}
        return {"result": {"section": section, **data}}

    async def system_prompt_snippet(self, ctx):
        return (
            "Day (LifeOS, read only): for 'what's next', 'what's left' or a morning/evening run-through call lifeos_read (today, then tasks "
            "or appointments) and say only the 2 to 4 things that matter. You cannot change LifeOS: say so and point to the LifeOS app."
        )
