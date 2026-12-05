"""search: web_search via a normal generate_content call with Google Search grounding.

(Live API historically could not combine native google_search with function calling, so the
hub does the grounded call itself and returns a short spoken-style answer.)
"""
from __future__ import annotations

import gemini
import keypool
from registry import BasePlugin

SYSTEM = (
    "You answer web questions for a voice assistant. Use Google Search for fresh facts. "
    "Reply in at most three short plain-text sentences with the key facts and numbers. "
    "No markdown, no lists, no URLs, no citations markers."
)


class Plugin(BasePlugin):
    name = "search"
    description = "Web search with Google Search grounding."
    required_env = ["GEMINI_API_KEY"]
    tools = [
        {
            "name": "web_search",
            "description": "Search the web for current information (news, sports scores, prices, facts you are unsure "
            "of) and get a concise answer.",
            "parameters": {
                "type": "object",
                "properties": {"query": {"type": "string", "description": "The question or search query."}},
                "required": ["query"],
            },
        }
    ]

    def missing_config(self):
        # any key of the pool (GEMINI_API_KEYS and/or GEMINI_API_KEY) enables web search
        return [] if keypool.configured_keys() else ["GEMINI_API_KEY"]

    async def call(self, name, args, ctx):
        q = (args.get("query") or "").strip()
        if not q:
            return {"error": "empty query"}
        try:
            out = await gemini.generate_text(q, system=SYSTEM, search=True)
        except gemini.GeminiError as e:
            return {"error": f"search failed: {e}"}
        if not out["text"]:
            return {"error": "search returned no answer"}
        return {
            "result": {"answer": out["text"], "sources": [s["title"] for s in out["sources"] if s.get("title")][:3]},
            "ui": {"type": "text", "title": q, "subtitle": out["text"]},
        }
