import json
import re
from datetime import datetime, timezone

import pytest
from google.genai import errors as genai_errors

import gemini
import keypool
import store as store_mod
from conftest import HEADERS

RAW = {"A": "AIzaSyRAWKEY-AAAAAAAAAAAAAAAAAAAAAAAAAA", "B": "AIzaSyRAWKEY-BBBBBBBBBBBBBBBBBBBBBBBBBB",
       "C": "AIzaSyRAWKEY-CCCCCCCCCCCCCCCCCCCCCCCCCC"}
ID = {k: keypool.key_id(v) for k, v in RAW.items()}
NOW = datetime(2026, 6, 10, 12, 0, 0, tzinfo=timezone.utc)  # 05:00 PDT


@pytest.fixture
def clock(monkeypatch):
    c = {"now": NOW}
    monkeypatch.setattr(keypool, "_now", lambda: c["now"])
    return c


@pytest.fixture
def three(monkeypatch, clock):
    monkeypatch.setenv("GEMINI_API_KEYS", ",".join(RAW.values()))
    return clock


def api_error(code, status, message, details=None):
    body = {"error": {"code": code, "message": message, "status": status, "details": details or []}}
    cls = genai_errors.ClientError if code < 500 else genai_errors.ServerError
    return cls(code, body)


def retry_info(delay):
    return {"@type": "type.googleapis.com/google.rpc.RetryInfo", "retryDelay": delay}


async def by_id():
    return {k["id"]: k for k in (await keypool.keys_report())["keys"]}


# ----------------------------------------------------------------------------- config
def test_key_id_is_sha256_prefix():
    import hashlib
    assert keypool.key_id("abc") == hashlib.sha256(b"abc").hexdigest()[:8]
    assert re.fullmatch(r"[0-9a-f]{8}", ID["A"])


def test_configured_keys_merge_dedupe(monkeypatch):
    assert keypool.configured_keys() == []
    monkeypatch.setenv("GEMINI_API_KEYS", f" {RAW['A']} , {RAW['B']},,{RAW['A']}\n{RAW['C']}")
    monkeypatch.setenv("GEMINI_API_KEY", RAW["B"])
    monkeypatch.setenv("GOOGLE_API_KEY", "legacy")
    assert keypool.configured_keys() == [RAW["A"], RAW["B"], RAW["C"], "legacy"]


def test_limits_defaults_and_override(monkeypatch):
    assert keypool.limits() == keypool.DEFAULT_LIMITS
    monkeypatch.setenv("GEMINI_KEY_LIMITS", "rpm=10, rpd=500,sessions_per_day=200,bogus=1,rpm=x")
    assert keypool.limits() == {"rpm": 10, "rpd": 500, "sessions_per_day": 200}
    monkeypatch.setenv("GEMINI_KEY_LIMITS", "rpm=3")
    assert keypool.limits()["rpm"] == 3 and keypool.limits()["rpd"] == keypool.DEFAULT_LIMITS["rpd"]


# ----------------------------------------------------------------------------- classification
def test_classify_table():
    c = keypool.classify
    assert c(api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded")).kind == keypool.KIND_RATE
    assert c(api_error(429, "RESOURCE_EXHAUSTED", "x", [retry_info("37s")])).cooldown_s == 37
    assert c(api_error(429, "RESOURCE_EXHAUSTED", "x", [retry_info("0.5s")])).cooldown_s == 1
    assert c(api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded")).cooldown_s == 60
    assert c("429 ... Please retry in 12.3s.").cooldown_s == 13
    daily = api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded", [
        {"@type": "type.googleapis.com/google.rpc.QuotaFailure",
         "violations": [{"quotaId": "GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}, retry_info("37s")])
    assert c(daily, now=NOW).kind == keypool.KIND_DAILY
    assert c(daily, now=NOW).cooldown_s == 19 * 3600  # 05:00 PDT -> next Pacific midnight
    assert c("You exceeded your current quota (requests per day)", now=NOW).kind == keypool.KIND_DAILY
    assert c(api_error(403, "PERMISSION_DENIED", "denied")).kind == keypool.KIND_INVALID
    assert c(api_error(401, "UNAUTHENTICATED", "x")).cooldown_s == 6 * 3600
    assert c(api_error(400, "INVALID_ARGUMENT", "API key not valid. Please pass a valid API key.")).kind == "invalid"
    assert c("API_KEY_INVALID").kind == "invalid"
    assert c(api_error(503, "UNAVAILABLE", "overloaded")) == keypool.ErrorInfo("server", 15, "server error")
    assert c("socket closed", code=500).kind == "server"
    assert c("1011 quota exceeded", code=1011).kind == keypool.KIND_RATE
    assert c("bad request", code=400).kind == keypool.KIND_OTHER
    assert c(ValueError("boom")).kind == keypool.KIND_OTHER


def test_pacific_midnight_across_dst():
    # 2026-03-08 is the US spring-forward day (02:00 PST -> 03:00 PDT)
    before = datetime(2026, 3, 8, 6, 0, tzinfo=timezone.utc)   # 22:00 PST on Mar 7
    after = datetime(2026, 3, 8, 12, 0, tzinfo=timezone.utc)   # 05:00 PDT on Mar 8
    assert keypool.seconds_to_pacific_midnight(before) == 2 * 3600
    assert keypool.seconds_to_pacific_midnight(after) == 19 * 3600
    assert keypool.pacific_day(datetime(2026, 6, 10, 3, 0, tzinfo=timezone.utc)) == "2026-06-09"


# ----------------------------------------------------------------------------- selection
async def test_selection_picks_least_utilised(three):
    st = store_mod.get_store()
    minute = int(NOW.timestamp() // 60)
    for _ in range(5):
        await st.incr(f"kp:{ID['A']}:m:{minute}")
    for _ in range(2):
        await st.incr(f"kp:{ID['B']}:m:{minute}")
    kid, raw = await keypool.pick()
    assert kid == ID["C"] and raw == RAW["C"]
    # now C has 1 -> still least utilised; then C=2 ties with B -> least recently used (B) wins
    assert (await keypool.pick())[0] == ID["C"]
    assert (await keypool.pick())[0] == ID["B"]


async def test_utilisation_is_max_of_minute_and_day(three, monkeypatch):
    monkeypatch.setenv("GEMINI_KEY_LIMITS", "rpm=10,rpd=100,sessions_per_day=0")
    st = store_mod.get_store()
    day = keypool.pacific_day(NOW)
    for _ in range(50):
        await st.incr(f"kp:{ID['A']}:d:{day}")   # A: 50% of the day
    for _ in range(3):
        await st.incr(f"kp:{ID['B']}:m:{int(NOW.timestamp() // 60)}")  # B: 30% of the minute
    for _ in range(4):
        await st.incr(f"kp:{ID['C']}:m:{int(NOW.timestamp() // 60)}")  # C: 40%
    assert (await keypool.pick())[0] == ID["B"]


async def test_lru_tiebreak_rotates(three):
    seen = [(await keypool.pick())[0] for _ in range(3)]
    assert seen == [ID["A"], ID["B"], ID["C"]]  # equal usage -> each key gets its turn


async def test_skips_cooldown_and_over_limit(three, monkeypatch):
    monkeypatch.setenv("GEMINI_KEY_LIMITS", "rpm=2,rpd=0,sessions_per_day=0")
    st = store_mod.get_store()
    minute = int(NOW.timestamp() // 60)
    await st.incr(f"kp:{ID['A']}:m:{minute}")
    await st.incr(f"kp:{ID['A']}:m:{minute}")  # A is at its rpm limit
    await keypool.record_error(ID["B"], keypool.ErrorInfo(keypool.KIND_RATE, 60), "429")  # B cooling down
    assert (await keypool.pick())[0] == ID["C"]
    assert (await keypool.pick())[0] == ID["C"]  # C reaches 2 now
    with pytest.raises(keypool.AllKeysExhausted) as ei:
        await keypool.pick()
    assert "All Gemini keys are rate limited; next available in" in str(ei.value)
    assert 1 <= ei.value.retry_after <= 60
    # next minute: A and C are free again
    three["now"] = datetime(2026, 6, 10, 12, 1, 0, tzinfo=timezone.utc)
    assert (await keypool.pick())[0] in (ID["A"], ID["C"])


async def test_sessions_per_day_limit_only_for_session_kind(three, monkeypatch):
    monkeypatch.setenv("GEMINI_KEY_LIMITS", "rpm=0,rpd=0,sessions_per_day=1")
    monkeypatch.setenv("GEMINI_API_KEYS", RAW["A"])
    async def ok(): return "x"
    await keypool.run(ok, kind="session")
    with pytest.raises(keypool.AllKeysExhausted):
        await keypool.run(ok, kind="session")
    assert (await keypool.run(ok, kind="text"))[1] == ID["A"]  # text calls ignore the session budget


async def test_exclude_is_a_soft_preference(three, monkeypatch):
    assert (await keypool.pick(exclude=ID["A"]))[0] != ID["A"]
    monkeypatch.setenv("GEMINI_API_KEYS", RAW["A"])
    assert (await keypool.pick(exclude=ID["A"]))[0] == ID["A"]  # only key -> still used


# ----------------------------------------------------------------------------- run(): failover
async def test_429_fails_over_to_next_key(three):
    used = []

    async def fn():
        k = gemini._api_key()
        used.append(k)
        if len(used) == 1:
            raise api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded", [retry_info("37s")])
        return "ok"

    res, kid = await keypool.run(fn)
    assert res == "ok" and len(used) == 2 and used[0] != used[1] and kid == keypool.key_id(used[1])
    s = (await by_id())[keypool.key_id(used[0])]
    assert not s["enabled"] and 35 <= s["cooldown_remaining_s"] <= 37 and s["consecutive_errors"] == 1
    assert (await by_id())[kid]["consecutive_errors"] == 0


async def test_failover_limited_to_number_of_keys(three):
    n = 0

    async def fn():
        nonlocal n
        n += 1
        raise api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded")

    with pytest.raises(keypool.AllKeysExhausted, match="next available in 60 s"):
        await keypool.run(fn)
    assert n == 3
    with pytest.raises(keypool.AllKeysExhausted):
        await keypool.run(fn)
    assert n == 3  # everything cooling down: fn is not even called


async def test_non_quota_error_does_not_fail_over(three):
    n = 0

    async def fn():
        nonlocal n
        n += 1
        raise api_error(400, "INVALID_ARGUMENT", "bad prompt")

    with pytest.raises(genai_errors.ClientError):
        await keypool.run(fn)
    assert n == 1
    assert all(k["enabled"] for k in (await keypool.keys_report())["keys"])  # no cooldown for our own mistakes


async def test_daily_quota_cooldown_until_pacific_midnight(three):
    first = []

    async def fn():
        first.append(gemini._api_key())
        if len(first) == 1:
            raise api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded", [
                {"@type": "type.googleapis.com/google.rpc.QuotaFailure",
                 "violations": [{"quotaId": "GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}])
        return 1

    await keypool.run(fn)
    kid = keypool.key_id(first[0])
    s = (await by_id())[kid]
    assert s["cooldown_remaining_s"] == 19 * 3600
    three["now"] = datetime(2026, 6, 11, 7, 0, 1, tzinfo=timezone.utc)  # just after Pacific midnight
    assert (await by_id())[kid]["enabled"]


async def test_invalid_key_marked_and_skipped(three):
    seen = []

    async def fn():
        seen.append(gemini._api_key())
        if seen[-1] == RAW["A"]:
            raise api_error(400, "INVALID_ARGUMENT", "API key not valid. Please pass a valid API key.",
                            [{"@type": "type.googleapis.com/google.rpc.ErrorInfo", "reason": "API_KEY_INVALID"}])
        return "fine"

    for _ in range(3):
        assert (await keypool.run(fn))[0] == "fine"
    assert seen.count(RAW["A"]) == 1  # never retried while invalid
    a = (await by_id())[ID["A"]]
    assert a["invalid"] and not a["enabled"] and a["unavailable_reason"] == "invalid"
    assert 6 * 3600 - 5 <= a["cooldown_remaining_s"] <= 6 * 3600
    three["now"] = datetime(2026, 6, 10, 18, 0, 1, tzinfo=timezone.utc)  # 6 h later: probed again
    assert (await by_id())[ID["A"]]["enabled"]


async def test_all_invalid_message(monkeypatch, clock):
    monkeypatch.setenv("GEMINI_API_KEY", RAW["A"])

    async def fn():
        raise api_error(403, "PERMISSION_DENIED", "denied")

    with pytest.raises(keypool.AllKeysExhausted) as ei:
        await keypool.run(fn)
    assert "invalid" in str(ei.value)
    with pytest.raises(keypool.AllKeysExhausted):
        await keypool.run(fn)


async def test_5xx_short_cooldown(three):
    async def fn():
        if gemini._api_key() == RAW["A"]:
            raise api_error(503, "UNAVAILABLE", "overloaded")
        return "ok"

    await keypool.run(fn, exclude=ID["B"])  # prefers A first (lowest LRU among A/C)
    a = (await by_id())[ID["A"]]
    assert a["cooldown_remaining_s"] == 15 and not a["invalid"]


async def test_success_clears_state(three):
    await keypool.record_error(ID["A"], keypool.ErrorInfo(keypool.KIND_RATE, 5), "429")
    three["now"] = datetime(2026, 6, 10, 12, 0, 10, tzinfo=timezone.utc)
    async def ok(): return 1
    await keypool.run(ok, exclude=ID["B"])
    await keypool.run(ok, exclude=ID["B"])
    assert (await by_id())[ID["A"]]["consecutive_errors"] == 0


async def test_no_keys_still_runs_fn():
    async def fn():
        return gemini._api_key()

    with pytest.raises(gemini.GeminiError, match="not set"):
        await keypool.run(fn)


# ----------------------------------------------------------------------------- gemini.py integration
async def test_mint_token_stops_on_quota_error(three, monkeypatch):
    calls = []

    class Tokens:
        def __init__(self, key): self.key = key

        async def create(self, config):
            calls.append(self.key)
            if self.key == RAW["A"]:
                raise api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded", [retry_info("20s")])
            class T: name = "auth_tokens/ok"
            return T()

    class FakeClient:
        def __init__(self, ver):
            class Aio: auth_tokens = Tokens(gemini._api_key())
            self.aio = Aio()

    monkeypatch.setattr(gemini, "_client", lambda ver=None: FakeClient(ver))
    tok, kid = await keypool.run(lambda: gemini.mint_token("m"), kind="session", exclude=ID["B"])
    # A hit 429 on the first request only (no 4x retry on the same key), then C/B served the token
    assert calls[0] == RAW["A"] and calls.count(RAW["A"]) == 1 and tok["name"] == "auth_tokens/ok"
    assert kid != ID["A"]
    assert (await by_id())[kid]["sessions_today"]["used"] == 1


async def test_generate_text_uses_pool_and_fails_over(three, monkeypatch):
    seen = []

    async def once(prompt, system, search, json_mode, model):
        seen.append(gemini._api_key())
        if len(seen) == 1:
            raise api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded")
        return {"text": "hi", "sources": []}

    monkeypatch.setattr(gemini, "_generate_text_once", once)
    assert (await gemini.generate_text("q"))["text"] == "hi"
    assert len(set(seen)) == 2


async def test_generate_text_all_exhausted_is_gemini_error(three, monkeypatch):
    async def once(*a):
        raise api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded")

    monkeypatch.setattr(gemini, "_generate_text_once", once)
    for _ in range(2):
        with pytest.raises(gemini.GeminiError, match="All Gemini keys are rate limited"):
            await gemini.generate_text("q")


# ----------------------------------------------------------------------------- HTTP API
def fake_mint(monkeypatch, fail_for=()):
    async def mint(model, lock=True):
        k = gemini._api_key()
        if k in fail_for:
            raise api_error(429, "RESOURCE_EXHAUSTED", f"Quota exceeded for key {k}", [retry_info("30s")])
        return {"name": "auth_tokens/t", "api_version": "v1beta", "locked": lock, "attempts": []}

    monkeypatch.setattr(gemini, "mint_token", mint)


def test_session_returns_key_id_and_exclude(client, three, monkeypatch):
    fake_mint(monkeypatch)
    j = client.get("/api/session", headers=HEADERS).json()
    assert j["key_id"] in ID.values() and j["token"] == "auth_tokens/t"
    j2 = client.get(f"/api/session?exclude={j['key_id']}", headers=HEADERS).json()
    assert j2["key_id"] != j["key_id"]


def test_session_fails_over_transparently(client, three, monkeypatch):
    fake_mint(monkeypatch, fail_for=(RAW["A"], RAW["B"]))
    r = client.get("/api/session", headers=HEADERS)
    assert r.status_code == 200 and r.json()["key_id"] == ID["C"]
    keys = {k["id"]: k for k in client.get("/api/keys", headers=HEADERS).json()["keys"]}
    assert not keys[ID["A"]]["enabled"] and not keys[ID["B"]]["enabled"] and keys[ID["C"]]["enabled"]
    assert keys[ID["C"]]["sessions_today"]["used"] == 1


def test_session_all_exhausted_503(client, three, monkeypatch):
    fake_mint(monkeypatch, fail_for=tuple(RAW.values()))
    client.get("/api/session", headers=HEADERS)  # burns through all keys
    r = client.get("/api/session", headers=HEADERS)
    assert r.status_code == 503
    j = r.json()
    assert re.fullmatch(r"All Gemini keys are rate limited; next available in \d+ s", j["error"])
    assert 1 <= j["retry_after"] <= 30 and r.headers["retry-after"] == str(j["retry_after"])


def test_single_key_backward_compat(client, clock, monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", RAW["A"])
    fake_mint(monkeypatch)
    j = client.get("/api/session", headers=HEADERS).json()
    assert j["key_id"] == ID["A"]
    h = client.get("/api/health", headers=HEADERS).json()
    assert h["gemini_key"] is True and h["gemini_keys"]["total"] == 1 and h["gemini_keys"]["available"] == 1
    assert [k["id"] for k in client.get("/api/keys", headers=HEADERS).json()["keys"]] == [ID["A"]]


def test_session_without_any_key_still_works_with_mocked_mint(client, monkeypatch):
    async def mint(model, lock=True):
        return {"name": "auth_tokens/x", "api_version": "v1beta", "locked": lock, "attempts": []}

    monkeypatch.setattr(gemini, "mint_token", mint)
    j = client.get("/api/session", headers=HEADERS).json()
    assert j["key_id"] is None and client.get("/api/health", headers=HEADERS).json()["gemini_key"] is False


def test_keys_report_endpoint(client, three):
    assert client.post("/api/keys/report", json={"key_id": ID["A"]}).status_code == 401
    assert client.get("/api/keys").status_code == 401
    r = client.post("/api/keys/report", headers=HEADERS, json={
        "key_id": ID["A"], "error": "You exceeded your current quota, 429 RESOURCE_EXHAUSTED", "code": 1011})
    assert r.status_code == 200 and r.json() == {"ok": True, "key_id": ID["A"], "kind": "rate_limit", "cooldown_s": 60}
    keys = {k["id"]: k for k in client.get("/api/keys", headers=HEADERS).json()["keys"]}
    assert not keys[ID["A"]]["enabled"] and keys[ID["A"]]["cooldown_remaining_s"] == 60
    assert "quota" in keys[ID["A"]]["last_error"]
    r = client.post("/api/keys/report", headers=HEADERS, json={"key_id": ID["B"], "error": "API key not valid"})
    assert r.json()["kind"] == "invalid"
    keys = {k["id"]: k for k in client.get("/api/keys", headers=HEADERS).json()["keys"]}
    assert keys[ID["B"]]["invalid"] is True
    r = client.post("/api/keys/report", headers=HEADERS, json={"key_id": ID["C"], "error": "Internal error", "code": 1011})
    assert r.json()["kind"] == "other" and r.json()["cooldown_s"] == 0
    r = client.post("/api/keys/report", headers=HEADERS, json={"key_id": ID["C"], "error": "daily quota: 429 per day"})
    assert r.json()["kind"] == "daily_quota" and r.json()["cooldown_s"] == 19 * 3600
    assert client.post("/api/keys/report", headers=HEADERS, json={"key_id": "deadbeef", "error": "x"}).status_code == 404
    assert client.post("/api/keys/report", headers=HEADERS, json={"error": "x"}).status_code == 422
    h = client.get("/api/health", headers=HEADERS).json()["gemini_keys"]
    assert h["total"] == 3 and h["available"] == 0 and h["invalid"] == 1


def test_keys_endpoint_shape(client, three):
    j = client.get("/api/keys", headers=HEADERS).json()
    k = j["keys"][0]
    for f in ("id", "enabled", "minute", "day", "sessions_today", "cooldown_remaining_s", "last_error", "invalid"):
        assert f in k
    assert k["minute"] == {"used": 0, "limit": 10} and k["day"]["limit"] == 250
    assert j["day_timezone"] == "America/Los_Angeles" and j["limits"]["rpm"] == 10


# ----------------------------------------------------------------------------- secrecy
def test_raw_keys_never_stored_or_exposed(client, three, monkeypatch, tmp_path):
    async def mint(model, lock=True):
        k = gemini._api_key()
        # an upstream error that echoes the raw key back (e.g. in a URL or message)
        raise api_error(429, "RESOURCE_EXHAUSTED", f"Quota exceeded for ?key={k} ... {RAW['B']}")

    monkeypatch.setattr(gemini, "mint_token", mint)
    r = client.get("/api/session", headers=HEADERS)
    assert r.status_code == 503
    client.post("/api/keys/report", headers=HEADERS, json={"key_id": ID["A"], "error": f"bad key {RAW['A']} 403"})
    client.post("/api/keys/report", headers=HEADERS, json={"key_id": ID["C"], "error": "leak AIzaSyUNKNOWNKEY12345678901234567890 429"})
    blobs = [r.text, client.get("/api/keys", headers=HEADERS).text, client.get("/api/health", headers=HEADERS).text,
             client.get("/api/keys", headers=HEADERS).text]
    blobs.append((tmp_path / "store.json").read_text())
    for blob in blobs:
        for raw in list(RAW.values()) + ["AIzaSyUNKNOWNKEY"]:
            assert raw not in blob, blob[:300]
    assert any(ID[k] in b for k in ID for b in blobs)  # ids are what appear instead


async def test_upstash_ledger_roundtrip(monkeypatch, clock):
    """The ledger works against the Upstash REST backend (INCR+EXPIRE pipeline, MGET)."""
    import httpx
    import util

    monkeypatch.setenv("KV_REST_API_URL", "https://kv.example.com")
    monkeypatch.setenv("KV_REST_API_TOKEN", "tok")
    monkeypatch.setenv("GEMINI_API_KEYS", f"{RAW['A']},{RAW['B']}")
    db, urls = {}, []

    def one(cmd):
        op = cmd[0]
        if op == "SET":
            db[cmd[1]] = cmd[2]; return "OK"
        if op == "GET":
            return db.get(cmd[1])
        if op == "MGET":
            return [db.get(k) for k in cmd[1:]]
        if op == "INCR":
            db[cmd[1]] = str(int(db.get(cmd[1], 0)) + 1); return int(db[cmd[1]])
        if op == "EXPIRE":
            return 1
        raise AssertionError(cmd)

    def handler(req):
        urls.append(str(req.url))
        body = json.loads(req.content)
        if str(req.url).endswith("/pipeline"):
            return httpx.Response(200, json=[{"result": one(c)} for c in body])
        return httpx.Response(200, json={"result": one(body)})

    util.set_transport(httpx.MockTransport(handler))
    kid, _ = await keypool.pick()
    kid2, _ = await keypool.pick()
    assert {kid, kid2} == {ID["A"], ID["B"]}
    assert any(u.endswith("/pipeline") for u in urls)
    snap = await keypool.snapshot()
    assert sorted(s.minute_used for s in snap) == [1, 1]
    assert not any(RAW["A"] in k or RAW["B"] in k for k in db)


def test_search_plugin_enabled_by_pool(client, monkeypatch):
    assert "web_search" not in client.get("/api/health", headers=HEADERS).json()["plugins"] and \
        "search" not in client.get("/api/health", headers=HEADERS).json()["plugins"]
    monkeypatch.setenv("GEMINI_API_KEYS", RAW["B"])
    assert "search" not in client.get("/api/health", headers=HEADERS).json()["plugins"]   # Gemini keys alone no longer enable it
    monkeypatch.setenv("TAVILY_API_KEY", "tvly-x")
    assert "search" in client.get("/api/health", headers=HEADERS).json()["plugins"]
