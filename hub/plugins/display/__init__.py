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
        return ("Screen: call display whenever something visual helps or the user wants to see it; say one short sentence, then stop; call again "
                "to change it (redraw the whole thing). DRAW: anything with a shape, place, process, structure or comparison must be ONE real "
                "inline <svg viewBox=\"0 0 800 500\"> with labelled parts (text at least 18 units) and correct relationships (orbits, flows, "
                "arrows, proportions) placed by real geometry (orbits are concentric circles round the Sun, planets on them at different angles; everything, also the far right and bottom, inside the viewBox: split 800 units into columns first; text on a fixed-colour shape needs an explicit fill; arrows point the way things really move); never emoji or a list of words. It fills the screen, so no card or heading around it; "
                "a lone number: <div class=center><div class=big>23<small>days</small></div><p class=label>caption</p></div>. Fragment only; no "
                "scripts, links or remote images. Example: <svg viewBox=\"0 0 400 200\"><circle cx=\"100\" cy=\"100\" r=\"40\" class=\"f2\"/>"
                "<circle cx=\"100\" cy=\"100\" r=\"90\" class=\"fill-none stroke-line\"/><circle cx=\"190\" cy=\"100\" r=\"9\" class=\"f1\"/>"
                "<text x=\"190\" y=\"80\" class=\"t-mid\">Earth</text></svg>. Classes: " + style.HELPERS +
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
