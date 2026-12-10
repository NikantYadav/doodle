"""Tool-declaration budget: the Live setup is sent on every session start, so it must stay small."""
import asyncio
import json

import registry
import session
from ctx import make_ctx

BUDGET_BYTES = 13_800  # real size 13,688 B (screen-by-default prompt, show_panel keep, identify_song)


def _setup(monkeypatch, guest=False):
    for k, v in dict(SPOTIFY_CLIENT_ID="a", SPOTIFY_CLIENT_SECRET="b", GEMINI_API_KEY="c", YOUTUBE_API_KEY="y", TAVILY_API_KEY="tvly-t",
                     SUBSTACK_FEEDS="https://a.example/feed", LIFEOS_URL="https://x.example",
                     LIFEOS_EMAIL="e", LIFEOS_PASSWORD="p").items():
        monkeypatch.setenv(k, v)
    reg = registry.get_registry()
    return asyncio.run(session.build_setup(make_ctx(guest=guest), reg, "gemini-live-test"))


def test_setup_fits_budget_with_everything_enabled(monkeypatch):
    s = _setup(monkeypatch)
    assert len(json.dumps(s)) <= BUDGET_BYTES


def test_tool_names_unique_and_new_device_tools_declared(monkeypatch):
    s = _setup(monkeypatch)
    names = [t["name"] for t in s["tools"][0]["functionDeclarations"]]
    assert len(names) == len(set(names))
    for n in ("open_url", "media_control", "close_screen", "set_guest_mode", "lifeos_read", "youtube_play",
              "find_articles", "open_article", "show_panel", "manage_panels", "set_home", "identify_song"):
        assert n in names, n
    assert "display" not in names
    # old tools keep their names
    for n in ("set_timer", "cancel_timer", "set_volume", "set_brightness", "open_app", "stop_listening",
              "get_device_status", "get_time", "remember", "forget", "recall", "add_reminder", "list_reminders",
              "delete_reminder", "web_search", "get_weather"):
        assert n in names, n


def test_lifeos_is_read_only_in_tool_list(monkeypatch):
    s = _setup(monkeypatch)
    names = [t["name"] for t in s["tools"][0]["functionDeclarations"]]
    assert [n for n in names if n.startswith("lifeos")] == ["lifeos_read"]


def test_live_setup_never_contains_google_search(monkeypatch):
    """Live closes with 1011 (no quota) when googleSearch is in the setup; only function declarations are allowed."""
    s = _setup(monkeypatch)
    assert all(set(t) == {"functionDeclarations"} for t in s["tools"])
    assert "googleSearch" not in json.dumps(s) and "google_search" not in json.dumps(s)


def test_set_home_declared_per_contract(monkeypatch):
    s = _setup(monkeypatch)
    d = next(t for t in s["tools"][0]["functionDeclarations"] if t["name"] == "set_home")
    p = d["parameters"]["properties"]
    assert set(p) == {"clock", "position", "weather", "greeting", "date", "pinned", "accent", "theme", "reset"}
    assert p["clock"]["enum"] == ["small", "normal", "large", "hidden", "smaller", "larger"]
    assert p["accent"]["enum"] == ["default", "teal", "green", "blue", "amber", "red"] and "required" not in d["parameters"]
    assert registry.get_registry().is_device_tool("set_home")
