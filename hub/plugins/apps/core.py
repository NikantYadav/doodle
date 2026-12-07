"""Generated apps: storage, the build job (lock, budget, repair) and the HTTP routes.

Flow: the model calls build_app (instant, creates a `building` record) -> the tablet calls POST /api/apps/{id}/build ->
THIS request runs the generation (1 model call, at most 1 repair, within the Vercel time limit) -> tablet loads the app.

Store keys:  apps:<id> (meta + html)   apps:<id>:state (app's own saved JSON)   apps:<id>:prev (previous version, for undo)
             apps:<id>:lock (job lock, short TTL)   apps:index {"items":[{id,title,emoji,at,guest}], "pinned":[ids]}
"""
from __future__ import annotations

import asyncio
import json
import re
import secrets
import time
from typing import Any, Optional

from fastapi import APIRouter, Body, Depends, Request
from fastapi.responses import JSONResponse

import config
import gemini
import store as store_mod
from auth import require_key

from . import prompt, validate

ID_RE = re.compile(r"^[a-f0-9]{8,32}$")
MAX_STATE_BYTES = 64 * 1024
MAX_APPS = 30
LOCK_TTL_S = 70            # > the 60 s function limit: a dead generator's lock expires on its own (stale-lock recovery)
STALE_BUILD_S = 300        # a record stuck in "building" this long may be started again
GUEST_TTL_S = 3600
MIN_REPAIR_S = 18          # no second model call unless this much of the budget is left
log_name = "frizz.apps"


def budget_s() -> float:
    try:
        return max(15.0, min(56.0, float(config.env("FRIZZ_APP_BUDGET_S", "50") or 50)))
    except ValueError:
        return 50.0


def _key(id_: str, what: str = "") -> str:
    return f"apps:{id_}" + (f":{what}" if what else "")


def new_id() -> str:
    return secrets.token_hex(6)


def guest_of(request: Request) -> bool:
    return (request.headers.get("x-frizz-guest") or "").strip().lower() in ("1", "true", "yes", "on")


def short_title(request: str) -> str:
    t = re.sub(r"\s+", " ", request).strip().rstrip(".!?")
    return (t[:1].upper() + t[1:])[:40] or "New app"


def public(rec: dict, state: Any = None) -> dict:
    """The App object of the contract."""
    return {"id": rec["id"], "title": rec.get("title", ""), "emoji": rec.get("emoji", "✨"), "version": rec.get("version", 0),
            "status": rec.get("status", "building"), "html": rec.get("html", ""), "state": state, "error": rec.get("error")}


def card(rec: dict) -> dict:
    return {"type": "app", "app_id": rec["id"], "title": rec.get("title", ""), "emoji": rec.get("emoji", "✨"),
            "status": rec.get("status", "building"), "version": rec.get("version", 0)}


# ----------------------------------------------------------------------------- storage
async def load(store, id_: str) -> Optional[dict]:
    rec = await store.get(_key(id_))
    return rec if isinstance(rec, dict) and rec.get("id") == id_ else None


async def save(store, rec: dict) -> None:
    await store.set(_key(rec["id"]), rec, ttl=GUEST_TTL_S if rec.get("guest") else None)


async def index(store) -> dict:
    d = await store.get("apps:index", None)
    d = d if isinstance(d, dict) else {}
    return {"items": d.get("items") if isinstance(d.get("items"), list) else [], "pinned": d.get("pinned") if isinstance(d.get("pinned"), list) else []}


async def touch_index(store, rec: dict) -> None:
    """Record/refresh an owner app in the recent list (guest apps are never listed). Evicts the oldest unpinned beyond MAX_APPS."""
    if rec.get("guest"):
        return
    ix = await index(store)
    ix["items"] = [{"id": rec["id"], "title": rec.get("title", ""), "emoji": rec.get("emoji", "✨"), "at": int(time.time())}] + \
        [i for i in ix["items"] if i.get("id") != rec["id"]]
    drop = [i for i in ix["items"][MAX_APPS:] if i["id"] not in ix["pinned"]]
    ix["items"] = ix["items"][:MAX_APPS] + [i for i in ix["items"][MAX_APPS:] if i["id"] in ix["pinned"]]
    await store.set("apps:index", ix)
    for i in drop:
        for w in ("", "state", "prev", "lock"):
            await store.delete(_key(i["id"], w))


# ----------------------------------------------------------------------------- job control (called by the tools)
async def create(store, request: str, data: str, guest: bool) -> dict:
    rec = {"id": new_id(), "title": short_title(request), "emoji": "✨", "version": 0, "status": "building", "html": "", "error": None,
           "kind": "build", "request": request[:2000], "data": data[:8000], "guest": guest, "repaired": [], "created": time.time(),
           "started": time.time()}
    await save(store, rec)
    if guest:
        await store.set("apps:guest:latest", rec["id"], ttl=GUEST_TTL_S)
    else:
        await touch_index(store, rec)
    return rec


async def start_edit(store, rec: dict, request: str, data: str) -> dict:
    rec.update(status="building", kind="edit", request=request[:2000], data=data[:8000], error=None, started=time.time())
    await save(store, rec)
    return rec


def is_busy(rec: dict) -> bool:
    return rec.get("status") == "building" and time.time() - float(rec.get("started") or 0) < STALE_BUILD_S


# ----------------------------------------------------------------------------- generation
async def _call_model(system: str, user: str, timeout: float) -> str:
    out = await asyncio.wait_for(
        gemini.generate_text(user, system=system, models=config.app_models(), max_tokens=32000,
                             thinking=config.env("FRIZZ_APP_THINKING", "low") or None, first_token_s=15, fast_fallback=True), timeout)
    return validate.extract_document(out["text"])


async def generate(rec: dict, store, deadline: float) -> tuple[Optional[str], Optional[str]]:
    """ONE model call, plus at most ONE repair call when the first result is invalid and time remains.
    Returns (document, error)."""
    kind = rec.get("kind", "build")
    cur = rec.get("html", "")
    first_kind = kind if kind in ("build", "edit", "repair") else "build"
    user = prompt.user_prompt(first_kind, rec.get("request", ""), rec.get("data", ""), cur, rec.get("repair_error", ""))
    try:
        doc = await _call_model(prompt.SYSTEM, user, max(5.0, deadline - time.monotonic() - 2))
    except asyncio.TimeoutError:
        return None, "The model took too long to write this app. Try a simpler request."
    except gemini.GeminiError as e:
        return None, f"The app could not be generated: {e}"
    probs = validate.problems(doc)
    if not probs:
        return doc, None
    left = deadline - time.monotonic()
    if left < MIN_REPAIR_S:
        return None, "The generated app was not valid (" + probs[0] + ") and there was no time to fix it. Try again."
    fix = prompt.user_prompt("fix", rec.get("request", ""), current_html=doc[:200_000], problems=probs[:6])
    try:
        doc2 = await _call_model(prompt.SYSTEM, fix, max(5.0, left - 2))
    except asyncio.TimeoutError:
        return None, "The model took too long to fix the app. Try again."
    except gemini.GeminiError as e:
        return None, f"The app could not be generated: {e}"
    probs = validate.problems(doc2)
    if probs:
        return None, "The generated app was not valid (" + probs[0] + "). Try again."
    return doc2, None


async def run_build(store, id_: str, guest: bool) -> tuple[int, dict]:
    """POST /api/apps/{id}/build. Idempotent: ready apps return at once; concurrent callers wait for the one generator."""
    t0 = time.monotonic()
    deadline = t0 + budget_s()
    rec = await load(store, id_)
    if rec is None or bool(rec.get("guest")) != guest:
        return 404, {"error": "unknown app"}
    lock_key = _key(id_, "lock")
    while True:
        rec = await load(store, id_) or rec
        if rec.get("status") == "ready":
            return 200, {"app": public(rec, await store.get(_key(id_, "state")))}
        if rec.get("status") == "failed":
            return 200, {"error": rec.get("error") or "this app could not be built"}
        if not await store.get(lock_key) and await store.incr(lock_key, ttl=LOCK_TTL_S) == 1:
            break  # we are the generator
        if time.monotonic() > deadline - 1:
            return 200, {"error": "this app is still being built; ask again in a few seconds"}
        await asyncio.sleep(1.5)
    try:
        rec = await load(store, id_) or rec
        if rec.get("status") != "building":  # finished by someone else between our check and the lock
            return await _after(store, rec)
        doc, err = await generate(rec, store, deadline)
        rec = await load(store, id_) or rec
        if doc is None:
            await _fail(store, rec, err or "failed")
            return 200, {"error": err or "this app could not be built"}
        await _finish(store, rec, doc)
        return await _after(store, await load(store, id_))
    finally:
        await store.delete(lock_key)


async def _after(store, rec: Optional[dict]) -> tuple[int, dict]:
    if rec is None:
        return 404, {"error": "unknown app"}
    if rec.get("error") and rec.get("status") != "ready":
        return 200, {"error": rec["error"]}
    return 200, {"app": public(rec, await store.get(_key(rec["id"], "state"))), **({"warning": rec["error"]} if rec.get("error") else {})}


async def _finish(store, rec: dict, doc: str) -> None:
    title, emoji = validate.title_and_emoji(doc, rec.get("title", ""))
    if rec.get("html"):  # keep the version we replace, for undo
        await store.set(_key(rec["id"], "prev"), {"html": rec["html"], "title": rec.get("title"), "emoji": rec.get("emoji"),
                                                   "version": rec.get("version", 0)}, ttl=GUEST_TTL_S if rec.get("guest") else None)
    rec.update(html=doc, title=title, emoji=emoji, version=int(rec.get("version", 0)) + 1, status="ready", error=None, kind="build",
               repair_error="")
    await save(store, rec)
    await touch_index(store, rec)


async def _fail(store, rec: dict, err: str) -> None:
    if rec.get("html"):  # an edit/repair that failed must not break the working app
        rec.update(status="ready", error=err)
    else:
        rec.update(status="failed", error=err)
    await save(store, rec)


async def report_error(store, id_: str, version: Any, message: str, guest: bool) -> dict:
    """The tablet saw a JS error within 5 s of load. ONE automatic repair per version."""
    rec = await load(store, id_)
    if rec is None or bool(rec.get("guest")) != guest:
        return {"repair": False}
    if not isinstance(version, int) or version != rec.get("version") or rec.get("status") != "ready" or version in rec.get("repaired", []):
        return {"repair": False}
    rec["repaired"] = list(rec.get("repaired", [])) + [version]
    rec.update(status="building", kind="repair", repair_error=re.sub(r"\s+", " ", str(message))[:600], error=None, started=time.time())
    await save(store, rec)
    return {"repair": True}


# ----------------------------------------------------------------------------- routes
router = APIRouter()
_ID_ERR = JSONResponse({"error": "unknown app"}, status_code=404)


@router.get("", dependencies=[Depends(require_key)])
@router.get("/", dependencies=[Depends(require_key)], include_in_schema=False)
async def list_pinned(request: Request):
    if guest_of(request):
        return {"pinned": []}
    store = store_mod.get_store()
    ix = await index(store)
    by_id = {i["id"]: i for i in ix["items"]}
    return {"pinned": [{"id": i, "title": by_id[i]["title"], "emoji": by_id[i].get("emoji", "✨")} for i in ix["pinned"] if i in by_id]}


@router.get("/{app_id}", dependencies=[Depends(require_key)])
async def get_app(app_id: str, request: Request):
    store = store_mod.get_store()
    rec = await load(store, app_id) if ID_RE.match(app_id) else None
    if rec is None or bool(rec.get("guest")) != guest_of(request):
        return _ID_ERR
    return {"app": public(rec, await store.get(_key(app_id, "state")))}


@router.post("/{app_id}/build", dependencies=[Depends(require_key)])
async def build(app_id: str, request: Request):
    if not ID_RE.match(app_id):
        return _ID_ERR
    code, body = await run_build(store_mod.get_store(), app_id, guest_of(request))
    return JSONResponse(body, status_code=code)


@router.put("/{app_id}/state", dependencies=[Depends(require_key)])
async def put_state(app_id: str, request: Request, body: dict = Body(default={})):
    store = store_mod.get_store()
    rec = await load(store, app_id) if ID_RE.match(app_id) else None
    if rec is None or bool(rec.get("guest")) != guest_of(request):
        return _ID_ERR
    if "state" not in body:
        return JSONResponse({"error": "body must be {\"state\": ...}"}, status_code=400)
    raw = json.dumps(body["state"], ensure_ascii=False)
    if len(raw.encode("utf-8")) > MAX_STATE_BYTES:
        return JSONResponse({"error": "state is larger than 64 KB"}, status_code=413)
    await store.set(_key(app_id, "state"), body["state"], ttl=GUEST_TTL_S if rec.get("guest") else None)
    return {"ok": True}


@router.post("/{app_id}/error", dependencies=[Depends(require_key)])
async def post_error(app_id: str, request: Request, body: dict = Body(default={})):
    if not ID_RE.match(app_id):
        return _ID_ERR
    return await report_error(store_mod.get_store(), app_id, body.get("version"), str(body.get("message") or ""), guest_of(request))
