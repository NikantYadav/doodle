"""Shared HTTP helper. Tests install a MockTransport via `set_transport`."""
from __future__ import annotations

import httpx

_TRANSPORT: httpx.AsyncBaseTransport | None = None


def set_transport(t: httpx.AsyncBaseTransport | None) -> None:
    global _TRANSPORT
    _TRANSPORT = t


def http_client(**kw) -> httpx.AsyncClient:
    kw.setdefault("timeout", 15.0)
    if _TRANSPORT is not None:
        kw["transport"] = _TRANSPORT
    return httpx.AsyncClient(**kw)
