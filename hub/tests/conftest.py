import os
import sys
from pathlib import Path

os.environ["FRIZZ_NO_DOTENV"] = "1"
sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

import httpx
import pytest
from fastapi.testclient import TestClient

KEY = "test-key"
HEADERS = {"X-Frizz-Key": KEY}

_CLEAR = [
    "KV_REST_API_URL", "KV_REST_API_TOKEN", "VERCEL", "FRIZZ_STORE_PATH", "GEMINI_API_KEY", "GOOGLE_API_KEY",
    "SPOTIFY_CLIENT_ID", "SPOTIFY_CLIENT_SECRET", "SPOTIFY_REDIRECT_URI", "SPOTIFY_DEVICE_NAME",
    "HOME_LOCATION", "HOME_LAT", "HOME_LON", "FRIZZ_TOOL_BEHAVIOR", "FRIZZ_LOCK_TOKEN", "GEMINI_API_VERSION",
    "GEMINI_API_KEYS", "GEMINI_KEY_LIMITS", "GEMINI_TEXT_MODEL", "GEMINI_TEXT_MODELS", "GEMINI_LIVE_MODEL",
    "GEMINI_LIVE_MODELS", "GEMINI_MODEL_LIMITS", "TAVILY_API_KEY", "TAVILY_MONTHLY_CAP", "FRIZZ_GOOGLE_SEARCH",
]


@pytest.fixture(autouse=True)
def env(monkeypatch, tmp_path):
    for k in _CLEAR:
        monkeypatch.delenv(k, raising=False)
    monkeypatch.setenv("FRIZZ_DEVICE_KEY", KEY)
    monkeypatch.setenv("FRIZZ_STORE_PATH", str(tmp_path / "store.json"))
    monkeypatch.setenv("FRIZZ_TZ", "Asia/Kolkata")
    import util
    util.set_transport(None)
    yield
    util.set_transport(None)


@pytest.fixture
def client():
    from app import app
    return TestClient(app)


@pytest.fixture
def headers():
    return dict(HEADERS)


class Mock:
    """Route-table MockTransport. routes: list of (method, url-substring, handler|json|(status,json))."""

    def __init__(self):
        self.routes = []
        self.calls = []

    def add(self, method, substr, resp, status=200):
        self.routes.append((method, substr, resp, status))
        return self

    def __call__(self, request: httpx.Request) -> httpx.Response:
        url = str(request.url)
        self.calls.append((request.method, url, request.content))
        for method, substr, resp, status in self.routes:
            if method in (request.method, "*") and substr in url:
                r = resp(request) if callable(resp) else resp
                if isinstance(r, httpx.Response):
                    return r
                if r is None:
                    return httpx.Response(204)
                return httpx.Response(status, json=r)
        return httpx.Response(599, json={"error": {"message": f"unmocked {request.method} {url}"}})

    def install(self):
        import util
        util.set_transport(httpx.MockTransport(self))
        return self

    def hits(self, method, substr):
        return [c for c in self.calls if c[0] == method and substr in c[1]]


@pytest.fixture
def mock():
    return Mock().install()
