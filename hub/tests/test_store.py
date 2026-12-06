import json
import time

import httpx

import store as store_mod
import util


async def test_file_store_fallback(tmp_path, monkeypatch):
    p = tmp_path / "sub" / "s.json"
    monkeypatch.setenv("FRIZZ_STORE_PATH", str(p))
    s = store_mod.get_store()
    assert s.backend == "file"
    assert await s.get("a", "dflt") == "dflt"
    await s.set("a", {"x": [1, 2]})
    assert await s.get("a") == {"x": [1, 2]}
    assert json.loads(p.read_text())["a"]["v"] == {"x": [1, 2]}
    await s.delete("a")
    assert await s.get("a") is None


async def test_file_store_ttl(monkeypatch):
    s = store_mod.get_store()
    await s.set("t", 1, ttl=1)
    assert await s.get("t") == 1
    real = time.time
    monkeypatch.setattr(time, "time", lambda: real() + 5)
    assert await s.get("t") is None


def test_vercel_without_kv_uses_tmp(monkeypatch):
    monkeypatch.delenv("FRIZZ_STORE_PATH")
    monkeypatch.setenv("VERCEL", "1")
    s = store_mod.get_store()
    assert s.backend == "ephemeral-tmp" and str(s.path).startswith("/tmp")


async def test_upstash_backend(monkeypatch):
    monkeypatch.setenv("KV_REST_API_URL", "https://kv.example.com")
    monkeypatch.setenv("KV_REST_API_TOKEN", "tok")
    db = {}
    seen = []

    def handler(req: httpx.Request):
        seen.append((str(req.url), req.headers["authorization"], json.loads(req.content)))
        cmd = json.loads(req.content)
        if cmd[0] == "SET":
            db[cmd[1]] = cmd[2]
            return httpx.Response(200, json={"result": "OK"})
        if cmd[0] == "GET":
            return httpx.Response(200, json={"result": db.get(cmd[1])})
        if cmd[0] == "DEL":
            db.pop(cmd[1], None)
            return httpx.Response(200, json={"result": 1})
        return httpx.Response(400, json={"error": "bad"})

    util.set_transport(httpx.MockTransport(handler))
    s = store_mod.get_store()
    assert s.backend == "upstash"
    await s.set("k", {"a": 1}, ttl=60)
    assert seen[-1][2] == ["SET", "frizz:k", '{"a": 1}', "EX", 60] and seen[-1][1] == "Bearer tok"
    assert await s.get("k") == {"a": 1}
    assert await s.get("missing", 7) == 7
    await s.delete("k")
    assert await s.get("k") is None


async def test_file_store_incr_expire_get_many(monkeypatch):
    s = store_mod.get_store()
    assert await s.incr("c", ttl=60) == 1
    assert await s.incr("c", ttl=60) == 2
    assert await s.get("c") == 2
    await s.set("o", {"a": 1})
    assert await s.get_many(["c", "o", "missing"]) == [2, {"a": 1}, None]
    real = time.time
    monkeypatch.setattr(time, "time", lambda: real() + 120)
    assert await s.get("c") is None
    assert await s.incr("c", ttl=60) == 1  # expired counter restarts
    assert await s.get_many(["c", "o"]) == [1, {"a": 1}]


async def test_upstash_incr_expire_mget(monkeypatch):
    monkeypatch.setenv("KV_REST_API_URL", "https://kv.example.com")
    monkeypatch.setenv("KV_REST_API_TOKEN", "tok")
    seen = []

    def handler(req: httpx.Request):
        body = json.loads(req.content)
        seen.append((str(req.url), body))
        if str(req.url).endswith("/pipeline"):
            return httpx.Response(200, json=[{"result": 3}, {"result": 1}])
        if body[0] == "MGET":
            return httpx.Response(200, json={"result": ["5", None, '{"a": 1}']})
        return httpx.Response(200, json={"result": 1})

    util.set_transport(httpx.MockTransport(handler))
    s = store_mod.get_store()
    assert await s.incr("k", ttl=90) == 3
    assert seen[-1] == ("https://kv.example.com/pipeline", [["INCR", "frizz:k"], ["EXPIRE", "frizz:k", 90]])
    assert await s.get_many(["a", "b", "c"]) == [5, None, {"a": 1}]
    assert seen[-1][1] == ["MGET", "frizz:a", "frizz:b", "frizz:c"]
    await s.expire("k", 10)
    assert seen[-1][1] == ["EXPIRE", "frizz:k", 10]
