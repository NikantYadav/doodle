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
