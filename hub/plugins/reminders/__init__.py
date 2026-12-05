"""reminders: add/list/delete reminders. Due reminders are served by GET /api/events."""
from __future__ import annotations

import uuid
from datetime import datetime, timedelta

import config
import fuzzy
from registry import BasePlugin

KEY = "reminders:items"
KEEP_MS = 24 * 3600 * 1000


async def _load(ctx) -> list[dict]:
    return await ctx.store.get(KEY, []) or []


async def due_events(ctx, since: int, now_ms: int) -> list[dict]:
    """Reminders with since < at <= now. Prunes reminders older than a day."""
    items = await _load(ctx)
    kept = [r for r in items if r["at"] >= now_ms - KEEP_MS]
    if len(kept) != len(items):
        await ctx.store.set(KEY, kept)
    return [
        {"id": r["id"], "type": "reminder", "text": r["text"], "at": r["at"]}
        for r in sorted(kept, key=lambda r: r["at"])
        if since < r["at"] <= now_ms
    ]


def parse_when(when, in_minutes, now: datetime) -> datetime:
    if in_minutes not in (None, ""):
        return now + timedelta(minutes=float(in_minutes))
    if when:
        w = str(when).strip().replace("Z", "+00:00")
        dt = datetime.fromisoformat(w)
        if dt.tzinfo is None:
            dt = dt.replace(tzinfo=config.tz())
        return dt
    raise ValueError("give either 'when' (ISO datetime) or 'in_minutes'")


def human(dt: datetime) -> str:
    return dt.strftime("%A %d %B at %I:%M %p").replace(" 0", " ")


class Plugin(BasePlugin):
    name = "reminders"
    description = "Spoken reminders delivered by the tablet."
    tools = [
        {
            "name": "add_reminder",
            "description": "Create a reminder that the tablet will announce at the right time. Use in_minutes for "
            "relative requests ('in 20 minutes') and when for absolute times; compute 'when' from the current date/time.",
            "parameters": {
                "type": "object",
                "properties": {
                    "text": {"type": "string", "description": "What to remind about, e.g. 'call mom'."},
                    "when": {
                        "type": "string",
                        "description": "ISO 8601 local datetime, e.g. 2026-12-06T18:30:00. Naive times are in the user's timezone.",
                    },
                    "in_minutes": {"type": "number", "description": "Minutes from now (alternative to 'when')."},
                },
                "required": ["text"],
            },
        },
        {
            "name": "list_reminders",
            "description": "List upcoming reminders.",
            "parameters": {"type": "object", "properties": {}},
        },
        {
            "name": "delete_reminder",
            "description": "Delete an upcoming reminder by id or by describing its text.",
            "parameters": {
                "type": "object",
                "properties": {
                    "id": {"type": "string", "description": "Reminder id from list_reminders."},
                    "query": {"type": "string", "description": "Words from the reminder text."},
                },
            },
        },
    ]

    async def call(self, name, args, ctx):
        items = await _load(ctx)
        now = ctx.now()
        now_ms = int(now.timestamp() * 1000)
        if name == "add_reminder":
            text = (args.get("text") or "").strip()
            if not text:
                return {"error": "reminder text is empty"}
            try:
                dt = parse_when(args.get("when"), args.get("in_minutes"), now)
            except Exception as e:  # noqa: BLE001
                return {"error": f"could not understand the time: {e}"}
            at = int(dt.timestamp() * 1000)
            if at <= now_ms:
                return {"error": "that time is already in the past"}
            r = {"id": uuid.uuid4().hex[:6], "text": text, "at": at}
            items.append(r)
            await ctx.store.set(KEY, items)
            local = dt.astimezone(config.tz())
            return {
                "result": {"id": r["id"], "text": text, "at": at, "when": human(local)},
                "ui": {"type": "text", "title": "Reminder set", "subtitle": f"{text} - {human(local)}"},
            }
        upcoming = sorted((r for r in items if r["at"] > now_ms), key=lambda r: r["at"])
        if name == "list_reminders":
            rows = [
                {"id": r["id"], "text": r["text"], "when": human(datetime.fromtimestamp(r["at"] / 1000, config.tz()))}
                for r in upcoming
            ]
            return {
                "result": {"reminders": rows},
                "ui": {"type": "list", "title": "Reminders", "items": [f"{x['text']} - {x['when']}" for x in rows]},
            }
        if name == "delete_reminder":
            rid, q = args.get("id"), (args.get("query") or "").strip()
            victim = None
            if rid:
                victim = next((r for r in upcoming if r["id"] == rid), None)
            elif q:
                victim = fuzzy.best_match(q, upcoming, key=lambda r: r["text"], threshold=0.45)
            if not victim:
                return {"error": "no matching upcoming reminder"}
            await ctx.store.set(KEY, [r for r in items if r["id"] != victim["id"]])
            return {"result": {"deleted": victim["text"]}}
        return {"error": f"unknown tool {name}"}
