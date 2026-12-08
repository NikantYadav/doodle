"""display: Frizz shows whatever it wants on screen. The Live model writes a compact HTML fragment (HTML, inline SVG, CSS, CSS
animation); the hub sanitises it with an allowlist (sanitize.py), wraps it in the house stylesheet (style.py) and returns a
`display` card. No build job, no second model call, nothing stored, no JavaScript."""
from __future__ import annotations

from registry import BasePlugin

from . import sanitize, style

MAX_TITLE = 120


class Plugin(BasePlugin):
    name = "display"
    description = "Show anything visual on screen."
    tools = [
        {
            "name": "display",
            "description": "Show a picture, diagram, layout, big number, comparison, sketch or animation on the screen. html: compact body "
                           "fragment (HTML, inline SVG, <style>), ideally under 4 KB. Call again to change it.",
            "parameters": {"type": "object", "properties": {"title": {"type": "string"}, "html": {"type": "string"}},
                           "required": ["title", "html"]},
        }
    ]

    async def system_prompt_snippet(self, ctx):
        return ("Screen: call display freely whenever something visual helps or the user wants to see it (diagram, picture, layout, big "
                "number, comparison, sketch, animation); speak briefly alongside; call again to change it. Body fragment only; plain semantic "
                "HTML already looks good; no scripts, links or remote images; draw with inline SVG. Classes: " + style.HELPERS +
                ". show_panel is for checklists and info to keep.")

    async def call(self, name, args, ctx):
        title = " ".join(str(args.get("title") or "").split())[:MAX_TITLE]
        src = args.get("html")
        if not isinstance(src, str) or not src.strip():
            return {"error": "html is empty: write the fragment to show"}
        try:
            frag = sanitize.sanitize_fragment(src)
        except ValueError as e:
            return {"error": f"{e}; make it smaller and call display again"}
        if not sanitize.has_visible_content(frag):
            return {"error": "nothing visible was left after removing scripts and unsupported markup; use plain HTML, inline SVG and CSS"}
        title = title or "Frizz"
        return {"result": {"shown": title}, "ui": {"type": "display", "title": title, "html": style.document(title, frag)}}
