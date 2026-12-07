"""Session latency/prefetch (v2): token windows, REST mint, concurrency, ledger counting, guest mode."""
import datetime as dt
import json

import httpx
import pytest

import config
import gemini
import keypool
import store as store_mod
import util
from conftest import HEADERS

RAW = {"A": "AIzaTestKeyAAAAAAAAAAAAAAAAAAAA1", "B": "AIzaTestKeyBBBBBBBBBBBBBBBBBBBB2"}


def fake_mint(monkeypatch, calls=None):
    async def mint(model, lock=True):
        if calls is not None:
            calls.append(model)
        return {"name": "auth_tokens/t", "api_version": "v1beta", "locked": lock, "attempts": []}

    monkeypatch.setattr(gemini, "mint_token", mint)


def test_token_windows_default_and_clamped(monkeypatch):
    assert config.token_windows() == (240 * 60, 270 * 60)
    monkeypatch.setenv("FRIZZ_TOKEN_NEW_SESSION_MIN", "99999")
    monkeypatch.setenv("FRIZZ_TOKEN_SESSION_MIN", "30")
    ns, exp = config.token_windows()
    assert exp < 20 * 3600 and ns < exp and exp - ns == 30 * 60  # Google: both must be < 20 h
    monkeypatch.setenv("FRIZZ_TOKEN_NEW_SESSION_MIN", "abc")
    assert config.token_windows()[0] == 240 * 60


def test_session_contract_fields_and_server_timing(client, monkeypatch):
    fake_mint(monkeypatch)
    r = client.get("/api/session", headers=HEADERS)
    j = r.json()
    now = config.now_ms()
    assert 239 * 60_000 < j["new_session_expires_at"] - now < 241 * 60_000
    assert j["expires_at"] - j["new_session_expires_at"] == 30 * 60_000
    st = r.headers["server-timing"]
    for part in ("ledger;dur=", "mint;dur=", "setup;dur=", "bookkeeping;dur="):
        assert part in st


def test_one_current_time_line(client, monkeypatch):
    fake_mint(monkeypatch)
    text = client.get("/api/session", headers=HEADERS).json()["setup"]["systemInstruction"]["parts"][0]["text"]
    assert sum(1 for ln in text.splitlines() if ln.startswith("Current local date and time: ")) == 1


async def test_rest_mint_body_matches_sdk_shape(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", RAW["A"])
    seen = {}

    def handler(req: httpx.Request):
        seen.update(url=str(req.url), key=req.headers.get("x-goog-api-key"), body=json.loads(req.content))
        return httpx.Response(200, json={"name": "auth_tokens/abc"})

    util.set_transport(httpx.MockTransport(handler))
    out = await gemini.mint_token("gemini-4-live", lock=True)
    assert out["name"] == "auth_tokens/abc" and out["locked"] is True
    assert seen["url"] == "https://generativelanguage.googleapis.com/v1beta/auth_tokens" and seen["key"] == RAW["A"]
    b = seen["body"]
    assert b["uses"] == 1 and b["bidiGenerateContentSetup"] == {
        "model": "models/gemini-4-live", "generationConfig": {"responseModalities": ["AUDIO"]}}
    assert b["fieldMask"] == "model,generationConfig.responseModalities"
    exp = dt.datetime.fromisoformat(b["expireTime"].replace("Z", "+00:00"))
    ns = dt.datetime.fromisoformat(b["newSessionExpireTime"].replace("Z", "+00:00"))
    assert (exp - ns).total_seconds() == 30 * 60 and (ns - dt.datetime.now(dt.timezone.utc)).total_seconds() > 3 * 3600
    assert RAW["A"] not in json.dumps(seen["body"])


async def test_rest_mint_error_is_classified_and_has_no_secret(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", RAW["A"])
    util.set_transport(httpx.MockTransport(lambda r: httpx.Response(
        429, json={"error": {"code": 429, "status": "RESOURCE_EXHAUSTED", "message": "Quota exceeded"}})))
    with pytest.raises(gemini.GeminiError) as ei:
        await gemini.mint_token("m")
    assert ei.value.code == 429 and keypool.classify(ei.value).kind == keypool.KIND_RATE
    assert RAW["A"] not in str(ei.value)


async def test_network_error_does_not_retry_variants(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", RAW["A"])
    n = []

    def handler(req):
        n.append(1)
        raise httpx.ConnectTimeout("x", request=req)

    util.set_transport(httpx.MockTransport(handler))
    with pytest.raises(gemini.GeminiError):
        await gemini.mint_token("m")
    assert len(n) == 1


def test_mint_client_is_rest_by_default(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", RAW["A"])
    assert gemini._client("v1beta").__class__.__name__ == "_RestClient"
    monkeypatch.setenv("GEMINI_MINT_VIA", "sdk")
    assert gemini._client("v1beta").__class__.__name__ != "_RestClient"


def test_setup_matches_minted_model_on_fallback(client, monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEYS", RAW["A"])
    monkeypatch.setenv("GEMINI_LIVE_MODELS", "live-one,live-two")

    async def mint(model, lock=True):
        if model == "live-one":
            raise gemini.GeminiError("429 RESOURCE_EXHAUSTED quota", code=429, status="RESOURCE_EXHAUSTED")
        return {"name": "auth_tokens/t", "api_version": "v1beta", "locked": lock, "attempts": []}

    monkeypatch.setattr(gemini, "mint_token", mint)
    j = client.get("/api/session", headers=HEADERS).json()
    assert j["model"] == "live-two" and j["setup"]["model"] == "models/live-two"


async def test_unused_mints_never_touch_text_budgets(monkeypatch):
    """Mints are counted per (key, LIVE model): text-model counters stay at 0, and a Live model without its own limit
    entry does not inherit the default rpm/rpd (prefetched, never-used tokens must not eat a request budget)."""
    monkeypatch.setenv("GEMINI_API_KEYS", RAW["A"])
    monkeypatch.setenv("GEMINI_LIVE_MODELS", "my-custom-live")
    monkeypatch.setenv("GEMINI_KEY_LIMITS", "rpm=2,rpd=3,sessions_per_day=0")

    async def ok():
        return "x"

    for _ in range(6):  # more than rpm/rpd would allow
        await keypool.run(ok, kind="session", model="my-custom-live")
    text = config.text_models()[0]
    snap = {s.id: s for s in await keypool.snapshot("text", model=text)}
    assert all(s.minute_used == 0 and s.day_used == 0 and s.usable for s in snap.values())
    live = (await keypool.snapshot("session", model="my-custom-live"))[0]
    assert live.usable and live.limits["rpm"] == 0 and live.sessions_used == 6


async def test_store_batch_take_file_backend():
    s = store_mod.get_store()
    out = await s.batch([("set", "a", {"x": 1}, 60), ("incr", "c", 60), ("incr", "c", 60), ("get", "a"), ("delete", "z")])
    assert out == [None, 1, 2, {"x": 1}, None]
    assert await s.take("a") == {"x": 1} and await s.take("a") is None


async def test_upstash_batch_is_one_round_trip(monkeypatch):
    monkeypatch.setenv("KV_REST_API_URL", "https://kv.example.com")
    monkeypatch.setenv("KV_REST_API_TOKEN", "tok")
    seen = []

    def handler(req):
        seen.append((str(req.url), json.loads(req.content)))
        if str(req.url).endswith("/pipeline"):
            return httpx.Response(200, json=[{"result": r} for r in ("OK", 4, 1, '{"q": 1}')])
        return httpx.Response(200, json={"result": '{"v": 2}'})

    util.set_transport(httpx.MockTransport(handler))
    s = store_mod.get_store()
    out = await s.batch([("set", "k", {"a": 1}, 30), ("incr", "c", 60), ("get", "g")])
    assert len(seen) == 1 and seen[0][0].endswith("/pipeline")
    assert seen[0][1] == [["SET", "frizz:k", '{"a": 1}', "EX", 30], ["INCR", "frizz:c"], ["EXPIRE", "frizz:c", 60],
                          ["GET", "frizz:g"]]
    assert out == [None, 4, {"q": 1}]
    assert await s.take("t") == {"v": 2} and seen[-1][1] == ["GETDEL", "frizz:t"]


async def test_session_uses_few_round_trips_on_upstash(client, monkeypatch):
    monkeypatch.setenv("KV_REST_API_URL", "https://kv.example.com")
    monkeypatch.setenv("KV_REST_API_TOKEN", "tok")
    monkeypatch.setenv("GEMINI_API_KEYS", RAW["A"])
    trips = []

    def handler(req):
        body = json.loads(req.content)
        trips.append(body)
        if str(req.url).endswith("/pipeline"):
            return httpx.Response(200, json=[{"result": 1} for _ in body])
        return httpx.Response(200, json={"result": [None] * (len(body) - 1) if body[0] == "MGET" else None})

    util.set_transport(httpx.MockTransport(handler))
    fake_mint(monkeypatch)
    import asyncio
    from fastapi.testclient import TestClient
    from app import app
    r = TestClient(app).get("/api/session", headers=HEADERS)
    assert r.status_code == 200 and len(trips) <= 4, [t[0] for t in trips]


async def test_shared_client_is_per_event_loop():
    import asyncio
    a = util.http_client()._c
    assert util.http_client()._c is a
    seen = {}

    def other():
        async def f():
            seen["c"] = util.http_client()._c
        asyncio.run(f())

    await asyncio.get_running_loop().run_in_executor(None, other)
    assert seen["c"] is not a  # another loop never gets this loop's client


# ----------------------------------------------------------------------------- guest mode
def test_guest_session_omits_private_tools_and_facts(client, monkeypatch):
    fake_mint(monkeypatch)
    client.post("/api/tools/remember", headers=HEADERS, json={"args": {"fact": "secret fact about owner"}})
    j = client.get("/api/session", headers=HEADERS).json()
    assert "remember" in j["tool_targets"] and "secret fact" in j["setup"]["systemInstruction"]["parts"][0]["text"]
    g = client.get("/api/session", headers={**HEADERS, "X-Frizz-Guest": "1"}).json()
    names = [d["name"] for d in g["setup"]["tools"][0]["functionDeclarations"]]
    for n in ("remember", "forget", "recall"):
        assert n not in names and n not in g["tool_targets"]
    assert "set_timer" in names and "secret fact" not in json.dumps(g["setup"])


def test_guest_refuses_private_tools(client):
    h = {**HEADERS, "X-Frizz-Guest": "1"}
    for n in ("remember", "recall", "forget"):
        assert client.post(f"/api/tools/{n}", headers=h, json={"args": {"fact": "x"}}).json() == {"error": "Guest mode is on"}
    assert "result" in client.post("/api/tools/get_time", headers=h, json={}).json()
