import device_tools
import registry
import session


def fresh():
    registry.reset_registry()
    return registry.get_registry()


def test_discovers_builtin_plugins_and_skips_template():
    r = fresh()
    assert {"spotify", "memory", "reminders", "search", "weather", "info"} <= set(r.plugins)  # v2 adds more
    assert "template" not in r.plugins and not r.failed


def test_tool_names_unique_and_targets():
    r = fresh()
    names = [t["name"] for t in r.all_tools()]
    assert len(names) == len(set(names))
    tt = r.tool_targets()
    assert tt["set_timer"] == "device" and tt["get_time"] == "hub"
    for d in device_tools.DEVICE_TOOLS:
        assert tt[d["name"]] == "device"


def test_plugins_disabled_without_env_and_reported():
    r = fresh()
    st = {s.name: s for s in r.status()}
    assert not st["spotify"].enabled and st["spotify"].missing_env == ["SPOTIFY_CLIENT_ID", "SPOTIFY_CLIENT_SECRET"]
    assert not st["search"].enabled
    assert st["weather"].enabled
    assert "play" not in r.tool_targets() and "web_search" not in r.tool_targets()


def test_plugins_enable_with_env(monkeypatch):
    monkeypatch.setenv("SPOTIFY_CLIENT_ID", "a")
    monkeypatch.setenv("SPOTIFY_CLIENT_SECRET", "b")
    monkeypatch.setenv("GEMINI_API_KEY", "c")
    monkeypatch.setenv("TAVILY_API_KEY", "tvly-test")
    r = fresh()
    tt = r.tool_targets()
    for n in ["play", "pause", "resume", "next", "previous", "set_spotify_volume", "whats_playing", "like_current_song",
              "unlike_current_song", "list_my_playlists", "play_my_playlist", "add_current_to_playlist", "recommend",
              "web_search", "get_weather", "get_time", "remember", "forget", "recall", "add_reminder",
              "list_reminders", "delete_reminder"]:
        assert tt[n] == "hub", n


def test_duplicate_tool_rejected():
    class P(registry.BasePlugin):
        name = "dup"
        tools = [{"name": "get_time", "description": "x", "parameters": {"type": "object", "properties": {}}}]

    r = fresh()
    try:
        r.register(P())
        assert False
    except ValueError:
        pass


def test_schema_conversion_and_declaration():
    d = session.declaration(
        {"name": "x", "description": "d", "parameters": {
            "type": "object", "additionalProperties": False,
            "properties": {"a": {"type": "integer", "default": 1}, "b": {"type": "array", "items": {"type": "string"}}},
            "required": ["a"]}}
    )
    assert d["parameters"]["type"] == "OBJECT"
    assert d["parameters"]["properties"]["a"] == {"type": "INTEGER"}
    assert d["parameters"]["properties"]["b"]["items"]["type"] == "STRING"
    assert "additionalProperties" not in d["parameters"]
    assert d["behavior"] == "BLOCKING"
    empty = session.declaration({"name": "y", "description": "d", "parameters": {"type": "object", "properties": {}}})
    assert "parameters" not in empty


async def test_build_setup_shape(monkeypatch):
    from ctx import make_ctx
    r = fresh()
    await make_ctx().store.set("memory:facts", [{"id": "1", "text": "user likes chai", "ts": 1}])
    s = await session.build_setup(make_ctx(), r)
    assert s["model"] == "models/gemini-4-live"
    assert s["generationConfig"]["responseModalities"] == ["AUDIO"]
    text = s["systemInstruction"]["parts"][0]["text"]
    assert "Frizz" in text and "user likes chai" in text and "Asia/Kolkata" in text
    names = [d["name"] for d in s["tools"][0]["functionDeclarations"]]
    assert "set_timer" in names and "get_time" in names
    assert s["inputAudioTranscription"] == {} and s["outputAudioTranscription"] == {}
