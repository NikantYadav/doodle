import pytest

import gemini

from conftest import HEADERS


def test_auth_required(client):
    assert client.get("/api/health").status_code == 401
    assert client.get("/api/health", headers={"X-Frizz-Key": "nope"}).status_code == 401
    assert client.get("/api/health", params={"key": "test-key"}).status_code == 401  # query key not accepted on API routes
    r = client.get("/api/health", headers=HEADERS)
    assert r.status_code == 200 and r.json()["ok"] is True
    for method, path in [("get", "/api/session"), ("get", "/api/events"), ("post", "/api/tools/get_time")]:
        assert getattr(client, method)(path).status_code == 401


def test_fails_closed_when_key_unset(client, monkeypatch):
    monkeypatch.delenv("FRIZZ_DEVICE_KEY")
    assert client.get("/api/health", headers={"X-Frizz-Key": ""}).status_code in (401, 503)
    assert client.get("/api/health", headers=HEADERS).status_code == 503


def test_health_reports_plugins(client):
    j = client.get("/api/health", headers=HEADERS).json()
    assert "weather" in j["plugins"] and "spotify" not in j["plugins"]
    assert j["plugin_status"]["spotify"]["missing_env"] == ["SPOTIFY_CLIENT_ID", "SPOTIFY_CLIENT_SECRET"]
    assert j["store"] == "file"


def test_tool_dispatch_basic(client):
    r = client.post("/api/tools/get_time", headers=HEADERS, json={"args": {}})
    assert r.status_code == 200 and "time" in r.json()["result"]
    r = client.post("/api/tools/get_time", headers=HEADERS, json={"args": {"timezone": "Nope/Zone"}})
    assert r.status_code == 200 and "error" in r.json()


def test_unknown_and_device_and_disabled(client):
    assert client.post("/api/tools/nope", headers=HEADERS, json={}).status_code == 404
    r = client.post("/api/tools/set_timer", headers=HEADERS, json={"args": {"seconds": 5}})
    assert r.status_code == 200 and "tablet" in r.json()["error"]
    r = client.post("/api/tools/play", headers=HEADERS, json={"args": {"query": "x"}}).json()
    # spotify disabled -> not in registry-enabled but tool known: clear error
    assert "error" in r and "SPOTIFY" in r["error"]


def test_plugin_exception_and_normalization(client, monkeypatch):
    import registry
    p = registry.get_registry().plugins["info"]

    async def boom(name, args, ctx):
        raise RuntimeError("kaboom")

    monkeypatch.setattr(p, "call", boom)
    assert client.post("/api/tools/get_time", headers=HEADERS, json={}).json() == {"error": "kaboom"}

    async def scalar(name, args, ctx):
        return {"result": "hi", "ui": {"type": "text", "title": "t"}}

    monkeypatch.setattr(p, "call", scalar)
    assert client.post("/api/tools/get_time", headers=HEADERS, json={}).json() == {
        "result": {"value": "hi"}, "ui": {"type": "text", "title": "t"}}

    async def bare(name, args, ctx):
        return {"x": 1}

    monkeypatch.setattr(p, "call", bare)
    assert client.post("/api/tools/get_time", headers=HEADERS, json={}).json() == {"result": {"x": 1}}


def test_memory_tools_roundtrip(client):
    def call(n, **a):
        return client.post(f"/api/tools/{n}", headers=HEADERS, json={"args": a}).json()

    assert call("remember", fact="User is vegetarian")["result"]["saved"] is True
    assert call("remember", fact="user is vegetarian")["result"]["saved"] is False
    call("remember", fact="User's dog is called Biscuit")
    assert call("recall", topic="dog")["result"]["facts"] == ["User's dog is called Biscuit"]
    assert len(call("recall")["result"]["facts"]) == 2
    assert call("forget", query="vegetarian")["result"]["forgotten"] == ["User is vegetarian"]
    assert call("recall")["result"]["facts"] == ["User's dog is called Biscuit"]


def test_weather_open_meteo(client, mock, monkeypatch):
    monkeypatch.setenv("HOME_LAT", "19.07")
    monkeypatch.setenv("HOME_LON", "72.87")
    monkeypatch.setenv("HOME_LOCATION", "Mumbai")
    mock.add("GET", "api.open-meteo.com/v1/forecast", {
        "current": {"temperature_2m": 31.4, "apparent_temperature": 35.2, "relative_humidity_2m": 70,
                    "weather_code": 2, "wind_speed_10m": 12.2},
        "daily": {"time": ["a", "b"], "weather_code": [61, 0], "temperature_2m_max": [33.1, 32.0],
                  "temperature_2m_min": [25.0, 24.5], "precipitation_probability_max": [40, 5]}})
    j = client.post("/api/tools/get_weather", headers=HEADERS, json={"args": {}}).json()
    assert j["result"]["now"]["temp_c"] == 31 and j["result"]["today"]["conditions"] == "light rain"
    assert j["result"]["location"] == "Mumbai" and j["ui"]["type"] == "text"


def test_weather_geocode_and_no_default(client, mock):
    j = client.post("/api/tools/get_weather", headers=HEADERS, json={"args": {}}).json()
    assert "error" in j
    mock.add("GET", "geocoding-api.open-meteo.com", {"results": [{"latitude": 1, "longitude": 2, "name": "Paris"}]})
    mock.add("GET", "api.open-meteo.com/v1/forecast", {
        "current": {"temperature_2m": 10, "apparent_temperature": 8, "relative_humidity_2m": 50, "weather_code": 3,
                    "wind_speed_10m": 5},
        "daily": {"time": ["a"], "weather_code": [3], "temperature_2m_max": [12], "temperature_2m_min": [5],
                  "precipitation_probability_max": [10]}})
    j = client.post("/api/tools/get_weather", headers=HEADERS, json={"args": {"location": "Paris"}}).json()
    assert j["result"]["location"] == "Paris"


def test_web_search_tool(client, monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", "k")
    seen = {}

    async def fake(prompt, system=None, search=False, json_mode=False, model=None):
        seen.update(prompt=prompt, search=search)
        return {"text": "India won by 5 wickets.", "sources": [{"title": "ESPN", "uri": "u"}]}

    monkeypatch.setattr(gemini, "generate_text", fake)
    j = client.post("/api/tools/web_search", headers=HEADERS, json={"args": {"query": "india score"}}).json()
    assert seen["search"] is True
    assert j["result"]["answer"].startswith("India won") and j["result"]["sources"] == ["ESPN"]


def test_session_endpoint(client, monkeypatch):
    async def fake_mint(model, lock=True):
        assert model == "gemini-4-live"
        return {"name": "auth_tokens/xyz", "api_version": "v1beta", "locked": lock, "attempts": []}

    monkeypatch.setattr(gemini, "mint_token", fake_mint)
    j = client.get("/api/session", headers=HEADERS).json()
    assert j["token"] == "auth_tokens/xyz"
    assert j["ws_url"] == ("wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta."
                           "GenerativeService.BidiGenerateContentConstrained?access_token=auth_tokens/xyz")
    assert j["setup"]["model"] == "models/gemini-4-live"
    assert j["tool_targets"]["set_timer"] == "device" and j["tool_targets"]["remember"] == "hub"
    assert j["token_info"]["locked"] is True
    assert client.get("/api/session?lock=false", headers=HEADERS).json()["token_info"]["locked"] is False


def test_session_error(client, monkeypatch):
    async def bad(model, lock=True):
        raise gemini.GeminiError("nope")

    monkeypatch.setattr(gemini, "mint_token", bad)
    r = client.get("/api/session", headers=HEADERS)
    assert r.status_code == 502 and "nope" in r.json()["error"]


async def test_mint_token_locked_config_and_fallback(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", "k")
    cfg = gemini._token_config("gemini-4-live", True)
    assert cfg["uses"] == 1 and cfg["lock_additional_fields"] == []
    assert cfg["live_connect_constraints"]["model"] == "gemini-4-live"
    assert cfg["live_connect_constraints"]["config"] == {"response_modalities": ["AUDIO"]}
    assert (cfg["expire_time"] - cfg["new_session_expire_time"]).total_seconds() == 28 * 60
    assert "live_connect_constraints" not in gemini._token_config("m", False)

    calls = []

    class FakeTokens:
        def __init__(self, ver): self.ver = ver

        async def create(self, config):
            calls.append((self.ver, "live_connect_constraints" in config))
            if self.ver == "v1beta":
                raise RuntimeError("400 bad")
            class T: name = "auth_tokens/ok"
            return T()

    class FakeClient:
        def __init__(self, ver):
            class A: auth_tokens = FakeTokens(ver)
            self.aio = A()

    monkeypatch.setattr(gemini, "_client", lambda ver=None: FakeClient(ver))
    out = await gemini.mint_token("gemini-4-live", lock=True)
    assert out["name"] == "auth_tokens/ok" and out["api_version"] == "v1alpha" and out["locked"] is True
    assert calls == [("v1beta", True), ("v1beta", False), ("v1alpha", True)]
