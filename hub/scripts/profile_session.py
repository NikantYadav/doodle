#!/usr/bin/env python
"""Offline profile of GET /api/session: counts Upstash round trips and shows where the time goes.

No network, no Gemini call, no real credentials. Upstash is a fake transport that sleeps --kv-ms per request (one
request = one round trip, a /pipeline counts once); Gemini is a fake mint that sleeps --mint-ms.

    .venv/bin/python scripts/profile_session.py [--kv-ms 80] [--mint-ms 300] [--runs 3]
"""
from __future__ import annotations

import argparse
import asyncio
import json
import os
import sys
import tempfile
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))
os.environ["FRIZZ_NO_DOTENV"] = "1"
os.environ["FRIZZ_DEVICE_KEY"] = "profile-key"
os.environ["KV_REST_API_URL"] = "https://kv.invalid"
os.environ["KV_REST_API_TOKEN"] = "x"
os.environ["GEMINI_API_KEYS"] = "AIzaProfileKeyAAAAAAAAAAAAAAAAAAAA,AIzaProfileKeyBBBBBBBBBBBBBBBBBBBB"
os.environ["FRIZZ_STORE_PATH"] = tempfile.mkdtemp() + "/s.json"

import httpx  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

import gemini  # noqa: E402
import util  # noqa: E402


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--kv-ms", type=float, default=80.0, help="simulated Upstash round trip")
    ap.add_argument("--mint-ms", type=float, default=300.0, help="simulated Gemini token call")
    ap.add_argument("--runs", type=int, default=3)
    a = ap.parse_args()
    db: dict = {}
    trips: list[str] = []

    def one(cmd):
        op = cmd[0]
        if op == "SET":
            db[cmd[1]] = cmd[2]
            return "OK"
        if op == "GET":
            return db.get(cmd[1])
        if op == "GETDEL":
            return db.pop(cmd[1], None)
        if op == "MGET":
            return [db.get(k) for k in cmd[1:]]
        if op == "INCR":
            db[cmd[1]] = str(int(db.get(cmd[1], 0)) + 1)
            return int(db[cmd[1]])
        return 1

    async def handler(req: httpx.Request):
        await asyncio.sleep(a.kv_ms / 1000)
        body = json.loads(req.content)
        if str(req.url).endswith("/pipeline"):
            trips.append(f"pipeline x{len(body)}")
            return httpx.Response(200, json=[{"result": one(c)} for c in body])
        trips.append(body[0])
        return httpx.Response(200, json={"result": one(body)})

    util.set_transport(httpx.MockTransport(handler))

    async def fake_mint(model, lock=True):
        await asyncio.sleep(a.mint_ms / 1000)
        return {"name": "auth_tokens/profile", "api_version": "v1beta", "locked": lock, "attempts": []}

    gemini.mint_token = fake_mint  # type: ignore[assignment]
    from app import app

    c = TestClient(app)
    for i in range(a.runs):
        trips.clear()
        t = time.perf_counter()
        r = c.get("/api/session", headers={"X-Frizz-Key": "profile-key"})
        ms = (time.perf_counter() - t) * 1000
        print(f"run {i + 1}: {r.status_code}  {ms:6.0f} ms wall  {len(trips)} Upstash round trips  "
              f"(floor with these inputs: {a.mint_ms + a.kv_ms:.0f} ms)  Server-Timing: {r.headers.get('server-timing', '-')}")
        if i == 0:
            print("  trips:", ", ".join(trips))
    print("google.genai imported:", "google.genai" in sys.modules)


if __name__ == "__main__":
    main()
