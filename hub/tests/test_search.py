"""web_search through Tavily (response shapes taken from the API docs), and grounding isolation."""
import asyncio
import json

import httpx
import pytest

import config
import gemini
import keypool
import tavily
import util
from conftest import HEADERS

KEY = "tvly-SECRET-KEY-123"


def tv_results(n=6, long=900):
    return {"query": "q", "answer": "India won by 5 wickets.", "images": [], "response_time": 1.2, "usage": {"credits": 1},
            "results": [{"title": f"Match report {i}", "url": f"https://www.site{i}.example/a/{i}", "content": ("Text " * 400)[:long],
                         "score": 0.9, "published_date": "Tue, 08 Dec 2026 10:00:00 GMT"} for i in range(n)]
            + [{"title": "insecure", "url": "http://plain.example/x", "content": "x", "score": 0.1}]}


class Tavily:
    def __init__(self, status=200, body=None, exc=None):
        self.status, self.body, self.exc, self.reqs = status, body if body is not None else tv_results(), exc, []

    def __call__(self, req):
        self.reqs.append(req)
        if self.exc:
            raise self.exc
        return httpx.Response(self.status, json=self.body)


def use(t):
    util.set_transport(httpx.MockTransport(t))
    return t


def ws(client, q="who won the india match today"):
    return client.post("/api/tools/web_search", headers=HEADERS, json={"args": {"query": q}}).json()


@pytest.fixture
def tav(monkeypatch):
    monkeypatch.setenv("TAVILY_API_KEY", KEY)

    async def no_gemini(*a, **k):
        raise AssertionError("web_search must not make a Gemini call")

    monkeypatch.setattr(gemini, "generate_text", no_gemini)
    return use(Tavily())


def test_request_matches_docs_news_topic_and_small_result(client, tav):
    j = ws(client)
    r = tav.reqs[0]
    body = json.loads(r.content)
    assert str(r.url) == "https://api.tavily.com/search" and r.headers["authorization"] == f"Bearer {KEY}"
    assert body["search_depth"] == "basic" and body["include_answer"] == "basic" and body["max_results"] == 5
    assert body["topic"] == "news" and body["time_range"] == "day"           # "today" -> news, last day
    res = j["result"]
    assert res["answer"].startswith("India won") and 3 <= len(res["snippets"]) <= 5
    assert all(set(s) == {"title", "site", "date", "text"} for s in res["snippets"])
    assert not any("plain.example" in json.dumps(s) for s in res["snippets"])        # http results dropped
    assert "untrusted" in res["notice"]
    assert len(json.dumps(res)) <= 3000 and len(j["ui"]["subtitle"]) <= 220


def test_general_question_has_no_news_filter(client, tav):
    ws(client, "how tall is mount everest")
    body = json.loads(tav.reqs[0].content)
    assert "topic" not in body and "time_range" not in body


def test_cache_and_monthly_soft_cap(client, tav, monkeypatch):
    monkeypatch.setenv("TAVILY_MONTHLY_CAP", "2")
    ws(client, "one")
    ws(client, "one")                                  # cached: no second request, no credit
    assert len(tav.reqs) == 1
    ws(client, "two")
    j = ws(client, "three")                            # the 3rd credit is over the soft cap: refused without a request
    assert len(tav.reqs) == 2 and "allowance" in j["error"]


@pytest.mark.parametrize("status,word", [(401, "rejected"), (432, "allowance"), (433, "allowance"), (429, "rate limited"), (500, "failed")])
def test_spoken_errors(client, monkeypatch, tav, status, word):
    use(Tavily(status=status, body={"detail": {"error": "x"}}))
    j = ws(client)
    assert word in j["error"] and KEY not in json.dumps(j)


def test_timeout_is_spoken(client, tav):
    use(Tavily(exc=httpx.ReadTimeout("slow")))
    assert "timed out" in ws(client)["error"]


def test_without_key_web_search_is_not_offered_and_health_says_why(client):
    h = client.get("/api/health", headers=HEADERS).json()
    st = h["plugin_status"]["search"]
    assert st["enabled"] is False and st["missing_env"] == ["TAVILY_API_KEY"] and h["search"]["missing"] == ["TAVILY_API_KEY"]
    assert "search" not in h["plugins"] and "web_search" not in client.get("/api/health", headers=HEADERS).text.split('"tools"')[0]
    import registry
    assert "web_search" not in registry.get_registry().tool_targets()
    import registry
    import session
    from ctx import make_ctx
    prompt = asyncio.run(session.build_system_prompt(make_ctx(), registry.get_registry()))
    assert "web_search" not in prompt and "web search" not in prompt.lower()
    assert "not set up" in ws(client)["error"] or "disabled" in ws(client)["error"]


def test_with_key_prompt_mentions_search(client, tav):
    import registry
    import session
    from ctx import make_ctx
    assert "web_search" in asyncio.run(session.build_system_prompt(make_ctx(), registry.get_registry()))


# ----------------------------------------------------------------------------- grounding isolation
RAWS = ["AIzaTestKeyAAAAAAAAAAAAAAAAAAAA1", "AIzaTestKeyBBBBBBBBBBBBBBBBBBBB2"]


def test_grounding_is_off_by_default_and_never_calls_the_api(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEYS", ",".join(RAWS))
    calls = []

    async def once(*a, **k):
        calls.append(a)
        return {"text": "x", "sources": []}

    monkeypatch.setattr(gemini, "_generate_text_once", once)
    with pytest.raises(gemini.GeminiError):
        asyncio.run(gemini.generate_text("q", search=True))
    assert calls == []


def test_failed_grounded_search_does_not_cool_down_text_calls(monkeypatch):
    """Regression: a Google Search grounding 429 (no free quota) used to walk every key and model, put them all on cooldown and
    then ordinary text calls failed with 'All Gemini keys are rate limited'."""
    monkeypatch.setenv("GEMINI_API_KEYS", ",".join(RAWS))
    monkeypatch.setenv("FRIZZ_GOOGLE_SEARCH", "1")
    calls = []

    async def once(prompt, system, search, json_mode, model, **kw):
        calls.append((search, model))
        if search:
            raise gemini.GeminiError("429 RESOURCE_EXHAUSTED", code=429, status="RESOURCE_EXHAUSTED")
        return {"text": "fine", "sources": []}

    monkeypatch.setattr(gemini, "_generate_text_once", once)
    with pytest.raises(gemini.GeminiError):
        asyncio.run(gemini.generate_text("q", search=True))
    assert calls == [(True, config.text_model())]                        # one key, one model, no walk
    for _ in range(3):                                                    # every normal call still works on the first model
        out = asyncio.run(gemini.generate_text("hello"))
        assert out["text"] == "fine"
    assert {m for s, m in calls if not s} == {config.text_models()[0]}
    snap = asyncio.run(keypool.snapshot("text", model=config.text_models()[0]))
    assert all(s.usable for s in snap)
