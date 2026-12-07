import asyncio
import json
import re

import httpx
import pytest

import config
import gemini
from conftest import HEADERS
from plugins.apps import core, prompt, validate

G = {**HEADERS, "X-Frizz-Guest": "1"}


def good_doc(title="Tide Pool", emoji="🌊", extra=""):
    body = "<p>" + "content " * 60 + "</p>"
    return (f"<!DOCTYPE html><html><head><meta charset='utf-8'><title>{title}</title><meta name='emoji' content='{emoji}'>"
            f"<style>:root{{--bg:#fff}}[data-theme=dark]{{--bg:#000}}</style></head><body>{body}"
            f"<svg xmlns='http://www.w3.org/2000/svg' width='10' height='10'><circle r='4'/></svg>"
            f"<script>document.documentElement.dataset.theme=window.frizz.theme;{extra}</script></body></html>")


class Model:
    """Fake text model: pops outputs per call; records (prompt, models)."""

    def __init__(self, *outs, delay=0.0):
        self.outs, self.calls, self.delay = list(outs), [], delay

    async def __call__(self, prompt_, system=None, search=False, json_mode=False, model=None, models=None, max_tokens=None, **kw):
        self.calls.append({"prompt": prompt_, "system": system, "models": models, "max_tokens": max_tokens})
        if self.delay:
            await asyncio.sleep(self.delay)
        out = self.outs.pop(0) if len(self.outs) > 1 else self.outs[0]
        if isinstance(out, Exception):
            raise out
        return {"text": out, "sources": []}


@pytest.fixture
def model(monkeypatch):
    def install(*outs, delay=0.0):
        m = Model(*outs, delay=delay)
        monkeypatch.setattr(gemini, "generate_text", m)
        return m
    return install


def tool(client, tool_name, headers=HEADERS, **a):
    return client.post(f"/api/tools/{tool_name}", headers=headers, json={"args": a}).json()


def build_now(client, app_id, headers=HEADERS):
    return client.post(f"/api/apps/{app_id}/build", headers=headers)


def new_app(client, headers=HEADERS, **a):
    j = tool(client, "build_app", headers=headers, request="a calm tide pool simulator", **a)
    return j["ui"]["app_id"], j


# ----------------------------------------------------------------------------- tools + build
def test_build_app_returns_building_card_at_once(client, model):
    m = model(good_doc())
    aid, j = new_app(client, data="some context")
    assert j["result"] == {"app_id": aid, "status": "building", "note": j["result"]["note"]}
    assert j["ui"]["type"] == "app" and j["ui"]["status"] == "building" and j["ui"]["title"]
    assert m.calls == []                                   # the tool itself never calls the model
    got = client.get(f"/api/apps/{aid}", headers=HEADERS).json()["app"]
    assert got["status"] == "building" and got["html"] == "" and got["version"] == 0


def test_build_runs_generation_once_and_is_idempotent(client, model):
    m = model(good_doc())
    aid, _ = new_app(client, data='{"facts": [1,2]}')
    r = build_now(client, aid).json()["app"]
    assert r["status"] == "ready" and r["version"] == 1 and r["title"] == "Tide Pool" and r["emoji"] == "🌊" and "window.frizz" in r["html"]
    assert len(m.calls) == 1
    assert m.calls[0]["models"] == ["gemini-3.8-flash", "gemini-4-hydrogen", "gemini-3.6-flash", "gemini-3.5-flash-lite"]
    assert "tide pool simulator" in m.calls[0]["prompt"] and '"facts"' in m.calls[0]["prompt"]       # conversation context passed on
    assert build_now(client, aid).json()["app"]["version"] == 1 and len(m.calls) == 1                   # idempotent
    assert client.get(f"/api/apps/{aid}", headers=HEADERS).json()["app"]["html"] == r["html"]


def test_app_models_env_and_one_call_through_the_key_pool(client, monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEYS", "AIzaTestKeyAAAAAAAAAAAAAAAAAAAA1")
    monkeypatch.setenv("GEMINI_APP_MODELS", "app-one,app-two")
    seen = []

    async def once(prompt_, system, search, json_mode, model, max_tokens=None, **kw):
        seen.append((model, max_tokens))
        return {"text": good_doc(), "sources": []}

    monkeypatch.setattr(gemini, "_generate_text_once", once)
    aid, _ = new_app(client)
    assert build_now(client, aid).json()["app"]["status"] == "ready"
    assert seen == [("app-one", 32000)]                     # strongest model first, exactly one request
    assert config.app_models() == ["app-one", "app-two"]
    monkeypatch.delenv("GEMINI_APP_MODELS")
    assert config.app_models()[0] == "gemini-3.8-flash"


def test_invalid_output_gets_exactly_one_repair(client, model):
    bad = good_doc(extra="fetch('https://x.example/a')")
    m = model(bad, good_doc())
    aid, _ = new_app(client)
    assert build_now(client, aid).json()["app"]["status"] == "ready"
    assert len(m.calls) == 2 and "rejected" in m.calls[1]["prompt"] and "fetch" in m.calls[1]["prompt"]
    m2 = model(bad)   # always bad
    aid2, _ = new_app(client)
    j = build_now(client, aid2).json()
    assert "error" in j and len(m2.calls) == 2              # one build + one repair, never more
    assert client.get(f"/api/apps/{aid2}", headers=HEADERS).json()["app"]["status"] == "failed"
    assert build_now(client, aid2).json()["error"] == j["error"]   # failed stays failed, no new model calls
    assert len(m2.calls) == 2


def test_truncated_output_is_detected(client, model):
    m = model(good_doc()[:-30], good_doc())
    aid, _ = new_app(client)
    assert build_now(client, aid).json()["app"]["status"] == "ready" and len(m.calls) == 2


def test_model_failure_and_timeout(client, model, monkeypatch):
    model(gemini.GeminiError("All Gemini keys are rate limited; next available in 30 s"))
    aid, _ = new_app(client)
    assert "rate limited" in build_now(client, aid).json()["error"]
    monkeypatch.setenv("FRIZZ_APP_BUDGET_S", "15")
    monkeypatch.setattr(core, "MIN_REPAIR_S", 999)
    monkeypatch.setattr(core, "_call_model", lambda *a, **k: (_ for _ in ()).throw(asyncio.TimeoutError()))
    aid2, _ = new_app(client)
    assert "took too long" in build_now(client, aid2).json()["error"]


async def test_concurrent_builds_generate_once(model):
    from app import app
    m = model(good_doc(), delay=0.4)
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://t") as c:
        r = await c.post("/api/tools/build_app", headers=HEADERS, json={"args": {"request": "a clock"}})
        aid = r.json()["ui"]["app_id"]
        rs = await asyncio.gather(*(c.post(f"/api/apps/{aid}/build", headers=HEADERS) for _ in range(4)))
    assert all(x.json()["app"]["status"] == "ready" for x in rs) and len(m.calls) == 1


async def test_stale_lock_is_recovered(model, monkeypatch):
    import store as store_mod
    from app import app
    monkeypatch.setattr(core, "LOCK_TTL_S", 1)
    m = model(good_doc())
    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://t") as c:
        aid = (await c.post("/api/tools/build_app", headers=HEADERS, json={"args": {"request": "a clock"}})).json()["ui"]["app_id"]
        await store_mod.get_store().incr(core._key(aid, "lock"), ttl=1)       # a generator that died holding the lock
        r = await c.post(f"/api/apps/{aid}/build", headers=HEADERS)
    assert r.json()["app"]["status"] == "ready" and len(m.calls) == 1


# ----------------------------------------------------------------------------- edit / undo / repair
def test_edit_keeps_old_version_for_undo(client, model):
    m = model(good_doc("One", "1️⃣"), good_doc("Two", "2️⃣"))
    aid, _ = new_app(client)
    build_now(client, aid)
    j = tool(client, "edit_app", request="make it red")
    assert j["ui"]["app_id"] == aid and j["ui"]["status"] == "building"
    assert client.get(f"/api/apps/{aid}", headers=HEADERS).json()["app"]["html"] != ""          # old version still served meanwhile
    r = build_now(client, aid).json()["app"]
    assert r["version"] == 2 and r["title"] == "Two" and "make it red" in m.calls[1]["prompt"] and "CURRENT DOCUMENT" in m.calls[1]["prompt"]
    u = tool(client, "manage_apps", action="undo")
    assert u["ui"]["type"] == "app" and u["ui"]["status"] == "ready"
    back = client.get(f"/api/apps/{aid}", headers=HEADERS).json()["app"]
    assert back["title"] == "One" and back["version"] == 3
    assert tool(client, "manage_apps", action="undo")["ui"]["title"] == "Two"                     # undo again = redo


def test_failed_edit_keeps_the_working_app(client, model):
    model(good_doc("One"), "not a document at all")
    aid, _ = new_app(client)
    build_now(client, aid)
    tool(client, "edit_app", request="change something")
    assert "error" in build_now(client, aid).json()
    app = client.get(f"/api/apps/{aid}", headers=HEADERS).json()["app"]
    assert app["status"] == "ready" and app["title"] == "One" and app["version"] == 1 and app["error"]


def test_edit_errors(client, model):
    assert "no app to change" in tool(client, "edit_app", request="x change")["error"]
    model(good_doc())
    aid, _ = new_app(client)
    assert "not been built" in tool(client, "edit_app", request="change it")["error"]
    build_now(client, aid)
    tool(client, "edit_app", request="change it")
    assert "still being built" in tool(client, "edit_app", request="again please")["error"]


def test_js_error_report_allows_one_repair_per_version(client, model):
    m = model(good_doc("One"), good_doc("Fixed"))
    aid, _ = new_app(client)
    build_now(client, aid)
    url = f"/api/apps/{aid}/error"
    assert client.post(url, headers=HEADERS, json={"version": 7, "message": "x"}).json() == {"repair": False}   # wrong version
    assert client.post(url, headers=HEADERS, json={"version": 1, "message": "TypeError: x is undefined"}).json() == {"repair": True}
    assert client.post(url, headers=HEADERS, json={"version": 1, "message": "again"}).json() == {"repair": False}   # building now
    r = build_now(client, aid).json()["app"]
    assert r["version"] == 2 and "TypeError: x is undefined" in m.calls[1]["prompt"] and "bug" in m.calls[1]["prompt"]
    assert client.post(url, headers=HEADERS, json={"version": 2, "message": "boom"}).json() == {"repair": True}   # new version: one more
    assert client.post(url, headers=HEADERS, json={"version": 1, "message": "late"}).json() == {"repair": False}


# ----------------------------------------------------------------------------- state, auth, ids
def test_state_roundtrip_limits_and_auth(client, model):
    model(good_doc())
    aid, _ = new_app(client)
    build_now(client, aid)
    assert client.put(f"/api/apps/{aid}/state", headers=HEADERS, json={"state": {"score": 5}}).json() == {"ok": True}
    assert client.get(f"/api/apps/{aid}", headers=HEADERS).json()["app"]["state"] == {"score": 5}
    assert client.put(f"/api/apps/{aid}/state", headers=HEADERS, json={"state": {"x": "y" * 70_000}}).status_code == 413
    assert client.put(f"/api/apps/{aid}/state", headers=HEADERS, json={"nope": 1}).status_code == 400
    assert client.put(f"/api/apps/{aid}/state", json={"state": 1}).status_code == 401
    for path in ("/api/apps/abcdef123456", "/api/apps/../x", "/api/apps/NOTHEX"):
        assert client.get(path, headers=HEADERS).status_code == 404
    assert client.post("/api/apps/abcdef123456/build", headers=HEADERS).status_code == 404
    assert client.get("/api/apps").status_code == 401


def test_manage_apps_and_pinned_endpoint(client, model):
    model(good_doc("Tide Pool"), good_doc("Chess Clock"))
    a, _ = new_app(client)
    build_now(client, a)
    b = tool(client, "build_app", request="a chess clock for two players")["ui"]["app_id"]
    build_now(client, b)
    assert tool(client, "manage_apps", action="list")["result"]["apps"] == ["Chess Clock", "Tide Pool"]
    assert client.get("/api/apps", headers=HEADERS).json() == {"pinned": []}
    assert tool(client, "manage_apps", action="pin", name="tide")["result"] == {"pinned": "Tide Pool"}
    assert client.get("/api/apps", headers=HEADERS).json() == {"pinned": [{"id": a, "title": "Tide Pool", "emoji": "🌊"}]}
    assert tool(client, "manage_apps", action="open", name="chess")["ui"]["app_id"] == b
    assert tool(client, "manage_apps", action="unpin", name="tide")["result"] == {"unpinned": "Tide Pool"}
    assert tool(client, "manage_apps", action="delete", name="tide")["result"] == {"deleted": "Tide Pool"}
    assert client.get(f"/api/apps/{a}", headers=HEADERS).status_code == 404
    assert "no saved app" in tool(client, "manage_apps", action="open", name="tide")["error"]
    assert "action must be" in tool(client, "manage_apps", action="explode")["error"]
    assert "no earlier version" in tool(client, "manage_apps", action="undo", name="chess")["error"]


def test_guest_apps_are_separate_and_unlisted(client, model):
    model(good_doc("Guest Game"), good_doc("Owner Thing"))
    gid, _ = new_app(client, headers=G)
    assert build_now(client, gid, headers=G).json()["app"]["status"] == "ready"
    assert client.get(f"/api/apps/{gid}", headers=HEADERS).status_code == 404            # owner view does not see it
    assert tool(client, "manage_apps", action="list")["result"]["apps"] == []             # never in the saved list
    oid, _ = new_app(client)
    build_now(client, oid)
    assert client.get(f"/api/apps/{oid}", headers=G).status_code == 404                  # guests cannot read owner apps
    assert client.post(f"/api/apps/{oid}/build", headers=G).status_code == 404
    assert client.put(f"/api/apps/{oid}/state", headers=G, json={"state": 1}).status_code == 404
    assert client.post(f"/api/apps/{oid}/error", headers=G, json={"version": 1, "message": "x"}).json() == {"repair": False}
    tool(client, "manage_apps", action="pin", name="owner")
    assert client.get("/api/apps", headers=G).json() == {"pinned": []}
    assert tool(client, "manage_apps", headers=G, action="list") == {"error": "Guest mode is on"}
    assert tool(client, "edit_app", headers=G, request="make it bigger")["ui"]["app_id"] == gid  # guest edits its own latest


def test_guest_session_hides_manage_apps_but_keeps_build(client, monkeypatch):
    async def mint(model, lock=True):
        return {"name": "auth_tokens/t", "api_version": "v1beta", "locked": lock, "attempts": []}

    monkeypatch.setattr(gemini, "mint_token", mint)
    own = client.get("/api/session", headers=HEADERS).json()["tool_targets"]
    gst = client.get("/api/session", headers=G).json()["tool_targets"]
    assert {"build_app", "edit_app", "manage_apps", "show_panel"} <= set(own)
    assert {"build_app", "edit_app", "show_panel"} <= set(gst) and "manage_apps" not in gst and "manage_panels" not in gst


# ----------------------------------------------------------------------------- validator + prompt
@pytest.mark.parametrize("snippet", [
    "<img src='https://x.example/a.png'>", "<a href='//evil.example'>x</a>", "<script src='app.js'></script>",
    "<link rel='stylesheet' href='a.css'>", "<style>@import 'a.css';</style>", "<div style='background:url(https://x.example/a)'></div>",
    "<iframe src='about:blank'></iframe>", "<script>fetch('/x')</script>", "<script>new XMLHttpRequest()</script>",
    "<script>localStorage.setItem('a',1)</script>", "<script>window.open('x')</script>", "<script>window.location = 'x'</script>",
    "<script>location.href='x'</script>", "<meta http-equiv='refresh' content='0;url=x'>", "<script>import('x.js')</script>",
    "<script>new WebSocket('wss://x')</script>", "<form action='https://x.example'></form>", "<a href='javascript:alert(1)'>x</a>",
])
def test_validator_rejects_external_and_unsafe(snippet):
    doc = good_doc().replace("</body>", snippet + "</body>")
    assert validate.problems(doc), snippet


def test_validator_accepts_clean_document_and_svg_namespace():
    assert validate.problems(good_doc()) == []
    assert validate.problems(good_doc(extra="const prefetchLocation = 1; let location_ = 2; if (a == b) {}")) == []


def test_validator_size_and_structure():
    assert any("larger" in p for p in validate.problems(good_doc(extra="//" + "x" * 310_000)))
    assert validate.problems("<html><body>hi</body></html>")
    assert validate.problems("")
    assert validate.problems(good_doc().replace("</script>", ""))


def test_extract_document_strips_fences_and_chatter():
    d = good_doc()
    assert validate.extract_document(f"Sure! Here you go:\n```html\n{d}\n```\nEnjoy") == d
    assert validate.extract_document(f"blah {d} trailing") == d
    assert validate.title_and_emoji(d, "x") == ("Tide Pool", "🌊")
    assert validate.title_and_emoji("<html></html>", "Fallback title") == ("Fallback title", "✨")


def test_generation_prompt_has_the_required_guidance():
    s = prompt.SYSTEM
    for needle in ("window.frizz", "frizz.save", "frizz.load", "frizz.say", "frizz.close", "frizz.theme", "48", "portrait AND landscape",
                   "dark", "backdrop-filter", "requestAnimationFrame", "ORIGINAL WORK ONLY", "NO external", "NO network", "10-inch", "<!DOCTYPE html>"):
        assert needle.lower() in s.lower(), needle
    assert "CONTEXT FROM THE CONVERSATION" in prompt.user_prompt("build", "x", data="d")
    assert "ERROR: boom" in prompt.user_prompt("repair", "x", current_html="<html>", error="boom")


def test_every_new_route_works_through_the_vercel_path_rewrite(client, model):
    """vercel.json sends /api/<x> to /api/index?__path=<x>; apps and panels must resolve identically (also with trailing slash)."""
    model(good_doc())
    R = "/api/index?__path="
    aid, _ = new_app(client)
    assert client.post(f"{R}apps/{aid}/build", headers=HEADERS).json()["app"]["status"] == "ready"
    assert client.get(f"{R}apps", headers=HEADERS).json() == {"pinned": []}
    assert client.get(f"{R}apps/", headers=HEADERS).status_code == 200
    assert client.get(f"{R}apps/{aid}", headers=HEADERS).json()["app"]["html"].startswith("<!DOCTYPE")
    assert client.put(f"{R}apps/{aid}/state", headers=HEADERS, json={"state": {"score": 3}}).status_code == 200
    assert client.get(f"{R}apps/{aid}", headers=HEADERS).json()["app"]["state"] == {"score": 3}
    assert client.post(f"{R}apps/{aid}/error", headers=HEADERS, json={"message": "x is not defined"}).status_code == 200
    assert client.get(f"{R}panels", headers=HEADERS).status_code == 200
    assert client.get(f"{R}panels/", headers=HEADERS).status_code == 200
    assert client.post(f"{R}panels/nope/check", headers=HEADERS, json={"section": 0, "item": 0, "done": True}).status_code == 404
    assert client.get(f"{R}apps").status_code == 401           # key still enforced after the rewrite
