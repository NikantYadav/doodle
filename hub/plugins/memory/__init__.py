"""memory: remember / forget / recall facts about the user. All facts go into the system prompt."""
from __future__ import annotations

import time
import uuid

import fuzzy
from registry import BasePlugin

KEY = "memory:facts"
MAX_FACTS = 200


async def _facts(ctx) -> list[dict]:
    return await ctx.store.get(KEY, []) or []


class Plugin(BasePlugin):
    name = "memory"
    description = "Long-term memory of facts about the user."
    tools = [
        {
            "name": "remember",
            "description": "Save a lasting fact or preference about the user or their household "
            "(e.g. 'user is vegetarian', 'wife's birthday is 3 March'). Write it as a short third-person statement.",
            "parameters": {
                "type": "object",
                "properties": {"fact": {"type": "string", "description": "The fact to remember."}},
                "required": ["fact"],
            },
        },
        {
            "name": "forget",
            "description": "Delete remembered facts that match a description.",
            "parameters": {
                "type": "object",
                "properties": {"query": {"type": "string", "description": "What to forget, in the user's words."}},
                "required": ["query"],
            },
        },
        {
            "name": "recall",
            "description": "Look up what you remember about a topic (facts are also always in your instructions).",
            "parameters": {
                "type": "object",
                "properties": {"topic": {"type": "string", "description": "Topic to search; empty lists everything."}},
            },
        },
    ]

    async def call(self, name, args, ctx):
        facts = await _facts(ctx)
        if name == "remember":
            text = (args.get("fact") or "").strip()
            if not text:
                return {"error": "no fact given"}
            if any(fuzzy.norm(f["text"]) == fuzzy.norm(text) for f in facts):
                return {"result": {"saved": False, "note": "already remembered", "fact": text}}
            facts.append({"id": uuid.uuid4().hex[:8], "text": text, "ts": int(time.time())})
            await ctx.store.set(KEY, facts[-MAX_FACTS:])
            return {"result": {"saved": True, "fact": text}}
        if name == "forget":
            q = (args.get("query") or "").strip()
            if not q:
                return {"error": "nothing to forget was specified"}
            hits = fuzzy.ranked(q, facts, key=lambda f: f["text"], threshold=0.55)
            # also catch simple keyword containment (e.g. 'forget pizza' vs 'user loves pizza on fridays')
            qn = fuzzy.norm(q)
            for f in facts:
                if qn and qn in fuzzy.norm(f["text"]) and f not in hits:
                    hits.append(f)
            if not hits:
                return {"result": {"forgotten": [], "note": "nothing matched"}}
            ids = {f["id"] for f in hits}
            await ctx.store.set(KEY, [f for f in facts if f["id"] not in ids])
            return {"result": {"forgotten": [f["text"] for f in hits]}}
        if name == "recall":
            topic = (args.get("topic") or "").strip()
            if topic:
                tn = fuzzy.norm(topic)
                hits = [f for f in facts if tn in fuzzy.norm(f["text"]) or fuzzy.score(topic, f["text"]) >= 0.45]
            else:
                hits = facts
            return {"result": {"facts": [f["text"] for f in hits]}}
        return {"error": f"unknown tool {name}"}

    async def system_prompt_snippet(self, ctx):
        facts = await _facts(ctx)
        if not facts:
            return "You have no stored memories yet. Use remember when the user shares something worth keeping."
        lines = "\n".join(f"- {f['text']}" for f in facts)
        return f"Things you remember about the user (use naturally, don't recite):\n{lines}"
