"""Server-side validation of Frizz-generated panels (CONTRACT.md "Panel"). Data only: no HTML, no scripts.
Whatever the model sends, the tablet only ever receives a clamped, well-formed Panel."""
from __future__ import annotations

import json
import math
import re
from typing import Any

ACCENTS = ("blue", "teal", "violet", "amber", "rose", "green")
KINDS = ("text", "list", "checklist", "stats", "table", "progress", "timeline", "steps", "image", "bars", "actions")
MAX_SECTIONS, MAX_ITEMS, MAX_STR, MAX_CELLS, MAX_COLUMNS = 8, 20, 500, 8, 8
MAX_NUM = 1e9
MAX_PANEL_BYTES = 60_000
_CTRL = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")


class PanelError(ValueError):
    pass


def _s(v: Any, n: int = MAX_STR) -> str:
    if v is None or isinstance(v, (dict, list)):
        return ""
    return _CTRL.sub("", str(v)).strip()[:n]


def _num(v: Any):
    if isinstance(v, bool) or v is None:
        return None
    try:
        f = float(v)
    except (TypeError, ValueError):
        return None
    if not math.isfinite(f):
        return None
    f = max(-MAX_NUM, min(MAX_NUM, f))
    return int(f) if f == int(f) else round(f, 4)


def https_url(v: Any) -> str:
    u = _s(v, 500)
    return u if re.match(r"^https://[^\s/]+\S*$", u) and "javascript:" not in u.lower() else ""


def slug(title: str) -> str:
    return re.sub(r"[^a-z0-9]+", "-", title.lower()).strip("-")[:40] or "panel"


def _item(raw: Any, kind: str) -> dict:
    if not isinstance(raw, dict):
        raw = {"title": raw}
    it: dict[str, Any] = {}
    for k in ("title", "detail", "value", "say"):
        v = _s(raw.get(k))
        if v:
            it[k] = v
    n, mx = _num(raw.get("number")), _num(raw.get("max"))
    if mx is not None:
        mx = max(0, mx)
    if n is not None:
        if kind in ("progress", "bars"):
            n = max(0, n)
            if mx:
                n = min(n, mx)
        it["number"] = n
    if mx is not None:
        it["max"] = mx
    if "done" in raw and raw["done"] is not None:
        it["done"] = raw["done"] is True or str(raw["done"]).lower() == "true"
    cells = raw.get("cells")
    if isinstance(cells, list):
        it["cells"] = [_s(c) for c in cells[:MAX_CELLS]]
    return it


def sanitize_panel(raw: Any, title: str = "", subtitle: str = "", accent: str = "") -> dict:
    """Accepts show_panel's arguments (or a stored panel dict); returns the clamped Panel. Raises PanelError."""
    if isinstance(raw, dict) and "sections" in raw:
        title, subtitle, accent, sections = raw.get("title", title), raw.get("subtitle", subtitle), raw.get("accent", accent), raw["sections"]
    else:
        sections = raw
    if isinstance(sections, str):  # a model that JSON-encoded the array
        try:
            sections = json.loads(sections)
        except ValueError:
            raise PanelError("sections must be a list") from None
    if isinstance(sections, dict):
        sections = [sections]
    if not isinstance(sections, list) or not sections:
        raise PanelError("a panel needs at least one section")
    t = _s(title, 120) or "Panel"
    out_sections = []
    for sec in sections[:MAX_SECTIONS]:
        if not isinstance(sec, dict):
            continue
        kind = _s(sec.get("kind"), 20).lower()
        kind = kind if kind in KINDS else "list"
        s: dict[str, Any] = {"kind": kind}
        for k in ("title", "text"):
            v = _s(sec.get(k))
            if v:
                s[k] = v
        img = https_url(sec.get("image"))
        if img:
            s["image"] = img
        cols = sec.get("columns")
        if isinstance(cols, list):
            s["columns"] = [_s(c, 60) for c in cols[:MAX_COLUMNS]]
        items = sec.get("items")
        if isinstance(items, list):
            s["items"] = [_item(i, kind) for i in items[:MAX_ITEMS]]
        if len(s) > 1:  # a section with no content at all is dropped
            out_sections.append(s)
    if not out_sections:
        raise PanelError("a panel needs at least one valid section")
    panel = {"id": slug(t), "title": t, "subtitle": _s(subtitle, 200),
             "accent": (_s(accent, 12).lower() if _s(accent, 12).lower() in ACCENTS else "blue"), "sections": out_sections}
    if len(json.dumps(panel, ensure_ascii=False)) > MAX_PANEL_BYTES:
        raise PanelError("that panel is too big; make it shorter (fewer or shorter items)")
    return panel
