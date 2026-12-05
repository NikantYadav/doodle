"""Vercel entrypoint: exposes `app`. Locally: `uvicorn api.index:app --reload` from the hub dir."""
import os
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if ROOT not in sys.path:
    sys.path.insert(0, ROOT)

from app import app  # noqa: E402,F401
