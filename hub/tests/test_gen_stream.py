"""Real-world failure found in smoke test: a hung model request ate the whole 50 s app budget."""
import asyncio

import pytest

import gemini


class _Chunk:
    def __init__(self, t):
        self.text = t


class _Client:
    def __init__(self, chunks, hang_first=False):
        self.chunks, self.hang_first = chunks, hang_first
        self.aio = self
        self.models = self

    async def generate_content_stream(self, model, contents, config):
        async def gen():
            if self.hang_first:
                await asyncio.sleep(10)
            for c in self.chunks:
                yield _Chunk(c)
        return gen()


def test_stream_joins_chunks():
    out = asyncio.run(gemini._stream_text(_Client(["<html>", "</html>"]), "m", "p", None, 5))
    assert out["text"] == "<html></html>"


def test_stream_gives_up_on_a_silent_model_as_a_retryable_504():
    with pytest.raises(gemini.GeminiError) as e:
        asyncio.run(gemini._stream_text(_Client(["x"], hang_first=True), "m", "p", None, 0.05))
    assert e.value.code == 504
    import keypool
    assert keypool.classify(e.value).kind != keypool.KIND_MODEL  # a cooldown, not "model not found for 24 h"


def test_thinking_level_is_dropped_for_models_that_reject_it(monkeypatch):
    calls = []

    class C:
        aio = None

        def __init__(self):
            self.aio = self
            self.models = self

        async def generate_content(self, model, contents, config):
            calls.append(config.thinking_config is not None)
            if config.thinking_config is not None:
                raise RuntimeError("400 INVALID_ARGUMENT: thinking level is not supported for this model")

            class R:
                text = "ok"
                candidates = []
            return R()

    monkeypatch.setattr(gemini, "_sdk_client", lambda: C())
    out = asyncio.run(gemini._generate_text_once("p", None, False, False, "m", max_tokens=100, thinking="low"))
    assert out["text"] == "ok" and calls == [True, False]


def test_app_generation_skips_to_the_next_model_after_one_overloaded_answer(monkeypatch):
    """Real run: gemini-3.8-flash answered 503 'high demand' on every key; trying each key cost ~20 s of the 50 s budget."""
    import keypool
    monkeypatch.setenv("GEMINI_API_KEYS", "AIzaTestKeyAAAAAAAAAAAAAAAAAAAA1,AIzaTestKeyBBBBBBBBBBBBBBBBBBBB2")
    calls = []

    async def once(prompt, system, search, json_mode, model, **kw):
        calls.append(model)
        if model == "big":
            raise gemini.GeminiError("503 UNAVAILABLE high demand", code=503, status="UNAVAILABLE")
        return {"text": "ok", "sources": []}

    monkeypatch.setattr(gemini, "_generate_text_once", once)
    out = asyncio.run(gemini.generate_text("p", models=["big", "small"], fast_fallback=True))
    assert out["text"] == "ok" and calls == ["big", "small"]
    calls.clear()
    out = asyncio.run(gemini.generate_text("p", models=["big", "small"]))           # normal text calls still try every key first
    assert calls.count("big") >= 1
