#!/usr/bin/env python
"""PC-side test client for the Frizz hub: acts like the tablet.

  1. GET  {hub}/api/session          -> ephemeral token, ws_url, setup, tool_targets
  2. WSS  Gemini Live (ws_url)       -> send {"setup": ...}, stream mic (16 kHz PCM16), play audio (24 kHz PCM16)
  3. toolCall -> hub tools go to POST {hub}/api/tools/{name}; device tools are stubbed locally.

Usage (from the hub dir, venv active, hub running with `uvicorn api.index:app`):
    pip install -r requirements-dev.txt        # websockets, sounddevice, numpy
    python scripts/live_test.py [--hub http://localhost:8000] [--key KEY] [--headphones]

Use headphones (or pass --half-duplex) to avoid the assistant hearing itself. Ctrl+C to quit.
"""
from __future__ import annotations

import argparse
import asyncio
import base64
import json
import os
import sys
import threading
from pathlib import Path

import httpx
import websockets

try:
    from dotenv import load_dotenv

    load_dotenv(Path(__file__).resolve().parent.parent / ".env")
except Exception:
    pass

IN_RATE, OUT_RATE = 16000, 24000
BLOCK = 1600  # 100 ms of input audio


class Player:
    """Thread-safe PCM16 playback buffer fed from the websocket, drained by the audio callback."""

    def __init__(self, sd):
        self.buf = bytearray()
        self.lock = threading.Lock()
        self.stream = sd.RawOutputStream(
            samplerate=OUT_RATE, channels=1, dtype="int16", callback=self._cb, blocksize=1024
        )

    def _cb(self, outdata, frames, time_info, status):
        n = frames * 2
        with self.lock:
            chunk = bytes(self.buf[:n])
            del self.buf[:n]
        outdata[: len(chunk)] = chunk
        if len(chunk) < n:
            outdata[len(chunk):] = b"\x00" * (n - len(chunk))

    def start(self):
        self.stream.start()

    def stop(self):
        self.stream.stop()
        self.stream.close()

    def feed(self, pcm: bytes):
        with self.lock:
            self.buf += pcm

    def flush(self):
        with self.lock:
            self.buf.clear()

    def busy(self) -> bool:
        with self.lock:
            return len(self.buf) > 0


def device_stub(name: str, args: dict) -> dict:
    print(f"   [device stub] {name}({args})")
    if name == "get_device_status":
        return {"ok": True, "battery": 87, "charging": True, "wifi": "connected (stub)"}
    return {"ok": True}


async def run(args):
    hub = args.hub.rstrip("/")
    key = args.key or os.environ.get("FRIZZ_DEVICE_KEY")
    if not key:
        sys.exit("Set --key or FRIZZ_DEVICE_KEY")
    headers = {"X-Frizz-Key": key}

    async with httpx.AsyncClient(timeout=30) as http:
        r = await http.get(f"{hub}/api/session", headers=headers)
        if r.status_code != 200:
            sys.exit(f"/api/session failed: {r.status_code} {r.text}")
        sess = r.json()
        print(f"session ok: token_info={sess.get('token_info')} tools={len(sess['tool_targets'])}")
        targets = sess["tool_targets"]

        import sounddevice as sd

        player = Player(sd)
        player.start()
        loop = asyncio.get_running_loop()
        mic_q: asyncio.Queue[bytes] = asyncio.Queue(maxsize=50)

        def mic_cb(indata, frames, t, status):
            data = bytes(indata)
            try:
                loop.call_soon_threadsafe(mic_q.put_nowait, data)
            except asyncio.QueueFull:
                pass

        mic = sd.RawInputStream(samplerate=IN_RATE, channels=1, dtype="int16", blocksize=BLOCK, callback=mic_cb)

        async with websockets.connect(sess["ws_url"], max_size=None, ping_interval=20) as ws:
            await ws.send(json.dumps({"setup": sess["setup"]}))
            # wait for setupComplete before streaming audio
            while True:
                msg = parse(await ws.recv())
                if "setupComplete" in msg:
                    break
                if "error" in msg or "goAway" in msg:
                    sys.exit(f"setup failed: {msg}")
                print("pre-setup message:", short(msg))
            print("Connected. Speak! (Ctrl+C to quit)\n")
            mic.start()
            stop = asyncio.Event()

            async def send_mic():
                while not stop.is_set():
                    data = await mic_q.get()
                    if args.half_duplex and player.busy():
                        continue
                    await ws.send(json.dumps({"realtimeInput": {"audio": {
                        "data": base64.b64encode(data).decode(), "mimeType": f"audio/pcm;rate={IN_RATE}"}}}))

            async def handle_tool_calls(calls):
                responses = []
                for c in calls:
                    name, cargs, cid = c["name"], c.get("args") or {}, c.get("id")
                    print(f"-> tool {name}({cargs}) [{targets.get(name, 'hub?')}]")
                    if targets.get(name) == "device":
                        resp = device_stub(name, cargs)
                        if name == "stop_listening":
                            stop.set()
                    else:
                        try:
                            tr = await http.post(f"{hub}/api/tools/{name}", headers=headers, json={"args": cargs})
                            body = tr.json()
                        except Exception as e:  # noqa: BLE001
                            body = {"error": f"hub request failed: {e}"}
                        if body.get("ui"):
                            print(f"   [ui card] {body['ui']}")
                        resp = body.get("result") if "result" in body else {"error": body.get("error", "unknown error")}
                        print(f"   <- {short(resp)}")
                    responses.append({"id": cid, "name": name, "response": resp})
                await ws.send(json.dumps({"toolResponse": {"functionResponses": responses}}))

            async def receive():
                async for raw in ws:
                    msg = parse(raw)
                    sc = msg.get("serverContent")
                    if sc:
                        for p in (sc.get("modelTurn") or {}).get("parts", []):
                            inline = p.get("inlineData")
                            if inline and inline.get("data"):
                                player.feed(base64.b64decode(inline["data"]))
                        if sc.get("interrupted"):
                            player.flush()
                            print("   (interrupted)")
                        if (t := sc.get("inputTranscription", {}).get("text")):
                            print(f"you:   {t}")
                        if (t := sc.get("outputTranscription", {}).get("text")):
                            print(f"frizz: {t}")
                        if sc.get("turnComplete") and stop.is_set():
                            await asyncio.sleep(2.5)  # let the goodbye finish playing
                            return
                    if msg.get("toolCall"):
                        await handle_tool_calls(msg["toolCall"].get("functionCalls", []))
                    if msg.get("toolCallCancellation"):
                        print("   (tool call cancelled)", msg["toolCallCancellation"])
                    if msg.get("goAway"):
                        print("server goAway:", msg["goAway"])
                    if "error" in msg:
                        print("server error:", msg["error"])

            tasks = [asyncio.create_task(send_mic()), asyncio.create_task(receive())]
            try:
                await asyncio.wait(tasks, return_when=asyncio.FIRST_COMPLETED)
            finally:
                for t in tasks:
                    t.cancel()
                mic.stop()
                mic.close()
                player.stop()


def parse(raw) -> dict:
    # Gemini Live frequently delivers JSON as binary frames
    if isinstance(raw, (bytes, bytearray)):
        raw = raw.decode("utf-8")
    return json.loads(raw)


def short(o, n=300):
    s = json.dumps(o, ensure_ascii=False) if not isinstance(o, str) else o
    return s if len(s) <= n else s[:n] + "..."


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--hub", default=os.environ.get("FRIZZ_HUB_URL", "http://localhost:8000"))
    ap.add_argument("--key", default=None, help="X-Frizz-Key (default: $FRIZZ_DEVICE_KEY / .env)")
    ap.add_argument("--half-duplex", action="store_true", help="mute mic while the assistant is speaking (no headphones)")
    args = ap.parse_args()
    try:
        asyncio.run(run(args))
    except KeyboardInterrupt:
        print("\nbye")


if __name__ == "__main__":
    main()
