"""Tiny async key-value store.

Backends (chosen automatically):
  * Upstash Redis REST   - when KV_REST_API_URL and KV_REST_API_TOKEN are set (Vercel's Upstash integration).
  * Local JSON file      - `.data/store.json` (override with FRIZZ_STORE_PATH).
  * Ephemeral /tmp file  - on Vercel without KV (data is lost on cold start; /health says so).

Values are any JSON-serialisable object. Keys are namespaced with "frizz:" in Redis.
"""
from __future__ import annotations

import json
import os
import threading
import time
from pathlib import Path
from typing import Any, Optional

import config
import util

PREFIX = "frizz:"


class Store:
    backend = "base"

    async def get(self, key: str, default: Any = None) -> Any:
        raise NotImplementedError

    async def set(self, key: str, value: Any, ttl: Optional[int] = None) -> None:
        raise NotImplementedError

    async def delete(self, key: str) -> None:
        raise NotImplementedError

    async def incr(self, key: str, ttl: Optional[int] = None) -> int:
        """Atomically add 1 to an integer counter (created at 0) and return the new value.
        `ttl` (seconds) is (re)applied to the key, like Redis INCR + EXPIRE."""
        raise NotImplementedError

    async def expire(self, key: str, ttl: int) -> None:
        raise NotImplementedError

    async def get_many(self, keys: list[str]) -> list[Any]:
        """Values for `keys` in order (None when missing). Backends override this to batch."""
        return [await self.get(k) for k in keys]


class FileStore(Store):
    def __init__(self, path: str | Path, backend: str = "file"):
        self.path = Path(path)
        self.backend = backend
        self._lock = threading.Lock()

    def _load(self) -> dict:
        try:
            return json.loads(self.path.read_text("utf-8"))
        except FileNotFoundError:
            return {}
        except Exception:
            return {}

    def _save(self, data: dict) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        tmp = self.path.with_suffix(".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=1), "utf-8")
        os.replace(tmp, self.path)

    async def get(self, key, default=None):
        with self._lock:
            ent = self._load().get(key)
        if ent is None:
            return default
        exp = ent.get("exp")
        if exp is not None and exp < time.time():
            return default
        return ent.get("v", default)

    async def set(self, key, value, ttl=None):
        with self._lock:
            data = self._load()
            # opportunistic cleanup of expired entries
            now = time.time()
            data = {k: v for k, v in data.items() if v.get("exp") is None or v["exp"] >= now}
            data[key] = {"v": value, "exp": (now + ttl) if ttl else None}
            self._save(data)

    async def delete(self, key):
        with self._lock:
            data = self._load()
            if key in data:
                del data[key]
                self._save(data)

    async def incr(self, key, ttl=None):
        with self._lock:
            data = self._load()
            now = time.time()
            ent = data.get(key)
            if ent is not None and ent.get("exp") is not None and ent["exp"] < now:
                ent = None  # expired counter starts again from 0
            try:
                n = int(ent["v"]) + 1 if ent is not None else 1
            except (TypeError, ValueError):
                n = 1
            exp = (now + ttl) if ttl else (ent.get("exp") if ent is not None else None)
            data[key] = {"v": n, "exp": exp}
            self._save(data)
            return n

    async def expire(self, key, ttl):
        with self._lock:
            data = self._load()
            if key in data:
                data[key]["exp"] = time.time() + ttl
                self._save(data)

    async def get_many(self, keys):
        with self._lock:
            data = self._load()
        now = time.time()
        out = []
        for k in keys:
            ent = data.get(k)
            if ent is None or (ent.get("exp") is not None and ent["exp"] < now):
                out.append(None)
            else:
                out.append(ent.get("v"))
        return out


class UpstashStore(Store):
    backend = "upstash"

    def __init__(self, url: str, token: str):
        self.url = url.rstrip("/")
        self.token = token

    async def _cmd(self, *args) -> Any:
        async with util.http_client() as c:
            r = await c.post(
                self.url,
                headers={"Authorization": f"Bearer {self.token}"},
                json=list(args),
            )
        try:
            body = r.json()
        except Exception:
            body = {}
        if r.status_code >= 400 or "error" in body:
            raise RuntimeError(f"Upstash error: {body.get('error') or r.text[:200]}")
        return body.get("result")

    async def _pipeline(self, commands: list[list]) -> list:
        """POST <url>/pipeline: several commands in one round trip. Returns the list of results."""
        async with util.http_client() as c:
            r = await c.post(
                self.url + "/pipeline",
                headers={"Authorization": f"Bearer {self.token}"},
                json=commands,
            )
        try:
            body = r.json()
        except Exception:
            body = None
        if r.status_code >= 400 or not isinstance(body, list):
            err = body.get("error") if isinstance(body, dict) else r.text[:200]
            raise RuntimeError(f"Upstash pipeline error: {err}")
        out = []
        for item in body:
            if isinstance(item, dict) and item.get("error"):
                raise RuntimeError(f"Upstash error: {item['error']}")
            out.append(item.get("result") if isinstance(item, dict) else item)
        return out

    @staticmethod
    def _decode(raw, default=None):
        if raw is None:
            return default
        try:
            return json.loads(raw)
        except Exception:
            return raw

    async def get(self, key, default=None):
        return self._decode(await self._cmd("GET", PREFIX + key), default)

    async def set(self, key, value, ttl=None):
        args = ["SET", PREFIX + key, json.dumps(value, ensure_ascii=False)]
        if ttl:
            args += ["EX", int(ttl)]
        await self._cmd(*args)

    async def delete(self, key):
        await self._cmd("DEL", PREFIX + key)

    async def incr(self, key, ttl=None):
        k = PREFIX + key
        if ttl:
            res = await self._pipeline([["INCR", k], ["EXPIRE", k, int(ttl)]])
        else:
            res = await self._pipeline([["INCR", k]])
        return int(res[0])

    async def expire(self, key, ttl):
        await self._cmd("EXPIRE", PREFIX + key, int(ttl))

    async def get_many(self, keys):
        if not keys:
            return []
        raw = await self._cmd("MGET", *[PREFIX + k for k in keys])
        return [self._decode(r) for r in (raw or [])]


_cache: dict[tuple, Store] = {}


def get_store() -> Store:
    url, token = config.env("KV_REST_API_URL"), config.env("KV_REST_API_TOKEN")
    if url and token:
        sig = ("upstash", url, token)
        if sig not in _cache:
            _cache[sig] = UpstashStore(url, token)
        return _cache[sig]
    explicit = config.env("FRIZZ_STORE_PATH")
    if explicit:
        path, backend = explicit, "file"
    elif config.env("VERCEL"):
        path, backend = "/tmp/frizz-store.json", "ephemeral-tmp"
    else:
        path, backend = str(config.ROOT / ".data" / "store.json"), "file"
    sig = ("file", path)
    if sig not in _cache:
        _cache[sig] = FileStore(path, backend)
    return _cache[sig]
