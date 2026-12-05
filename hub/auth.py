"""X-Frizz-Key authentication (constant-time, fails closed)."""
from __future__ import annotations

import secrets
from typing import Optional

from fastapi import Header, HTTPException, Query

import config


def check_key(provided: Optional[str]) -> None:
    expected = config.env("FRIZZ_DEVICE_KEY")
    if not expected:
        raise HTTPException(503, "Hub not configured: FRIZZ_DEVICE_KEY is not set")
    if not provided or not secrets.compare_digest(provided.encode(), expected.encode()):
        raise HTTPException(401, "Unauthorized")


async def require_key(x_frizz_key: Optional[str] = Header(default=None)) -> None:
    """FastAPI dependency for API routes: header only."""
    check_key(x_frizz_key)


async def require_key_header_or_query(
    x_frizz_key: Optional[str] = Header(default=None),
    key: Optional[str] = Query(default=None),
) -> None:
    """For browser-driven OAuth routes: header or ?key=."""
    check_key(x_frizz_key or key)
