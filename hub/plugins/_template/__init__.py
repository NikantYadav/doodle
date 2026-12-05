"""TEMPLATE plugin - copy this folder to plugins/<yourname>/ and edit. Folders starting with "_" are ignored.

Auto-discovered at startup. Checklist:
  1. Set `name` (unique) and list `required_env` (plugin is disabled + reported in /api/health if any is unset).
  2. Declare tools in `tools` using plain JSON Schema for `parameters`. Tool names must be globally unique.
  3. Implement `call(name, args, ctx)`; return one of
        {"result": {...}}                                  -> spoken back by the model
        {"result": {...}, "ui": {"type": "text|list|now_playing", "title": "...", "subtitle": "...",
                                 "image": "url", "items": ["..."]}}   -> optional card on the tablet
        {"error": "something the model can explain to the user"}
     (raising an exception is also turned into {"error": ...}).
  4. Optional: `system_prompt_snippet(ctx)` returns extra instructions/context for the system prompt.
  5. Optional: `router` (fastapi.APIRouter) is mounted at /api/<name>/ - e.g. for OAuth callbacks.

`ctx` gives you: ctx.store (await get/set/delete, JSON values, optional ttl seconds), ctx.env(name, default),
ctx.now() (timezone-aware, user's TZ), ctx.base_url. For HTTP use `util.http_client()`; for Gemini text use
`gemini.generate_text(...)` / `gemini.generate_json(...)`.
"""
from __future__ import annotations

from registry import BasePlugin


class Plugin(BasePlugin):
    name = "template"
    description = "Example plugin that echoes text."
    required_env: list[str] = []  # e.g. ["MY_SERVICE_API_KEY"]
    tools = [
        {
            "name": "echo",
            "description": "Repeat back the given text (demo tool).",
            "parameters": {
                "type": "object",
                "properties": {"text": {"type": "string", "description": "Text to echo."}},
                "required": ["text"],
            },
        }
    ]

    async def call(self, name, args, ctx):
        if name == "echo":
            return {"result": {"echo": args.get("text", "")}, "ui": {"type": "text", "title": "Echo", "subtitle": args.get("text", "")}}
        return {"error": f"unknown tool {name}"}

    async def system_prompt_snippet(self, ctx):
        return None
