"""FastAPI application (imported by api/index.py)."""
from __future__ import annotations

from typing import Optional

import asyncio
import logging
import time

import config
import gemini
import keypool
import tavily
import session as session_mod
import store as store_mod
from auth import require_key
from ctx import make_ctx
from fastapi import BackgroundTasks, Body, Depends, FastAPI, HTTPException, Query, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel
from registry import get_registry
from starlette.exceptions import HTTPException as StarletteHTTPException

log = logging.getLogger("frizz")
app = FastAPI(title="Frizz hub", docs_url=None, redoc_url=None, openapi_url=None)


class _VercelPathFix:
    """vercel.json rewrites every /api/<x> to the single function /api/index?__path=<x>.
    Depending on the runtime, the app may see the function path instead of the original one,
    so restore the original path from __path (and drop __path from the query string)."""

    def __init__(self, inner):
        self.inner = inner

    async def __call__(self, scope, receive, send):
        if scope.get("type") in ("http", "websocket"):
            from urllib.parse import parse_qsl, urlencode
            pairs = parse_qsl(scope.get("query_string", b"").decode("latin-1"), keep_blank_values=True)
            orig = [v for k, v in pairs if k == "__path"]
            if orig:
                rest = [(k, v) for k, v in pairs if k != "__path"]
                if scope.get("path", "").rstrip("/") in ("/api/index", "/api/index.py", ""):
                    path = "/api/" + orig[-1].lstrip("/")
                    scope = dict(scope, path=path, raw_path=path.encode())
                scope = dict(scope, query_string=urlencode(rest).encode())
        await self.inner(scope, receive, send)


@app.exception_handler(StarletteHTTPException)
async def _http_exc(request: Request, exc: StarletteHTTPException):
    body = {"error": exc.detail}
    if exc.status_code == 404:
        body["path"] = request.url.path  # shows which URL actually reached the hub (helps debug a wrong Hub URL)
    return JSONResponse(body, status_code=exc.status_code, headers=getattr(exc, "headers", None))


def base_url(request: Request) -> str:
    proto = request.headers.get("x-forwarded-proto") or request.url.scheme
    host = request.headers.get("x-forwarded-host") or request.headers.get("host") or request.url.netloc
    return f"{proto}://{host}"


# mount plugin routers (e.g. spotify OAuth). Routers must self-check their plugin's config.
for _p in get_registry().plugins.values():
    if getattr(_p, "router", None) is not None:
        app.include_router(_p.router, prefix=f"/api/{_p.name}")


@app.get("/api/health-public")
async def health_public():
    """Unauthenticated liveness check (no details): open the hub URL in a browser to see it's up."""
    return {"ok": True, "service": "frizz-hub"}


@app.get("/api/health", dependencies=[Depends(require_key)])
async def health():
    reg = get_registry()
    st = store_mod.get_store()
    try:
        keys_summary = await keypool.keys_summary()
        active = await keypool.active_models()
    except Exception as e:  # noqa: BLE001  - health must not fail because the ledger is unreachable
        keys_summary = {"total": len(keypool.configured_keys()), "error": keypool.scrub(f"{type(e).__name__}: {e}")[:200]}
        active = {"text": None, "live": None}
    search = {"provider": "tavily" if tavily.configured() else None, "missing": [] if tavily.configured() else ["TAVILY_API_KEY"]}
    if tavily.configured():
        try:
            search["month"] = await tavily.usage(st)
        except Exception:  # noqa: BLE001
            pass
    try:
        from plugins.spotify import qstash_status

        qstash = await qstash_status(st)
    except Exception as e:  # noqa: BLE001  - health must not fail because of this
        qstash = {"error": type(e).__name__}
    try:
        from plugins.recognize import last_status

        recognize = await last_status(st)
    except Exception as e:  # noqa: BLE001
        recognize = {"error": type(e).__name__}
    return {
        "ok": True,
        "search": search,
        "qstash": qstash,
        "recognize": recognize,
        "plugins": [p.name for p in reg.enabled_plugins()],
        "plugin_status": {
            s.name: {"enabled": s.enabled, "missing_env": s.missing_env, "error": s.error, "tools": s.tools}
            for s in reg.status()
        },
        "store": st.backend,
        "gemini_key": bool(keypool.configured_keys()),
        "gemini_keys": keys_summary,
        "live_model": config.live_model(),   # preferred (first in GEMINI_LIVE_MODELS)
        "text_model": config.text_model(),   # preferred (first in GEMINI_TEXT_MODELS)
        "active_live_model": active["live"],  # what GET /api/session would pick right now (null = none usable)
        "active_text_model": active["text"],  # what the next text call would use right now
        "live_models": config.live_models(),
        "text_models": config.text_models(),
        "tz": config.env("FRIZZ_TZ", "Asia/Kolkata"),
    }


def is_guest(request: Request) -> bool:
    return (request.headers.get("x-frizz-guest") or "").strip().lower() in ("1", "true", "yes", "on")


@app.get("/api/session", dependencies=[Depends(require_key)])
async def get_session(request: Request, lock: bool = Query(default=True), exclude: Optional[str] = Query(default=None)):
    t_start = time.perf_counter()
    reg = get_registry()
    ctx = make_ctx(base_url(request), guest=is_guest(request))
    want_lock = lock and config.env("FRIZZ_LOCK_TOKEN", "1") != "0"
    timing = keypool.start_timing()
    setup_ms = [0.0]

    async def build():
        t = time.perf_counter()
        try:
            # everything in the setup except `model` is independent of the key/model chosen below
            return await session_mod.build_setup(ctx, reg, None)
        finally:
            setup_ms[0] = (time.perf_counter() - t) * 1000

    setup_task = asyncio.ensure_future(build())  # runs while the ledger is read and the token is minted
    try:
        # preferred Live model on the least-utilised usable key; next model only if no key can serve it
        tok, key_id, model = await keypool.run_models(
            lambda m: gemini.mint_token(m, lock=want_lock), config.live_models(), kind="session", exclude=exclude
        )
    except keypool.AllKeysExhausted as e:
        setup_task.cancel()
        return JSONResponse({"error": str(e), "retry_after": e.retry_after}, status_code=503,
                            headers={"Retry-After": str(e.retry_after)})
    except Exception as e:  # noqa: BLE001  - GeminiError or a raw SDK error; never leak a key in the message
        setup_task.cancel()
        return JSONResponse({"error": keypool.scrub(e)}, status_code=502)
    t_wait = time.perf_counter()
    setup = await setup_task
    setup["model"] = f"models/{model}"  # the setup always names the model that was actually minted (also on fallback)
    now_ms = config.now_ms()
    ns_s, exp_s = config.token_windows()
    body = {
        "key_id": key_id,
        "model": model,
        "token": tok["name"],
        "ws_url": gemini.ws_url(tok["name"], tok["api_version"]),
        "setup": setup,
        "tool_targets": reg.tool_targets(ctx.guest),
        "token_info": {"api_version": tok["api_version"], "locked": tok["locked"]},
        "new_session_expires_at": tok.get("new_session_expires_at") or now_ms + int(ns_s * 1000),
        "expires_at": tok.get("expires_at") or now_ms + int(exp_s * 1000),
    }
    total = (time.perf_counter() - t_start) * 1000
    book = timing["after_ms"] + (time.perf_counter() - t_wait) * 1000
    st = (f"ledger;dur={timing['pick_ms']:.1f}, mint;dur={timing['fn_ms']:.1f}, setup;dur={setup_ms[0]:.1f}, "
          f"bookkeeping;dur={book:.1f}, total;dur={total:.1f}")
    return JSONResponse(body, headers={"Server-Timing": st})


class KeyReport(BaseModel):
    key_id: str
    error: str = ""
    code: Optional[int] = None
    model: Optional[str] = None  # optional: the Live model the tablet was using (else inferred from the minted record)


@app.post("/api/keys/report", dependencies=[Depends(require_key)])
async def report_key(body: KeyReport):
    """The tablet reports a Live WebSocket failure for the key it was given (see CONTRACT.md)."""
    res = await keypool.report(body.key_id, body.error, body.code, body.model)
    if res is None:
        return JSONResponse({"error": "unknown key_id"}, status_code=404)
    return res


@app.get("/api/keys", dependencies=[Depends(require_key)])
async def list_keys():
    return await keypool.keys_report()


# lookups whose answer belongs on screen: the nudge sits next to the data, where the model reads it
SHOW_AFTER = {"get_weather", "web_search", "lifeos_read"}
SHOW_HINT = "Now call show_panel with this before speaking."


def _normalize(out) -> dict:
    """Plugin return value -> {"result": {...}, "ui"?: {...}} (result is always an object)."""
    if not isinstance(out, dict):
        return {"result": {"value": out}}
    if "result" in out or "ui" in out:
        res = out.get("result", {})
        resp = {"result": res if isinstance(res, dict) else {"value": res}}
        if out.get("ui"):
            resp["ui"] = out["ui"]
        return resp
    return {"result": out}


@app.post("/api/tools/{name}", dependencies=[Depends(require_key)])
async def call_tool(name: str, request: Request, background: BackgroundTasks, body: dict = Body(default={})):
    reg = get_registry()
    if reg.is_device_tool(name):
        return {"error": f"'{name}' runs on the tablet, not the hub"}
    plugin = reg.owner_of(name)
    if plugin is None:
        return JSONResponse({"error": f"unknown tool '{name}'"}, status_code=404)
    if is_guest(request) and plugin.blocks_in_guest(name):
        return {"error": "Guest mode is on"}
    missing = plugin.missing_config()
    if missing:
        return {"error": f"plugin '{plugin.name}' is disabled; missing env: {', '.join(missing)}"}
    args = body.get("args") if isinstance(body, dict) else None
    if not isinstance(args, dict):
        args = {}
    ctx = make_ctx(base_url(request), guest=is_guest(request))
    try:
        out = await plugin.call(name, args, ctx)
    except Exception as e:  # noqa: BLE001  - surfaced to the model so it can tell the user
        return {"error": str(e) or type(e).__name__}
    finally:
        for fn in ctx.after:  # housekeeping the plugin asked for: runs after the reply, so the answer is not delayed
            background.add_task(fn)
    if isinstance(out, dict) and out.get("error") and "result" not in out:
        return {"error": str(out["error"]), **({"code": out["code"]} if out.get("code") else {})}
    resp = _normalize(out)
    if name in SHOW_AFTER and reg.owner_of("show_panel") is not None:
        resp["result"] = {**resp["result"], "screen": SHOW_HINT}
    return resp


@app.get("/api/events", dependencies=[Depends(require_key)])
async def events(request: Request, since: int = Query(default=0)):
    from plugins.reminders import due_events  # reminders are served via the plugin's store

    ctx = make_ctx(guest=is_guest(request))
    now_ms = int(ctx.now().timestamp() * 1000)
    out = await due_events(ctx, since, now_ms)
    body = {"events": out, "now": now_ms}
    asked = request.query_params.get("nudges") == "1" or request.query_params.get("today") == "1"
    lifeos = get_registry().plugins.get("lifeos")
    if asked and not ctx.guest and lifeos is not None:
        if lifeos.missing_config():
            body["lifeos"] = {"status": "off"}
        else:
            try:
                from plugins.lifeos.nudges import for_tablet

                events, info = await for_tablet(ctx, now_ms, request.query_params)
                out += events
                body["lifeos"] = info
            except Exception as e:  # noqa: BLE001  - reminders must be delivered whatever LifeOS does
                log.warning("LifeOS nudges failed: %s", type(e).__name__)
                body["lifeos"] = {"status": "error"}
    return body


# Wrap last so it sees requests before routing.
app = _VercelPathFix(app)  # type: ignore[assignment]
