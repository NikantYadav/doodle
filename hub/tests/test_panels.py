import json

import pytest

from conftest import HEADERS
from plugins.panels.model import PanelError, sanitize_panel

G = {**HEADERS, "X-Frizz-Guest": "1"}


def show(client, headers=HEADERS, **a):
    return client.post("/api/tools/show_panel", headers=headers, json={"args": a}).json()


def manage(client, action, name=None, headers=HEADERS):
    return client.post("/api/tools/manage_panels", headers=headers, json={"args": {"action": action, **({"name": name} if name else {})}}).json()


PLAN = [{"kind": "checklist", "title": "Day 1", "items": [{"title": "Pack", "done": False}, {"title": "Book", "done": True}]},
        {"kind": "progress", "items": [{"title": "Saved", "number": 40, "max": 100}]}]


def test_clamping_and_validation():
    p = sanitize_panel(
        [{"kind": "NOPE", "title": "t" * 900, "image": "http://x.example/a.png", "columns": ["a"] * 20,
          "items": [{"title": "i" * 900, "number": 1e30, "max": float("inf"), "cells": ["c"] * 30, "say": "s" * 900, "done": "true"}] * 50}]
        + [{"kind": "text", "text": "small"}] * 11,
        title="x" * 300, subtitle="y" * 500, accent="hotpink")
    assert len(p["sections"]) == 8 and len(p["title"]) == 120 and len(p["subtitle"]) == 200 and p["accent"] == "blue"
    s = p["sections"][0]
    assert s["kind"] == "list" and len(s["title"]) == 500 and "image" not in s and len(s["columns"]) == 8   # http image dropped
    assert len(s["items"]) == 20
    it = s["items"][0]
    assert len(it["title"]) == 500 and len(it["say"]) == 500 and len(it["cells"]) == 8 and it["done"] is True
    assert it["number"] == 1e9 and "max" not in it                                    # clamped; non-finite max dropped


def test_progress_number_never_exceeds_max_or_goes_negative():
    p = sanitize_panel([{"kind": "progress", "items": [{"number": 150, "max": 100}, {"number": -5, "max": 10}, {"number": "x"}]}], "T")
    its = p["sections"][0]["items"]
    assert its[0]["number"] == 100 and its[1]["number"] == 0 and "number" not in its[2]


def test_https_images_only_and_no_script_urls():
    p = sanitize_panel([{"kind": "image", "title": "a", "image": "https://ok.example/a.png"}, {"kind": "image", "title": "b", "image": "javascript:alert(1)"},
                        {"kind": "image", "title": "c", "image": "data:text/html;base64,AAAA"}, {"kind": "text", "text": "hi"}], "T")
    assert p["sections"][0]["image"] == "https://ok.example/a.png"
    assert "image" not in p["sections"][1] and "image" not in p["sections"][2]


def test_rejects_empty_and_oversized():
    for bad in (None, [], "nonsense", [1, 2], {}):
        with pytest.raises(PanelError):
            sanitize_panel(bad, "T")
    huge = [{"kind": "table", "items": [{"title": "t" * 500, "detail": "d" * 500, "value": "v" * 500, "say": "s" * 500,
                                         "cells": ["c" * 500] * 8}] * 20}] * 8
    with pytest.raises(PanelError, match="too big"):
        sanitize_panel(huge, "T")


def test_accepts_json_string_and_single_section_and_bare_items():
    assert sanitize_panel(json.dumps([{"kind": "text", "text": "a"}]), "T")["sections"][0]["text"] == "a"
    assert sanitize_panel({"kind": "list", "items": ["one", "two"]}, "T")["sections"][0]["items"] == [{"title": "one"}, {"title": "two"}]
    assert sanitize_panel([{"kind": "text", "text": "a\x00b\x07"}], "T")["sections"][0]["text"] == "ab"


def test_show_panel_card_and_replace_by_title(client):
    j = show(client, title="Trip Plan", accent="teal", sections=PLAN)
    assert j["ui"]["type"] == "panel" and j["ui"]["panel"]["id"] == "trip-plan" and j["ui"]["panel"]["accent"] == "teal"
    assert j["result"]["sections"] == 2
    show(client, title="trip plan", sections=[{"kind": "text", "text": "v2"}])  # same slug: replaced, not duplicated
    assert manage(client, "list")["result"]["recent"] == ["trip plan"]
    assert "error" in show(client, title="Empty", sections=[])


def test_pin_unpin_delete_and_api_panels(client):
    show(client, title="Recipe", sections=PLAN)
    show(client, title="Budget", sections=PLAN)
    assert client.get("/api/panels", headers=HEADERS).json() == {"pinned": []}
    assert manage(client, "pin", "recipe")["result"] == {"pinned": "Recipe"}
    pinned = client.get("/api/panels", headers=HEADERS).json()["pinned"]
    assert [p["id"] for p in pinned] == ["recipe"] and pinned[0]["sections"][0]["items"][0]["title"] == "Pack"
    show(client, title="Recipe", sections=[{"kind": "text", "text": "updated"}])   # a pinned panel follows updates
    assert client.get("/api/panels", headers=HEADERS).json()["pinned"][0]["sections"][0]["text"] == "updated"
    assert manage(client, "open", "budg")["ui"]["panel"]["id"] == "budget"        # fuzzy name
    assert manage(client, "unpin", "Recipe")["result"] == {"unpinned": "Recipe"}
    assert client.get("/api/panels", headers=HEADERS).json() == {"pinned": []}
    assert manage(client, "delete", "Budget")["result"] == {"deleted": "Budget"}
    assert "no saved panel" in manage(client, "open", "Budget")["error"]
    assert "action must be" in manage(client, "explode")["error"]


def test_pin_limit_and_recent_cap(client):
    for i in range(12):
        show(client, title=f"Panel {i}", sections=PLAN)
    assert len(manage(client, "list")["result"]["recent"]) == 10
    for i in range(11, 5, -1):
        assert "pinned" in manage(client, "pin", f"Panel {i}")["result"]
    assert "at most 6" in manage(client, "pin", "Panel 5")["error"]


def test_checklist_tick_endpoint(client):
    show(client, title="Packing", sections=PLAN)
    manage(client, "pin", "Packing")
    url = "/api/panels/packing/check"
    assert client.post(url, headers=HEADERS, json={"section": 0, "item": 0, "done": True}).json() == {"ok": True}
    for p in (client.get("/api/panels", headers=HEADERS).json()["pinned"][0], client.post("/api/tools/manage_panels", headers=HEADERS,
                json={"args": {"action": "open", "name": "Packing"}}).json()["ui"]["panel"]):
        assert p["sections"][0]["items"][0]["done"] is True                      # pinned AND recent copies updated
    assert client.post(url, headers=HEADERS, json={"section": 0, "item": 1, "done": False}).json() == {"ok": True}
    for body, code in [({"section": 9, "item": 0, "done": True}, 404), ({"section": 0, "item": 99, "done": True}, 404),
                       ({"section": -1, "item": 0, "done": True}, 404), ({"section": "0", "item": 0, "done": True}, 400),
                       ({"section": 0, "item": 0, "done": "yes"}, 400), ({"section": True, "item": 0, "done": True}, 400)]:
        assert client.post(url, headers=HEADERS, json=body).status_code == code, body
    assert client.post("/api/panels/nope/check", headers=HEADERS, json={"section": 0, "item": 0, "done": True}).status_code == 404
    assert client.post(url, json={"section": 0, "item": 0, "done": True}).status_code == 401
    assert client.get("/api/panels").status_code == 401


def test_guest_mode_panels(client):
    show(client, title="Private plan", sections=PLAN)
    manage(client, "pin", "Private plan")
    assert client.get("/api/panels", headers=G).json() == {"pinned": []}
    assert client.post("/api/panels/private-plan/check", headers=G, json={"section": 0, "item": 0, "done": True}).status_code == 403
    assert manage(client, "list", headers=G) == {"error": "Guest mode is on"}
    j = show(client, headers=G, title="Guest chart", sections=PLAN)
    assert j["ui"]["type"] == "panel"                                          # guests can still SEE a panel...
    assert "Guest chart" not in json.dumps(manage(client, "list"))               # ...but it is never saved


# ---- adaptive screen (CONTRACT "Adaptive screen") ----
def test_new_kinds_width_icon_and_mood_accent():
    p = sanitize_panel([
        {"kind": "hero", "title": "Tomorrow", "width": "half", "items": [{"value": "31", "detail": "Sunny", "icon": "sun"}]},
        {"kind": "tiles", "width": "FULL", "items": [{"title": "Mon", "value": "30", "icon": "RAIN"}, {"title": "Tue", "icon": "tornado"}]},
        {"kind": "compare", "width": "wide", "columns": ["Camera", "Battery"],
         "items": [{"title": "A", "value": "$900", "cells": ["50 MP", "5000 mAh"]}, {"title": "B", "value": "$700", "cells": ["12 MP"]}]}],
        title="Weather", mood="Sunny")
    h, t, c = p["sections"]
    assert (h["kind"], h["width"], h["items"][0]["icon"]) == ("hero", "half", "sun")
    assert t["width"] == "full" and t["items"][0]["icon"] == "rain" and "icon" not in t["items"][1]
    assert c["kind"] == "compare" and "width" not in c and c["columns"] == ["Camera", "Battery"]
    assert p["mood"] == "sunny" and p["accent"] == "amber"


@pytest.mark.parametrize("mood,accent", [("warm", "amber"), ("sunny", "amber"), ("cool", "blue"), ("fresh", "green"),
                                         ("calm", "teal"), ("alert", "rose"), ("neutral", "blue"), ("purple", "blue"), ("", "blue")])
def test_accent_derived_from_mood(mood, accent):
    p = sanitize_panel([{"kind": "text", "text": "x"}], "T", mood=mood)
    assert p["accent"] == accent and p["mood"] == (mood if mood in ("warm", "sunny", "cool", "fresh", "calm", "alert", "neutral") else "neutral")


def test_explicit_accent_wins_and_old_stored_panels_stay_valid():
    assert sanitize_panel([{"kind": "text", "text": "x"}], "T", accent="violet", mood="warm")["accent"] == "violet"
    old = {"id": "trip", "title": "Trip", "subtitle": "s", "accent": "teal", "sections": [{"kind": "list", "items": [{"title": "a", "done": True}]}]}
    p = sanitize_panel(old)
    assert p["id"] == "trip" and p["accent"] == "teal" and p["mood"] == "neutral" and p["sections"][0]["items"][0]["done"] is True
    assert sanitize_panel(p) == p                                                  # idempotent


def test_untitled_panel_is_named_after_first_section():
    a = sanitize_panel([{"kind": "text", "text": "x"}, {"kind": "list", "title": "Pancakes", "items": ["a"]}])
    b = sanitize_panel([{"kind": "list", "title": "Phones", "items": ["a"]}])
    c = sanitize_panel([{"kind": "text", "text": "x"}], subtitle="Just a note")
    d = sanitize_panel([{"kind": "text", "text": "x"}])
    assert (a["title"], a["id"]) == ("Pancakes", "pancakes") and b["id"] == "phones" and c["title"] == "Just a note" and d["title"] == "Panel"


def test_show_panel_without_title_and_mood_only(client):
    j = show(client, mood="cool", sections=[{"kind": "hero", "title": "Rain tomorrow", "items": [{"value": "18", "icon": "rain"}]}])
    assert j["ui"]["panel"]["id"] == "rain-tomorrow" and j["ui"]["panel"]["accent"] == "blue"
    j2 = show(client, mood="fresh", sections=[{"kind": "text", "title": "Other", "text": "x"}])
    assert [p for p in manage(client, "list")["result"]["recent"]] == ["Other", "Rain tomorrow"]   # no "Panel" collision
    for args in ({"mood": "calm"}, {"mood": "calm", "sections": []}):
        m = show(client, **args)
        assert m == {"result": {"mood": "calm"}, "ui": {"type": "mood", "mood": "calm"}}
    assert manage(client, "list")["result"]["recent"] == ["Other", "Rain tomorrow"]   # mood only stores nothing
    assert "error" in show(client, mood="neutral") and "error" in show(client, mood="bogus") and "error" in show(client)
    assert j2["ui"]["panel"]["mood"] == "fresh"


def test_show_panel_declaration_has_no_accent_and_nothing_required(client):
    import registry
    t = next(t for t in registry.get_registry().all_tools(False) if t["name"] == "show_panel")
    props = t["parameters"]["properties"]
    assert "accent" not in props and not t["parameters"].get("required") and "mood" in props
    sec = props["sections"]["items"]["properties"]
    assert {"hero", "tiles", "compare"} <= set(sec["kind"]["enum"]) and sec["width"]["enum"] == ["half", "full"]
    assert "icon" in sec["items"]["items"]["properties"]


def test_prompt_snippet_has_no_drawing_language():
    import asyncio
    from ctx import make_ctx
    from plugins.panels import Plugin
    s = asyncio.run(Plugin().system_prompt_snippet(make_ctx()))
    for w in ("display", "svg", "html", "draw"):
        assert w not in s.lower()
    for w in ("set_home", "hero", "compare", "timeline", "never read"):
        assert w in s


def test_item_text_label_name_fall_back_to_title():
    p = sanitize_panel([{"kind": "checklist", "items": [{"text": "flour"}, {"label": "milk"}, {"name": "egg"}, {"title": "salt", "text": "x"}]}], "T")
    assert [i["title"] for i in p["sections"][0]["items"]] == ["flour", "milk", "egg", "salt"]


def test_keep_leaves_the_screen_and_stores_nothing(client):
    assert show(client, keep=True) == {"result": {"kept": True}, "ui": {"type": "keep"}}
    assert show(client, keep=True, mood="warm")["ui"] == {"type": "keep", "mood": "warm"}
    assert manage(client, "list")["result"]["recent"] == []
    j = show(client, keep=True, title="New", sections=[{"kind": "text", "text": "x"}])   # content wins over keep
    assert j["ui"]["type"] == "panel"
