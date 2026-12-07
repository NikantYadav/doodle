"""Read-only port of LifeOS's pure logic (lifeos-backend/src/lib: dates, habits, tasks, needs, life, lifeContext, score,
checks, activities, MilestonePrompt.dueMilestones). `state` is the raw JSON of GET /api/state (AppState in types.ts).

Everything here is lenient about shape (wrong types are skipped) and PRIVATE-BY-DEFAULT: this device speaks aloud in a
shared room, so `people`, `approaches` and anything that looks like sexual-health content never reach a summary.
"""
from __future__ import annotations

import re
from datetime import date, datetime, timedelta
from typing import Any, Optional

TOTAL_WEEKS = 24
CHECK_GOALS = ("gym", "out", "protein")  # score.ts: day-counted checks
DAY_NAMES = ["Sunday", "Monday", "Tuesday", "Wednesday", "Thursday", "Friday", "Saturday"]

_SENSITIVE = re.compile(
    r"(sex\w*|kegel\w*|erect\w*|libido|masturbat\w*|porn\w*|condom\w*|contracept\w*|\bstds?\b|\bstis?\b|\bhiv\b|urolog\w*|"
    r"androlog\w*|intima\w*|pelvic\w*|testosterone|fertil\w*|vasectom\w*|genital\w*|approach\w*|dating|pickup|flirt\w*)", re.I)


def sensitive(*texts: Any) -> bool:
    return any(isinstance(t, str) and _SENSITIVE.search(t) for t in texts)


# ----------------------------------------------------------------------------- dates.ts
def js_dow(d: date) -> int:
    """JS Date.getDay(): 0 = Sunday."""
    return (d.weekday() + 1) % 7


def from_iso(key: str) -> date:
    y, m, d = (int(x) for x in key.split("-"))
    return date(y, m, d)


def days_between(a: date, b: date) -> int:
    return (b - a).days


def monday_of(d: date) -> date:
    return d - timedelta(days=(js_dow(d) + 6) % 7)


def current_week_index(today: date, start_date: str) -> int:
    days = days_between(monday_of(from_iso(start_date)), today)
    return max(0, min(TOTAL_WEEKS - 1, days // 7))  # floor division == Math.floor, also for negatives


def week_dates(wi: int, start_date: str) -> list[str]:
    anchor = monday_of(from_iso(start_date))
    return [(anchor + timedelta(days=wi * 7 + i)).isoformat() for i in range(7)]


def week_letter(wi: int) -> str:
    return "A" if wi % 2 == 0 else "B"


def rows_for_week(rows: list, week: str) -> list:
    return [r for r in rows if not _at(r, 5) or _at(r, 5) == week]


def _at(seq: Any, i: int) -> Any:
    return seq[i] if isinstance(seq, (list, tuple)) and len(seq) > i else None


def minutes_of(t: str) -> int:
    h, m = (int(x) for x in str(t).split(":")[:2])
    return h * 60 + m


def current_sched_index(rows: list, now: datetime) -> int:
    mins = now.hour * 60 + now.minute
    for i, r in enumerate(rows):
        start = minutes_of(r[0])
        end = minutes_of(rows[i + 1][0]) if i + 1 < len(rows) else float("inf")
        if end > start:
            if start <= mins < end:
                return i
        elif mins >= start or mins < end:  # block wraps past midnight
            return i
    return -1


# ----------------------------------------------------------------------------- habits / tasks / needs
def habit_due(h: dict, today: date) -> bool:
    last = h.get("lastDone")
    if not last:
        return True
    since = days_between(from_iso(last), today)
    cad = h.get("cadence") or {}
    kind = cad.get("kind")
    if kind == "everyNDays":
        return since >= int(cad.get("n", 1))
    if kind == "everyNWeeks":
        return since >= int(cad.get("n", 1)) * 7
    if kind == "weeklyOnDays":
        return js_dow(today) in (cad.get("days") or []) and since >= 1
    return False


def task_overdue(t: dict, week: int) -> bool:
    return t.get("status") == "pending" and not t.get("parked") and int(t.get("triggerWeek", 0)) < week


def visible_tasks(tasks: list, week: int) -> list:
    out = [t for t in tasks if t.get("status") == "pending" and not t.get("parked") and int(t.get("triggerWeek", 0)) <= week]
    out.sort(key=lambda t: (not task_overdue(t, week), t.get("createdAt", 0)))  # overdue first, then oldest
    return out


def due_milestones(state: dict, today: date) -> list[dict]:
    cur = current_week_index(today, state.get("startDate") or "2026-09-15")
    done = {(m.get("planId"), m.get("week")) for m in state.get("milestoneChecks") or []}
    out = []
    for p in state.get("plans") or []:
        for ms in p.get("milestones") or []:
            week, desc = _at(ms, 0), _at(ms, 1)
            if isinstance(week, int) and week <= cur and (p.get("id"), week) not in done:
                out.append({"plan": p, "week": week, "description": desc})
    return out


def check_due_on(check: list, dow: int) -> bool:
    days = _at(check, 3)
    return not days or dow in days


# ----------------------------------------------------------------------------- score.ts
def week_totals(state: dict, wi: int) -> dict[str, int]:
    totals = {k: 0 for k in (state.get("weekGoals") or {})}
    for key in week_dates(wi, state.get("startDate") or "2026-09-15"):
        day = (state.get("days") or {}).get(key)
        if not day:
            continue
        for ck in CHECK_GOALS:
            if (day.get("c") or {}).get(ck):
                totals[ck] = totals.get(ck, 0) + 1
    return totals


# ----------------------------------------------------------------------------- life.ts
def goal_progress(g: dict) -> dict:
    steps = g.get("steps") or []
    total = len(steps)
    done = sum(1 for s in steps if s.get("done"))
    pct = round(done / total * 100) if total else (100 if g.get("status") == "done" else 0)
    return {"done": done, "total": total, "pct": pct}


def next_step(g: dict) -> Optional[str]:
    if g.get("status") != "active":
        return None
    return next((s.get("title") for s in g.get("steps") or [] if not s.get("done")), None)


def days_to_birthday(m: dict, today: date) -> Optional[int]:
    b = m.get("birthday")
    if not b:
        return None
    mm, dd = (int(x) for x in b.split("-")[-2:])

    def mk(y):  # JS Date overflows 29 Feb in a non-leap year to 1 Mar
        try:
            return date(y, mm, dd)
        except ValueError:
            return date(y, 3, 1)

    nxt = mk(today.year)
    if nxt < today:
        nxt = mk(today.year + 1)
    return days_between(today, nxt)


def days_since_contact(m: dict, today: date) -> Optional[int]:
    return days_between(from_iso(m["lastContact"]), today) if m.get("lastContact") else None


def contact_overdue(m: dict, today: date) -> bool:
    every = m.get("contactEveryDays")
    if not every:
        return False
    since = days_since_contact(m, today)
    return since is None or since >= every


def recent_average(state: dict, today: date, field: str, days: int = 7) -> Optional[float]:
    lo, hi = (today - timedelta(days=days - 1)).isoformat(), today.isoformat()
    vals = [h[field] for h in state.get("healthLogs") or []
            if lo <= h.get("date", "") <= hi and isinstance(h.get(field), (int, float))]
    return sum(vals) / len(vals) if vals else None


def month_summary(state: dict, ym: str) -> dict:
    income = expense = 0.0
    by_cat: dict[str, float] = {}
    for t in state.get("transactions") or []:
        if str(t.get("date", ""))[:7] != ym:
            continue
        amt = float(t.get("amount") or 0)
        if t.get("kind") == "income":
            income += amt
        else:
            expense += amt
            by_cat[t.get("category", "Other")] = by_cat.get(t.get("category", "Other"), 0) + amt
    return {"income": income, "expense": expense, "net": income - expense, "byCategory": by_cat}


# ----------------------------------------------------------------------------- activities.ts
def activities(rows: list, checks: list, plans: list, dow: int) -> list[dict]:
    seen, out = set(), []
    for r in rows:
        plan_id = _at(r, 4)
        if not _at(r, 3) or not plan_id or plan_id in seen:
            continue
        seen.add(plan_id)
        out.append({"key": plan_id, "label": r[1]})
    for c in checks:
        if _at(c, 0) not in seen and check_due_on(c, dow):
            out.append({"key": c[0], "label": _at(c, 1) or c[0]})
    return out


# ----------------------------------------------------------------------------- speakable summaries
def _inr(n: float) -> str:
    return f"Rs {round(n):,}"


def _clip(s: Any, n: int = 80) -> str:
    return str(s or "")[:n]


def _sched(state: dict) -> dict:
    sch = state.get("schedule") or {}
    return {int(k): v for k, v in sch.items() if str(k).isdigit()}


def summarise(section: str, state: dict, now: datetime) -> dict:
    today = now.date()
    start = state.get("startDate") or "2026-09-15"
    wi = current_week_index(today, start)
    todays = today.isoformat()
    fn = {"today": _today, "week": _week, "tasks": _tasks, "habits": _habits, "goals": _goals, "health": _health,
          "money": _money, "family": _family, "appointments": _appointments}.get(section)
    if fn is None:
        raise ValueError("unknown section")
    return fn(state, now, today, todays, wi)


def _today(state, now, today, todays, wi):
    dow = js_dow(today)
    entry = _sched(state).get(dow)
    label = _at(entry, 0) or ""
    rows = [r for r in rows_for_week(_at(entry, 1) or [], week_letter(wi)) if not sensitive(r[1], _at(r, 2), _at(r, 4))]
    idx = current_sched_index(rows, now)
    nowmin = now.hour * 60 + now.minute
    if idx >= 0:
        nxt = rows[idx + 1] if idx + 1 < len(rows) else None
    else:
        nxt = next((r for r in rows if minutes_of(r[0]) > nowmin), None)
    cur = rows[idx] if idx >= 0 else None
    day = (state.get("days") or {}).get(todays) or {}
    acts = [a for a in activities(rows, state.get("checks") or [], state.get("plans") or [], dow)
            if not sensitive(a["key"], a["label"])]
    left = [a["label"] for a in acts if not (day.get("c") or {}).get(a["key"])]
    habits = [h["title"] for h in state.get("habits") or [] if habit_due(h, today) and not sensitive(h.get("title"), h.get("planId"))]
    tasks = [t for t in visible_tasks(state.get("tasks") or [], wi) if not sensitive(t.get("title"), t.get("planId"))]
    miles = [m for m in due_milestones(state, today) if not sensitive(m["plan"].get("id"), m["plan"].get("name"))]
    out: dict[str, Any] = {
        "date": todays, "weekday": DAY_NAMES[dow], "day_label": _clip(label.split(".")[0]),
        "week": {"number": wi + 1, "of": TOTAL_WEEKS, "letter": week_letter(wi)},
        "now": {"time": now.strftime("%H:%M"), "block": cur[1] if cur else None},
        "next": ({"time": nxt[0], "block": nxt[1], "in_minutes": (minutes_of(nxt[0]) - nowmin) % 1440} if nxt else None),
        "remaining_blocks": [f"{r[0]} {_clip(r[1])}" for r in rows if minutes_of(r[0]) > nowmin][:8],
        "activities_left": left[:10], "activities_done": len(acts) - len(left),
        "habits_due": habits[:8],
        "tasks_waiting": [_clip(t["title"]) for t in tasks[:8]],
        "overdue_tasks": sum(1 for t in tasks if task_overdue(t, wi)),
        "milestones_due": [f"{m['plan'].get('name')} week {m['week'] + 1}" for m in miles[:5]],
        "sunday_review_day": dow == 0,
    }
    return out


def _week(state, now, today, todays, wi):
    goals = state.get("weekGoals") or {}
    totals = week_totals(state, wi)
    keys = [k for k in goals if not sensitive(k)]
    score = sum(min(1, totals.get(k, 0) / goals[k]) for k in keys if goals[k]) / len(keys) if keys else 0
    dates = week_dates(wi, state.get("startDate") or "2026-09-15")
    return {"week": {"number": wi + 1, "of": TOTAL_WEEKS, "letter": week_letter(wi)}, "from": dates[0], "to": dates[-1],
            "days_left_including_today": max(0, days_between(today, from_iso(dates[-1])) + 1),
            "targets": {k: f"{totals.get(k, 0)} of {goals[k]}" for k in keys}, "score_percent": round(score * 100),
            "tasks_this_week": sum(1 for t in visible_tasks(state.get("tasks") or [], wi) if not sensitive(t.get("title")))}


def _tasks(state, now, today, todays, wi):
    ts = [t for t in visible_tasks(state.get("tasks") or [], wi) if not sensitive(t.get("title"), t.get("detail"), t.get("planId"))]
    return {"count": len(ts), "overdue": sum(1 for t in ts if task_overdue(t, wi)),
            "tasks": [{"title": _clip(t["title"]), "overdue_weeks": max(0, wi - int(t.get("triggerWeek", 0)))} for t in ts[:10]],
            "parked": sum(1 for t in state.get("tasks") or [] if t.get("parked") and t.get("status") == "pending")}


def _habits(state, now, today, todays, wi):
    hs = [h for h in state.get("habits") or [] if not sensitive(h.get("title"), h.get("planId"))]
    return {"habits": [{"title": _clip(h["title"]), "due": habit_due(h, today), "last_done": h.get("lastDone")}
                       for h in sorted(hs, key=lambda h: not habit_due(h, today))[:12]]}


def _goals(state, now, today, todays, wi):
    out = []
    for g in state.get("goals") or []:
        if g.get("status") == "done" or sensitive(g.get("title"), g.get("why")):
            continue
        p = goal_progress(g)
        out.append({"title": _clip(g.get("title")), "area": g.get("area"), "status": g.get("status"),
                    "steps": f"{p['done']} of {p['total']}", "next_step": _clip(next_step(g)) or None,
                    "days_to_target": days_between(today, from_iso(g["targetDate"])) if g.get("targetDate") else None})
    return {"goals": out[:10]}


def _health(state, now, today, todays, wi):
    logs = [h for h in state.get("healthLogs") or [] if h.get("date") == todays]
    ws = [w for w in state.get("weights") or [] if isinstance(w.get("kg"), (int, float))][-3:]
    avg = {k: recent_average(state, today, f) for k, f in (("sleep_hours", "sleep"), ("energy_1_to_5", "energy"), ("exercise_minutes", "workout"))}
    t = logs[0] if logs else {}
    return {"today": {"sleep_hours": t.get("sleep"), "energy_1_to_5": t.get("energy"), "exercise_minutes": t.get("workout")} if t else None,
            "average_last_7_days": {k: round(v, 1) for k, v in avg.items() if v is not None},
            "recent_weights_kg": [w["kg"] for w in ws]}


def _money(state, now, today, todays, wi):
    ym = todays[:7]
    s = month_summary(state, ym)
    budgets = state.get("budgets") or {}
    over = [f"{c}: {_inr(s['byCategory'].get(c, 0))} of {_inr(b)}" for c, b in budgets.items()
            if b and s["byCategory"].get(c, 0) > 0.8 * b]
    top = sorted(s["byCategory"].items(), key=lambda kv: -kv[1])[:4]
    return {"month": ym, "income": _inr(s["income"]), "spent": _inr(s["expense"]), "net": _inr(s["net"]),
            "top_categories": [f"{c} {_inr(v)}" for c, v in top], "near_or_over_budget": over}


def _family(state, now, today, todays, wi):
    members = []
    for m in state.get("familyMembers") or []:
        members.append({"name": m.get("name"), "relation": m.get("relation"), "days_to_birthday": days_to_birthday(m, today),
                        "days_since_contact": days_since_contact(m, today), "overdue_to_contact": contact_overdue(m, today)})
    members.sort(key=lambda m: (not m["overdue_to_contact"], m["days_to_birthday"] if m["days_to_birthday"] is not None else 999))
    names = {m.get("id"): m.get("name") for m in state.get("familyMembers") or []}
    todos = [{"title": _clip(i.get("title")), "for": names.get(i.get("memberId")), "due": i.get("due"),
              "overdue": bool(i.get("due")) and days_between(today, from_iso(i["due"])) < 0}
             for i in state.get("familyItems") or [] if not i.get("done") and not sensitive(i.get("title"))]
    return {"family_and_friends": members[:10], "to_dos": todos[:8]}  # notes are never included


def _appointments(state, now, today, todays, wi):
    out = []
    for a in state.get("appointments") or []:
        if a.get("done") or sensitive(a.get("title"), a.get("note")):
            continue
        out.append({"title": _clip(a.get("title")), "date": a.get("date"),
                    "in_days": days_between(today, from_iso(a["date"])) if a.get("date") else None})
    out.sort(key=lambda a: (a["in_days"] is None, a["in_days"] if a["in_days"] is not None else 0))
    return {"appointments": out[:8]}
