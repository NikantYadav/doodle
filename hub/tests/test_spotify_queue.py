import asyncio
import json
from urllib.parse import parse_qs, urlparse

import httpx

from test_spotify import DEVICES, _tr, call, put_tokens, sp_env  # noqa: F401


def _setup(mock):
    asyncio.run(put_tokens())

    def search(req):
        q = parse_qs(urlparse(str(req.url)).query)["q"][0]
        hits = {"Song A Artist One": [_tr("x", "Song A", "Cover Band"), _tr("a", "Song A", "Artist One")],
                "Song B": [_tr("b", "Song B", "Artist Two")]}
        return httpx.Response(200, json={"tracks": {"items": hits.get(q, [])}})

    mock.add("GET", "/v1/search", search)
    mock.add("GET", "/v1/me/player/devices", {"devices": [DEVICES["devices"][0]]})
    mock.add("PUT", "/v1/me/player/play", None)


def test_add_keeps_order_prefers_artist_and_reports_missing(client, sp_env, mock):  # noqa: F811
    _setup(mock)
    mock.add("POST", "/v1/me/player/queue", None)
    r = call(client, "queue_songs", action="add", songs=["Song A - Artist One", "Nope - Nobody", "Song B", "Song B"])
    assert r["result"] == {"queued": ["Song A by Artist One", "Song B by Artist Two"], "not_added": ["Nope - Nobody"]}
    uris = [parse_qs(urlparse(str(h[1])).query)["uri"][0] for h in mock.hits("POST", "/me/player/queue")]
    assert uris == ["spotify:track:a", "spotify:track:b"]
    assert not mock.hits("PUT", "/me/player/play")


def test_play_now_starts_the_set(client, sp_env, mock):  # noqa: F811
    _setup(mock)
    r = call(client, "queue_songs", action="play_now", songs=["Song B", "Song A - Artist One"])
    assert r["ui"]["type"] == "now_playing"
    assert json.loads(mock.hits("PUT", "/me/player/play")[0][2]) == {"uris": ["spotify:track:b", "spotify:track:a"]}


def test_show_and_errors(client, sp_env, mock):  # noqa: F811
    _setup(mock)
    mock.add("GET", "/v1/me/player/queue", {"currently_playing": None, "queue": [_tr("b", "Song B", "Artist Two")]})
    assert call(client, "queue_songs", action="show")["result"]["up_next"] == ["Song B by Artist Two"]
    assert "error" in call(client, "queue_songs", action="add")
    assert "error" in call(client, "queue_songs", action="add", songs=["Nope - Nobody"])


def test_names_in_other_scripts_and_filler_names_match():
    import fuzzy
    assert fuzzy.score("तुम ही हो", "तुम ही हो") == 1.0
    assert fuzzy.score("My Playlist", "my playlist") == 1.0
    assert fuzzy.score("तुम ही हो", "Blinding Lights") < 0.5
