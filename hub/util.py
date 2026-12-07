"""Shared HTTP helper. Tests install a MockTransport via `set_transport`.

`http_client()` hands out ONE keep-alive httpx client per running event loop (and transport), so the many small
calls of one request (Upstash, Gemini...) share a TCP/TLS connection instead of handshaking every time. A client is
bound to the loop that created it, so a different (or closed) loop gets its own; nothing is shared across loops.
Calls that need special settings (`follow_redirects`, custom timeouts...) get a fresh client as before.
"""
from __future__ import annotations

import asyncio
import weakref

import httpx

_TRANSPORT: httpx.AsyncBaseTransport | None = None
_SHARED: dict[tuple, tuple] = {}  # (id(loop), id(transport)) -> (weakref(loop), client)


def set_transport(t: httpx.AsyncBaseTransport | None) -> None:
    global _TRANSPORT
    _TRANSPORT = t


class _Lease:
    """Behaves like the shared client inside `async with`, but never closes it."""

    def __init__(self, client: httpx.AsyncClient):
        self._c = client

    async def __aenter__(self) -> httpx.AsyncClient:
        return self._c

    async def __aexit__(self, *exc) -> None:
        return None

    def __getattr__(self, name):
        return getattr(self._c, name)

    async def aclose(self) -> None:
        return None


def _shared() -> httpx.AsyncClient:
    loop = asyncio.get_running_loop()
    key = (id(loop), id(_TRANSPORT))
    ent = _SHARED.get(key)
    if ent is not None and ent[0]() is loop and not loop.is_closed():
        return ent[1]
    for k in [k for k, (ref, _c) in _SHARED.items() if ref() is None or ref().is_closed()]:
        _SHARED.pop(k, None)  # clients of dead loops: dropped (their sockets close with the process / GC)
    kw: dict = {"timeout": 15.0, "limits": httpx.Limits(max_keepalive_connections=10, keepalive_expiry=20.0)}
    if _TRANSPORT is not None:
        kw["transport"] = _TRANSPORT
    c = httpx.AsyncClient(**kw)
    _SHARED[key] = (weakref.ref(loop), c)
    return c


def http_client(**kw):
    if not kw:
        try:
            return _Lease(_shared())
        except RuntimeError:  # no running loop (sync caller): plain client
            pass
    kw.setdefault("timeout", 15.0)
    if _TRANSPORT is not None:
        kw["transport"] = _TRANSPORT
    return httpx.AsyncClient(**kw)
