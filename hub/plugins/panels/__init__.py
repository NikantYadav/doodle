"""panels: simple structured screens (plans, comparisons, recipes, checklists...) shown natively on the tablet.

show_panel creates or replaces a panel (same title = same panel, so Frizz can UPDATE it as the talk evolves),
manage_panels lists/opens/pins/unpins/deletes. Recent and pinned panels persist in the store. Routes:
GET /api/panels -> {"pinned":[Panel]} (home screen), POST /api/panels/{id}/check (checklist ticks).
Free-form visuals (diagrams, pictures, animation) use the `display` tool instead (plugins/display).
"""
from __future__ import annotations

from typing import Any, Optional

from fastapi import APIRouter, Body, Depends, Request
from fastapi.responses import JSONResponse

import fuzzy
import store as store_mod
from auth import require_key
from registry import BasePlugin

from .model import ACCENTS, KINDS, PanelError, sanitize_panel

KEY = "panels:v1"
MAX_RECENT, MAX_PINNED = 10, 6


async def load(store) -> dict:
    d = await store.get(KEY, None)
    d = d if isinstance(d, dict) else {}
    return {"recent": d.get("recent") if isinstance(d.get("recent"), list) else [],
            "pinned": d.get("pinned") if isinstance(d.get("pinned"), list) else []}


def find(d: dict, name: str, pools=("pinned", "recent")) -> Optional[dict]:
    allp = [p for k in pools for p in d[k]]
    n = (name or "").strip().lower()
    for p in allp:
        if p["id"] == n or p["title"].lower() == n:
            return p
    return fuzzy.best_match(name, allp, key=lambda p: p["title"], threshold=0.5) if n else None


def _guest(request: Request) -> bool:
    return (request.headers.get("x-frizz-guest") or "").strip().lower() in ("1", "true", "yes", "on")


router = APIRouter()


@router.get("", dependencies=[Depends(require_key)])
@router.get("/", dependencies=[Depends(require_key)], include_in_schema=False)
async def pinned(request: Request):
    if _guest(request):
        return {"pinned": []}
    return {"pinned": (await load(store_mod.get_store()))["pinned"]}


@router.post("/{pid}/check", dependencies=[Depends(require_key)])
async def check(pid: str, request: Request, body: dict = Body(default={})):
    if _guest(request):
        return JSONResponse({"error": "Guest mode is on"}, status_code=403)
    sec, item, done = body.get("section"), body.get("item"), body.get("done")
    if not (isinstance(sec, int) and isinstance(item, int) and not isinstance(sec, bool) and not isinstance(item, bool)
            and isinstance(done, bool)):
        return JSONResponse({"error": "section and item must be integers and done a boolean"}, status_code=400)
    store = store_mod.get_store()
    d = await load(store)
    hit = False
    for pool in ("pinned", "recent"):
        for p in d[pool]:
            if p.get("id") != pid:
                continue
            try:
                it = p["sections"][sec]["items"][item]
            except (IndexError, KeyError, TypeError):
                return JSONResponse({"error": "no such item"}, status_code=404)
            if sec < 0 or item < 0:
                return JSONResponse({"error": "no such item"}, status_code=404)
            it["done"] = done
            hit = True
    if not hit:
        return JSONResponse({"error": "unknown panel"}, status_code=404)
    await store.set(KEY, d)
    return {"ok": True}


ITEM_SCHEMA = {"type": "object", "properties": {
    "title": {"type": "string"}, "detail": {"type": "string"}, "value": {"type": "string"}, "number": {"type": "number"},
    "max": {"type": "number"}, "done": {"type": "boolean"}, "cells": {"type": "array", "items": {"type": "string"}},
    "say": {"type": "string"}}}


class Plugin(BasePlugin):
    name = "panels"
    description = "Show generated info panels."
    router = router
    guest_blocked = {"manage_panels"}
    tools = [
        {
            "name": "show_panel",
            "description": "Show a data panel (same title replaces it): plans, comparisons, recipes, checklists, trackers.",
            "parameters": {"type": "object", "properties": {
                "title": {"type": "string"}, "subtitle": {"type": "string"},
                "accent": {"type": "string", "enum": list(ACCENTS)},
                "sections": {"type": "array", "items": {"type": "object", "properties": {
                    "kind": {"type": "string", "enum": list(KINDS)}, "title": {"type": "string"}, "text": {"type": "string"},
                    "image": {"type": "string"}, "columns": {"type": "array", "items": {"type": "string"}},
                    "items": {"type": "array", "items": ITEM_SCHEMA}}}}},
                "required": ["title", "sections"]},
        },
        {
            "name": "manage_panels",
            "description": "List, open, pin, unpin or delete saved panels.",
            "parameters": {"type": "object", "properties": {
                "action": {"type": "string", "enum": ["list", "open", "pin", "unpin", "delete"]},
                "name": {"type": "string"}}, "required": ["action"]},
        },
    ]

    async def system_prompt_snippet(self, ctx):
        s = ("Screens: when something is easier to see than hear (plans, comparisons, recipes, itineraries, checklists, trackers) use "
             "show_panel and speak only a short summary; update it with the SAME title as the talk evolves. show_panel is for structured "
             "info to keep (tickable checklists); use display for pictures, diagrams and anything free-form.")
        return s if ctx.guest else s + " manage_panels saves or removes panels."

    async def call(self, name, args, ctx):
        store = ctx.store
        if name == "show_panel":
            try:
                panel = sanitize_panel(args.get("sections"), args.get("title", ""), args.get("subtitle", ""), args.get("accent", ""))
            except PanelError as e:
                return {"error": str(e)}
            if not ctx.guest:  # guests leave no trace
                d = await load(store)
                d["recent"] = [panel] + [p for p in d["recent"] if p["id"] != panel["id"]][:MAX_RECENT - 1]
                d["pinned"] = [panel if p["id"] == panel["id"] else p for p in d["pinned"]]
                await store.set(KEY, d)
            return {"result": {"shown": panel["title"], "sections": len(panel["sections"]),
                               "note": "Now give a one or two sentence spoken summary."}, "ui": {"type": "panel", "panel": panel}}
        if name == "manage_panels":
            return await self._manage(args, ctx)
        return {"error": f"unknown tool {name}"}

    async def _manage(self, args: dict, ctx) -> dict:
        store = ctx.store
        action = str(args.get("action") or "").lower()
        name = str(args.get("name") or "").strip()
        d = await load(store)
        if action == "list":
            return {"result": {"pinned": [p["title"] for p in d["pinned"]],
                               "recent": [p["title"] for p in d["recent"] if p["id"] not in {q["id"] for q in d["pinned"]}]}}
        if action not in ("open", "pin", "unpin", "delete"):
            return {"error": "action must be list, open, pin, unpin or delete"}
        target = find(d, name) if name else (d["recent"][0] if d["recent"] else None)
        if target is None:
            return {"error": f"no saved panel{' called ' + repr(name) if name else ''}"}
        if action == "open":
            d["recent"] = [target] + [p for p in d["recent"] if p["id"] != target["id"]]
            await store.set(KEY, d)
            return {"result": {"opened": target["title"]}, "ui": {"type": "panel", "panel": target}}
        if action == "pin":
            if any(p["id"] == target["id"] for p in d["pinned"]):
                return {"result": {"pinned": target["title"], "note": "already pinned"}}
            if len(d["pinned"]) >= MAX_PINNED:
                return {"error": f"you can pin at most {MAX_PINNED} panels; unpin one first"}
            d["pinned"].append(target)
        elif action == "unpin":
            d["pinned"] = [p for p in d["pinned"] if p["id"] != target["id"]]
        else:
            d["pinned"] = [p for p in d["pinned"] if p["id"] != target["id"]]
            d["recent"] = [p for p in d["recent"] if p["id"] != target["id"]]
        await store.set(KEY, d)
        return {"result": {action + ("ned" if action in ("pin",) else "d" if action != "unpin" else "ned"): target["title"]}}
