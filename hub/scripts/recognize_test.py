"""Does song recognition work on a deployed hub? (Shazam may refuse some server addresses.)

    FRIZZ_DEVICE_KEY=... python scripts/recognize_test.py https://your-hub.vercel.app song.mp3

Any audio file of a released song works; ffmpeg converts 10 s of it to what the tablet sends.
"""
import os
import subprocess
import sys

import httpx

if len(sys.argv) != 3 or not os.environ.get("FRIZZ_DEVICE_KEY"):
    sys.exit(__doc__)
hub, path = sys.argv[1].rstrip("/"), sys.argv[2]
pcm = subprocess.run(["ffmpeg", "-loglevel", "error", "-i", path, "-t", "10", "-ac", "1", "-ar", "16000", "-f", "s16le", "-"],
                     check=True, capture_output=True).stdout
r = httpx.post(f"{hub}/api/recognize", content=pcm, timeout=30,
               headers={"X-Frizz-Key": os.environ["FRIZZ_DEVICE_KEY"], "Content-Type": "application/octet-stream"})
print(r.status_code, r.text)
