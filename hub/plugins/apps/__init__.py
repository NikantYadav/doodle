"""apps: Frizz can build ANY screen. The hub's text model writes one self-contained HTML document (see prompt.py), the tablet
runs it in a sandboxed WebView with no network and a tiny `window.frizz` bridge.

Tools only create/modify records and return at once; the generation itself runs inside POST /api/apps/{id}/build (core.py)
so that it gets a whole request's time budget. Panels remain the instant path for simple structured info.
"""
from __future__ import annotations

import json
from typing import Optional

import fuzzy
from registry import BasePlugin

from . import core

APP_NAMES = ["list", "open", "pin", "unpin", "delete", "undo"]


class Plugin(BasePlugin):
    name = "apps"
    description = "Build custom screens and mini apps."
    router = core.router
    guest_blocked = {"manage_apps"}
    tools = [
        {
            "name": "build_app",
            "description": "Build a custom app on screen: game, simulator, visualisation, tool, animation, lesson, dashboard. Appears in seconds.",
            "parameters": {"type": "object", "properties": {
                "request": {"type": "string"},
                "data": {"type": "string", "description": "Facts the app needs."}},
                "required": ["request"]},
        },
        {
            "name": "edit_app",
            "description": "Change an app (default: latest) and rebuild it; the old version is kept.",
            "parameters": {"type": "object", "properties": {
                "request": {"type": "string"}, "app_id": {"type": "string"}}, "required": ["request"]},
        },
        {
            "name": "manage_apps",
            "description": "List, open, pin, unpin, delete or undo saved apps.",
            "parameters": {"type": "object", "properties": {
                "action": {"type": "string", "enum": APP_NAMES}, "name": {"type": "string"}},
                "required": ["action"]},
        },
    ]

    async def system_prompt_snippet(self, ctx):
        s = ("Apps: for games, simulators, visualisations, custom tools, animations, lessons, dashboards call build_app with a detailed "
             "request and the needed facts in data; say in one short sentence that you are building it, then stop. edit_app changes it.")
        return s if ctx.guest else s + " manage_apps opens, pins, deletes or undoes saved apps."

    async def call(self, name, args, ctx):
        store = ctx.store
        if name == "build_app":
            req = str(args.get("request") or "").strip()
            if len(req) < 3:
                return {"error": "tell me what to build"}
            data = args.get("data")
            data = data if isinstance(data, str) else (json.dumps(data, ensure_ascii=False) if data else "")
            rec = await core.create(store, req, data, ctx.guest)
            return self._started(rec)
        if name == "edit_app":
            req = str(args.get("request") or "").strip()
            if len(req) < 3:
                return {"error": "tell me what to change"}
            rec = await self._target(ctx, str(args.get("app_id") or "").strip())
            if rec is None:
                return {"error": "there is no app to change yet; use build_app first"}
            if not rec.get("html"):
                return {"error": "that app has not been built yet"}
            if core.is_busy(rec):
                return {"error": "that app is still being built; wait for it to finish"}
            return self._started(await core.start_edit(store, rec, req, ""))
        if name == "manage_apps":
            return await self._manage(ctx, str(args.get("action") or "").lower(), str(args.get("name") or "").strip())
        return {"error": f"unknown tool {name}"}

    @staticmethod
    def _started(rec: dict) -> dict:
        return {"result": {"app_id": rec["id"], "status": "building", "note": "Say one short sentence that it is being built."},
                "ui": core.card(rec)}

    async def _target(self, ctx, app_id: str) -> Optional[dict]:
        store = ctx.store
        if app_id and core.ID_RE.match(app_id):
            rec = await core.load(store, app_id)
            return rec if rec and bool(rec.get("guest")) == ctx.guest else None
        if ctx.guest:
            gid = await store.get("apps:guest:latest")
            return await core.load(store, gid) if gid else None
        ix = await core.index(store)
        for it in ix["items"]:
            rec = await core.load(store, it["id"])
            if rec:
                return rec
        return None

    async def _manage(self, ctx, action: str, name: str) -> dict:
        store = ctx.store
        ix = await core.index(store)
        if action == "list":
            return {"result": {"apps": [i["title"] for i in ix["items"][:15]], "pinned": [i["title"] for i in ix["items"] if i["id"] in ix["pinned"]]}}
        if action not in APP_NAMES:
            return {"error": f"action must be one of {', '.join(APP_NAMES)}"}
        item = fuzzy.best_match(name, ix["items"], key=lambda i: i["title"], threshold=0.45) if name else (ix["items"][0] if ix["items"] else None)
        if item is None:
            return {"error": f"no saved app{' called ' + repr(name) if name else ''}"}
        rec = await core.load(store, item["id"])
        if rec is None:
            ix["items"] = [i for i in ix["items"] if i["id"] != item["id"]]
            await store.set("apps:index", ix)
            return {"error": "that app no longer exists"}
        if action == "open":
            await core.touch_index(store, rec)
            return {"result": {"opened": rec["title"]}, "ui": core.card(rec)}
        if action == "pin":
            if item["id"] not in ix["pinned"]:
                ix["pinned"].append(item["id"])
        elif action == "unpin":
            ix["pinned"] = [i for i in ix["pinned"] if i != item["id"]]
        elif action == "delete":
            ix["pinned"] = [i for i in ix["pinned"] if i != item["id"]]
            ix["items"] = [i for i in ix["items"] if i["id"] != item["id"]]
            for w in ("", "state", "prev", "lock"):
                await store.delete(core._key(item["id"], w))
        elif action == "undo":
            prev = await store.get(core._key(item["id"], "prev"))
            if not isinstance(prev, dict) or not prev.get("html"):
                return {"error": "there is no earlier version to go back to"}
            cur = {"html": rec["html"], "title": rec.get("title"), "emoji": rec.get("emoji"), "version": rec.get("version", 0)}
            rec.update(html=prev["html"], title=prev.get("title") or rec["title"], emoji=prev.get("emoji") or rec.get("emoji"),
                       version=int(rec.get("version", 0)) + 1, status="ready", error=None)
            await store.set(core._key(item["id"], "prev"), cur)  # undo twice = redo
            await core.save(store, rec)
            await core.touch_index(store, rec)
            return {"result": {"restored": rec["title"]}, "ui": core.card(rec)}
        await store.set("apps:index", ix)
        return {"result": {{"pin": "pinned", "unpin": "unpinned", "delete": "deleted"}[action]: item["title"]}}
