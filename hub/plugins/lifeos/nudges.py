"""Unasked LifeOS reminders and the home screen's "today", served by GET /api/events.

The tablet owns the settings (Settings > LifeOS) and sends them as query parameters. Without `nudges=1` or `today=1`
nothing here runs, so an app that does not know about this never receives it.

Timing defaults follow the LifeOS phone app (lifeos-launcher notify/NotifyLogic.kt); block starts and the midnight wrap
follow lifeos-backend/src/lib/schedulePush.ts. Read only, never in guest mode, each thing is said once, nothing escalates.
The same private-by-default filter as the summaries applies, and block notes are never read out.

An event stays listed from its time until its grace period ends, whatever `since` says, so one failed LifeOS read does
not lose it. The tablet remembers ids and speaks each only once.
"""
from __future__ import annotations

import asyncio
import hashlib
import logging
import re
import time
from datetime import date, datetime, timedelta
from typing import Mapping, Optional

import config

from . import client, logic

log = logging.getLogger("frizz.nudges")

CACHE_KEY = "lifeos:nudges"
REBUILD_S = 300            # LifeOS is read at most this often, however often the tablet polls
RETRY_S = 120              # after a failed read
FETCH_TIMEOUT_S = 6        # the tablet gives up on /api/events after 10 s, and reminders must still get through
CACHE_TTL_S = 6 * 3600

BLOCK_GRACE = timedelta(minutes=10)
DAILY_GRACE = timedelta(minutes=60)
HEADS_UP_LEAD = timedelta(minutes=15)
HEADS_UP_PLANS = {"social", "places", "swim"}  # plans that need travelling
FILLER = re.compile(r"^(free|nothing|rest|sleep|wake|dinner|lunch)\b", re.I)  # never announced in "key" mode


# ----------------------------------------------------------------------------- the tablet's settings
DEFAULTS = {"blocks": "all", "headsup": True, "morning": "08:35", "checkins": "14:00,20:30", "quiet": "00:45-08:15"}
MAX_CHECKINS = 6


def _clock(s: str) -> Optional[int]:
    try:
        m = logic.minutes_of(s.strip())
    except (ValueError, TypeError):
        return None
    return m if 0 <= m < 1440 else None


def settings(params: Mapping[str, str]) -> dict:
    """Query parameters -> plan settings. "off" turns one kind off; a missing or unreadable value means the default."""
    def pick(key: str, parse):
        raw = str(params.get(key) or "").strip().lower()
        if raw == "off":
            return None
        value = parse(raw) if raw else None
        return value if value is not None else parse(DEFAULTS[key])

    def times(raw: str) -> Optional[list]:
        got = sorted({m for m in (_clock(x) for x in raw.split(",")) if m is not None})
        return got[:MAX_CHECKINS] or None

    def window(raw: str) -> Optional[list]:
        got = [_clock(x) for x in raw.split("-")]
        return got if len(got) == 2 and None not in got else None

    blocks = str(params.get("blocks") or "").lower()
    return {
        "blocks": blocks if blocks in ("all", "key", "off") else DEFAULTS["blocks"],
        "headsup": str(params.get("headsup") or "1") != "0",
        "morning": pick("morning", _clock),
        "checkins": pick("checkins", times) or [],
        "quiet": pick("quiet", window),
    }


def _quiet(at: datetime, quiet: Optional[list]) -> bool:
    if not quiet or quiet[0] == quiet[1]:
        return False
    s, e, m = quiet[0], quiet[1], at.hour * 60 + at.minute
    return s <= m < e if s < e else (m >= s or m < e)


# ----------------------------------------------------------------------------- timetable
def blocks_for_day(state: dict, day: date) -> list[tuple[datetime, list]]:
    """(start, row) for the schedule day beginning on `day`; rows after the clock goes backwards are the next day."""
    entry = logic._sched(state).get(logic.js_dow(day))
    wi = logic.current_week_index(day, state.get("startDate") or "2026-09-15")
    out, offset, prev = [], 0, -1
    for r in logic.rows_for_week(logic._at(entry, 1) or [], logic.week_letter(wi)):
        mins = _clock(str(logic._at(r, 0)))
        title = logic._at(r, 1)
        if mins is None or not title:
            continue
        if mins < prev:
            offset = 1
        prev = mins
        if not logic.sensitive(title, logic._at(r, 2), logic._at(r, 4)):
            out.append((datetime.combine(day, datetime.min.time()) + timedelta(days=offset, minutes=mins), r))
    return out


# ----------------------------------------------------------------------------- what is open
def _names(items: list[str], most: int = 4) -> str:
    shown = [logic._clip(i, 60) for i in items[:most]]
    if len(items) > most:
        shown.append(f"{len(items) - most} more")
    return ", ".join(shown)


def open_items(state: dict, day: date) -> dict:
    """What is still open on `day`: not done, not skipped with a reason, nothing private."""
    key = day.isoformat()
    wi = logic.current_week_index(day, state.get("startDate") or "2026-09-15")
    dow = logic.js_dow(day)
    rows = [r for _, r in blocks_for_day(state, day)]
    done = ((state.get("days") or {}).get(key) or {}).get("c") or {}
    skipped = {s.get("checkKey") for s in state.get("skips") or [] if s.get("date") == key}
    activities = [a["label"] for a in logic.activities(rows, state.get("checks") or [], state.get("plans") or [], dow)
                  if not done.get(a["key"]) and a["key"] not in skipped and not logic.sensitive(a["key"], a["label"])]
    habits = [h.get("title") for h in state.get("habits") or []
              if logic.habit_due(h, day) and not logic.sensitive(h.get("title"), h.get("planId"))]
    tasks = [t for t in logic.visible_tasks(state.get("tasks") or [], wi)
             if not logic.sensitive(t.get("title"), t.get("detail"), t.get("planId"))]
    review = dow == 0 and not any(r.get("weekIndex") == wi for r in state.get("reviews") or [])
    return {"activities": activities, "habits": habits, "tasks": [t.get("title") for t in tasks],
            "overdue": sum(1 for t in tasks if logic.task_overdue(t, wi)), "review": review}


def _open_lines(o: dict, activities_label: str) -> list[str]:
    lines = []
    if o["activities"]:
        lines.append(f"{activities_label}: {_names(o['activities'])}.")
    if o["habits"]:
        lines.append(f"Habits due: {_names(o['habits'], 3)}.")
    if o["tasks"]:
        n = len(o["tasks"])
        late = f", {o['overdue']} overdue" if o["overdue"] else ""
        lines.append(f"{n} task{'s' if n != 1 else ''} waiting{late}: {_names(o['tasks'], 2)}.")
    return lines


def _dated(state: dict, day: date) -> list[str]:
    """Appointments, birthdays and family to-dos around `day`."""
    lines = []
    when = {0: "today", 1: "tomorrow"}
    for a in logic._appointments(state, None, day, day.isoformat(), 0)["appointments"]:
        if a["in_days"] in when:
            lines.append(f"{a['title']} is {when[a['in_days']]}.")
    fam = logic._family(state, None, day, day.isoformat(), 0)
    for m in fam["family_and_friends"]:
        if m["days_to_birthday"] in when and not logic.sensitive(m["name"]):
            lines.append(f"{m['name']}'s birthday is {when[m['days_to_birthday']]}.")
    due = [t["title"] for t in fam["to_dos"] if t["due"] and t["due"] <= day.isoformat()]
    if due:
        lines.append(f"Family to-dos: {_names(due, 2)}.")
    return lines


def morning_text(state: dict, day: date) -> Optional[str]:
    lines = _open_lines(open_items(state, day), "Today") + _dated(state, day)
    miles = [m["plan"].get("name") for m in logic.due_milestones(state, day)
             if not logic.sensitive(m["plan"].get("id"), m["plan"].get("name"), m["description"])]
    if miles:
        lines.append(f"Milestone check-in due: {_names(list(dict.fromkeys(miles)), 3)}.")
    return " ".join(["Good morning."] + lines) if lines else None


def checkin_text(state: dict, day: date, last: bool) -> Optional[str]:
    o = open_items(state, day)
    lines = _open_lines(o, "Still left today")
    if last and o["review"]:
        lines.append("The Sunday review isn't done yet.")
    return " ".join(lines) or None


# ----------------------------------------------------------------------------- planning
def plan(state: dict, today: date, cfg: dict) -> list[dict]:
    """Every nudge around `today` as {id, text, at (naive local), until}. Pure."""
    out: list[dict] = []

    def add(kind: str, at: datetime, grace: timedelta, text: Optional[str], tag: str = "") -> None:
        # Quiet hours hold back the timetable only. A brief or check-in has a time the user picked, so it is said then.
        if text and not (kind in ("block", "soon") and _quiet(at, cfg["quiet"])):
            digest = f":{hashlib.sha256(tag.encode()).hexdigest()[:6]}" if tag else ""
            out.append({"id": f"lifeos:{kind}:{at:%Y-%m-%dT%H:%M}{digest}", "text": text, "at": at, "until": at + grace})

    if cfg["blocks"] != "off" or cfg["headsup"]:
        # yesterday for its after-midnight rows, tomorrow for a heads-up that falls before midnight
        for offset in (-1, 0, 1):
            for at, r in blocks_for_day(state, today + timedelta(days=offset)):
                title = logic._clip(r[1])
                key_block = logic._at(r, 3) and not FILLER.match(title.strip())
                if cfg["blocks"] == "all" or (cfg["blocks"] == "key" and key_block):
                    add("block", at, BLOCK_GRACE, f"Now: {title}.", title)
                if cfg["headsup"] and logic._at(r, 4) in HEADS_UP_PLANS:
                    add("soon", at - HEADS_UP_LEAD, BLOCK_GRACE, f"Get ready: {title} at {logic._at(r, 0)}.", title)

    midnight = datetime.combine(today, datetime.min.time())
    if cfg["morning"] is not None:
        add("morning", midnight + timedelta(minutes=cfg["morning"]), DAILY_GRACE, morning_text(state, today))
    for i, m in enumerate(cfg["checkins"]):
        add("checkin", midnight + timedelta(minutes=m), DAILY_GRACE,
            checkin_text(state, today, last=i == len(cfg["checkins"]) - 1))
    return sorted(out, key=lambda e: e["at"])


def _ms(naive: datetime) -> int:
    return int(naive.replace(tzinfo=config.tz()).timestamp() * 1000)


def today_view(state: dict, today: date) -> dict:
    """What the home screen shows. The tablet picks "now" and "next" from `blocks` with its own clock."""
    o = open_items(state, today)
    blocks = [[_ms(at), logic._clip(r[1])] for offset in (-1, 0, 1)
              for at, r in blocks_for_day(state, today + timedelta(days=offset))]
    return {"date": today.isoformat(), "blocks": sorted(blocks, key=lambda b: b[0]),
            "left": [logic._clip(x, 60) for x in o["activities"] + o["habits"]][:12], "tasks": len(o["tasks"])}


def _outdated(cached: dict, now_ms: int) -> bool:
    """A brief or check-in has just come due and was written before that: read again, so nothing done is repeated."""
    return any(not e["id"].startswith(("lifeos:block:", "lifeos:soon:")) and cached.get("built", 0) < e["at"] <= now_ms < e["until"]
               for e in cached.get("events") or [])


async def _planned(store, today: date, now_ms: int, cfg: dict) -> dict:
    """{events, today} cached in the store: only the filtered texts, never the LifeOS state."""
    cached = await store.get(CACHE_KEY)
    sig = f"{today.isoformat()}|{cfg}"
    same = isinstance(cached, dict) and cached.get("sig") == sig
    if same and time.time() < cached.get("next", 0) and (cached.get("failed") or not _outdated(cached, now_ms)):
        return cached
    try:
        state = await asyncio.wait_for(client.get_state(store), FETCH_TIMEOUT_S)
        events = [{**e, "at": _ms(e["at"]), "until": _ms(e["until"])} for e in plan(state, today, cfg)]
        fresh = {"events": events, "today": today_view(state, today), "built": now_ms, "failed": False}
        wait = REBUILD_S
    except Exception as e:  # noqa: BLE001  - no nudges is fine, a broken /api/events is not
        log.warning("LifeOS nudges not refreshed: %s", type(e).__name__)
        old = cached if same else {}
        fresh = {"events": old.get("events") or [], "today": old.get("today"), "built": old.get("built", 0), "failed": True}
        wait = RETRY_S
    entry = {**fresh, "sig": sig, "next": time.time() + wait}
    await store.set(CACHE_KEY, entry, ttl=CACHE_TTL_S)
    return entry


async def for_tablet(ctx, now_ms: int, params: Mapping[str, str]) -> tuple[list[dict], Optional[dict]]:
    """(events, "lifeos" object of the response). (.., None) when the tablet did not ask or is in guest mode."""
    nudges, glance = params.get("nudges") == "1", params.get("today") == "1"
    if ctx.guest or not (nudges or glance):
        return [], None
    data = await _planned(ctx.store, ctx.now().date(), now_ms, settings(params))
    events = [{"id": e["id"], "type": "lifeos", "text": e["text"], "at": e["at"]}
              for e in data["events"] if nudges and e["at"] <= now_ms < e["until"]]
    view = data.get("today")
    info: dict = {"status": "ok" if view else "error"}
    if view and glance:
        info.update(view)
    return events, info
