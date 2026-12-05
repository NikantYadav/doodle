"""FastAPI application (imported by api/index.py)."""
from __future__ import annotations

from typing import Optional

import config
import gemini
import keypool
import session as session_mod
import store as store_mod
from auth import require_key
from ctx import make_ctx
from fastapi import Body, Depends, FastAPI, HTTPException, Query, Request
from fastapi.responses import JSONResponse
from pydantic import BaseModel
from registry import get_registry
from starlette.exceptions import HTTPException as StarletteHTTPException

app = FastAPI(title="Frizz hub", docs_url=None, redoc_url=None, openapi_url=None)


@app.exception_handler(StarletteHTTPException)
async def _http_exc(_: Request, exc: StarletteHTTPException):
    return JSONResponse({"error": exc.detail}, status_code=exc.status_code, headers=getattr(exc, "headers", None))


def base_url(request: Request) -> str:
    proto = request.headers.get("x-forwarded-proto") or request.url.scheme
    host = request.headers.get("x-forwarded-host") or request.headers.get("host") or request.url.netloc
    return f"{proto}://{host}"


# mount plugin routers (e.g. spotify OAuth). Routers must self-check their plugin's config.
for _p in get_registry().plugins.values():
    if getattr(_p, "router", None) is not None:
        app.include_router(_p.router, prefix=f"/api/{_p.name}")


@app.get("/api/health", dependencies=[Depends(require_key)])
async def health():
    reg = get_registry()
    st = store_mod.get_store()
    try:
        keys_summary = keypool.summarise(await keypool.snapshot("session"))
    except Exception as e:  # noqa: BLE001  - health must not fail because the ledger is unreachable
        keys_summary = {"total": len(keypool.configured_keys()), "error": keypool.scrub(f"{type(e).__name__}: {e}")[:200]}
    return {
        "ok": True,
        "plugins": [p.name for p in reg.enabled_plugins()],
        "plugin_status": {
            s.name: {"enabled": s.enabled, "missing_env": s.missing_env, "error": s.error, "tools": s.tools}
            for s in reg.status()
        },
        "store": st.backend,
        "gemini_key": bool(keypool.configured_keys()),
        "gemini_keys": keys_summary,
        "live_model": config.live_model(),
        "text_model": config.text_model(),
        "tz": config.env("FRIZZ_TZ", "Asia/Kolkata"),
    }


@app.get("/api/session", dependencies=[Depends(require_key)])
async def get_session(request: Request, lock: bool = Query(default=True), exclude: Optional[str] = Query(default=None)):
    reg = get_registry()
    ctx = make_ctx(base_url(request))
    setup = await session_mod.build_setup(ctx, reg)
    want_lock = lock and config.env("FRIZZ_LOCK_TOKEN", "1") != "0"
    try:
        tok, key_id = await keypool.run(
            lambda: gemini.mint_token(config.live_model(), lock=want_lock), kind="session", exclude=exclude
        )
    except keypool.AllKeysExhausted as e:
        return JSONResponse({"error": str(e), "retry_after": e.retry_after}, status_code=503,
                            headers={"Retry-After": str(e.retry_after)})
    except gemini.GeminiError as e:
        return JSONResponse({"error": keypool.scrub(e)}, status_code=502)
    return {
        "key_id": key_id,
        "token": tok["name"],
        "ws_url": gemini.ws_url(tok["name"], tok["api_version"]),
        "setup": setup,
        "tool_targets": reg.tool_targets(),
        "token_info": {"api_version": tok["api_version"], "locked": tok["locked"]},
    }


class KeyReport(BaseModel):
    key_id: str
    error: str = ""
    code: Optional[int] = None


@app.post("/api/keys/report", dependencies=[Depends(require_key)])
async def report_key(body: KeyReport):
    """The tablet reports a Live WebSocket failure for the key it was given (see CONTRACT.md)."""
    res = await keypool.report(body.key_id, body.error, body.code)
    if res is None:
        return JSONResponse({"error": "unknown key_id"}, status_code=404)
    return res


@app.get("/api/keys", dependencies=[Depends(require_key)])
async def list_keys():
    return await keypool.keys_report()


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
async def call_tool(name: str, request: Request, body: dict = Body(default={})):
    reg = get_registry()
    if reg.is_device_tool(name):
        return {"error": f"'{name}' runs on the tablet, not the hub"}
    plugin = reg.owner_of(name)
    if plugin is None:
        return JSONResponse({"error": f"unknown tool '{name}'"}, status_code=404)
    missing = plugin.missing_config()
    if missing:
        return {"error": f"plugin '{plugin.name}' is disabled; missing env: {', '.join(missing)}"}
    args = body.get("args") if isinstance(body, dict) else None
    if not isinstance(args, dict):
        args = {}
    try:
        out = await plugin.call(name, args, make_ctx(base_url(request)))
    except Exception as e:  # noqa: BLE001  - surfaced to the model so it can tell the user
        return {"error": str(e) or type(e).__name__}
    if isinstance(out, dict) and out.get("error") and "result" not in out:
        return {"error": str(out["error"])}
    return _normalize(out)


@app.get("/api/events", dependencies=[Depends(require_key)])
async def events(since: int = Query(default=0)):
    from plugins.reminders import due_events  # reminders are served via the plugin's store

    ctx = make_ctx()
    now_ms = config.now_ms()
    return {"events": await due_events(ctx, since, now_ms), "now": now_ms}
