import json
import time
from urllib.parse import parse_qs, urlparse

import httpx
import pytest

import gemini
from plugins import spotify as sp_mod

from conftest import HEADERS


PLAYLISTS = [
    {"name": "Gym Beast Mode", "id": "p1"}, {"name": "Chill Evenings", "id": "p2"},
    {"name": "Road Trip 2024", "id": "p3"}, {"name": "Daily Mix 1", "id": "p4"}, {"name": "Lo-Fi Beats", "id": "p5"},
]


def test_fuzzy_playlist_match():
    m = lambda q: (sp_mod.match_playlist(q, PLAYLISTS) or {}).get("name")
    assert m("gym") == "Gym Beast Mode"
    assert m("my gym playlist") == "Gym Beast Mode"
    assert m("chill evening") == "Chill Evenings"
    assert m("road trip") == "Road Trip 2024"
    assert m("lofi beats") == "Lo-Fi Beats"
    assert m("CHILL EVENINGS") == "Chill Evenings"
    assert m("classical opera") is None


@pytest.fixture
def sp_env(monkeypatch):
    monkeypatch.setenv("SPOTIFY_CLIENT_ID", "cid")
    monkeypatch.setenv("SPOTIFY_CLIENT_SECRET", "sec")
    monkeypatch.setenv("GEMINI_API_KEY", "g")
    monkeypatch.setattr(sp_mod, "DEVICE_SETTLE_SECONDS", 0)
    monkeypatch.setattr(sp_mod, "VERIFY_SECONDS", 0)


async def put_tokens(expires_in=3600, access="AT"):
    from ctx import make_ctx
    await make_ctx().store.set(sp_mod.TOKEN_KEY, {
        "access_token": access, "refresh_token": "RT", "expires_at": time.time() + expires_in})


def call(client, n, **a):
    return client.post(f"/api/tools/{n}", headers=HEADERS, json={"args": a}).json()


def test_oauth_login_and_callback(client, sp_env, mock):
    assert client.get("/api/spotify/login", follow_redirects=False).status_code == 401
    r = client.get("/api/spotify/login?key=test-key", follow_redirects=False, headers={"host": "frizz.example.com", "x-forwarded-proto": "https"})
    assert r.status_code == 302
    u = urlparse(r.headers["location"])
    q = parse_qs(u.query)
    assert u.netloc == "accounts.spotify.com" and q["client_id"] == ["cid"] and q["response_type"] == ["code"]
    assert q["redirect_uri"] == ["https://frizz.example.com/api/spotify/callback"]
    assert "user-modify-playback-state" in q["scope"][0] and "playlist-modify-private" in q["scope"][0]
    state = q["state"][0]

    assert client.get("/api/spotify/callback?code=c&state=bogus").status_code == 400
    mock.add("POST", "accounts.spotify.com/api/token", {"access_token": "AT1", "refresh_token": "RT1", "expires_in": 3600})
    ok = client.get(f"/api/spotify/callback?code=thecode&state={state}")
    assert ok.status_code == 200 and "connected" in ok.text
    body = parse_qs(mock.calls[-1][2].decode())
    assert body["grant_type"] == ["authorization_code"] and body["code"] == ["thecode"]
    assert body["redirect_uri"] == ["https://frizz.example.com/api/spotify/callback"]
    # state is single-use
    assert client.get(f"/api/spotify/callback?code=c&state={state}").status_code == 400


async def test_token_auto_refresh(sp_env, mock):
    from ctx import make_ctx
    await put_tokens(expires_in=10)  # about to expire
    mock.add("POST", "accounts.spotify.com/api/token", {"access_token": "NEW", "expires_in": 3600})
    s = sp_mod.Spotify(make_ctx())
    assert await s.access_token() == "NEW"
    saved = await make_ctx().store.get(sp_mod.TOKEN_KEY)
    assert saved["access_token"] == "NEW" and saved["refresh_token"] == "RT"  # kept when not rotated


def test_not_connected_error(client, sp_env):
    r = call(client, "pause")
    assert "isn't connected" in r["error"]


DEVICES = {"devices": [
    {"id": "phone", "name": "Pixel", "is_active": True, "is_restricted": False},
    {"id": "tab", "name": "Lenovo Tab Frizz", "is_active": False, "is_restricted": False}]}


def test_play_search_and_device_targeting(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    monkeypatch.setenv("SPOTIFY_DEVICE_NAME", "frizz")
    mock.add("GET", "/v1/me/player/devices", DEVICES)
    mock.add("GET", "/v1/search", {"tracks": {"items": [{
        "type": "track", "name": "Bohemian Rhapsody", "uri": "spotify:track:t1",
        "artists": [{"name": "Queen"}], "album": {"images": [{"url": "http://img"}]}}]}})
    mock_play_lists(mock)
    mock.add("PUT", "/v1/me/player", None)
    _ready("sp1")
    j = call(client, "play", query="bohemian rhapsody")
    assert j["result"]["playing"] == "Bohemian Rhapsody" and j["result"]["device"] == "Lenovo Tab Frizz"
    assert j["ui"] == {"type": "now_playing", "title": "Bohemian Rhapsody", "subtitle": "Queen", "image": "http://img"}
    # transferred to the tablet (name match) before playing, and play targeted the tablet
    transfer = [c for c in mock.calls if c[0] == "PUT" and c[1].endswith("/v1/me/player")]
    assert json.loads(transfer[0][2]) == {"device_ids": ["tab"], "play": False}
    play = mock.hits("PUT", "/me/player/play")[0]
    assert "device_id=tab" in play[1]
    assert json.loads(play[2]) == {"context_uri": "spotify:playlist:sp1", "offset": {"uri": "spotify:track:t1"}}
    assert "limit=5" in mock.hits("GET", "/v1/search")[0][1]


def _now(uri, context=None):
    return {"is_playing": True, "item": {"type": "track", "name": "x", "uri": uri}, "context": {"uri": context} if context else None}


def sim_player(mock):
    """A player that plays what it is told to: GET /me/player shows the last PUT /me/player/play."""
    state = {"now": {}}

    def put(req):
        body = json.loads(req.content or b"{}")
        if body.get("context_uri"):
            first = (body.get("offset") or {}).get("uri") or "spotify:track:first"
            state["now"] = _now(first, body["context_uri"])
        elif body.get("uris"):
            state["now"] = _now(body["uris"][0])
        return None

    mock.add("PUT", "/v1/me/player/play", put)
    return state


def mock_play_lists(mock, existing=()):
    made = []

    def create(req):
        made.append(json.loads(req.content))
        return {"id": f"new{len(made)}"}

    mock.add("GET", "/v1/me/playlists", {"items": list(existing), "next": None})
    mock.add("POST", "/v1/me/playlists", create)
    mock.add("POST", "/items", {"snapshot_id": "s"})
    mock.add("DELETE", "/v1/me/library", None)
    return made


def _mine(pid):
    return {"id": pid, "name": "Frizz", "uri": f"spotify:playlist:{pid}", "description": sp_mod.PLAY_DESC}


def _played(mock):
    return [json.loads(c[2]).get("context_uri") for c in mock.hits("PUT", "/me/player/play")]


def _frizz_state(client=None):
    import asyncio
    from ctx import make_ctx
    return asyncio.run(make_ctx().store.get(sp_mod.PLAY_KEY))


def _spare():
    import asyncio
    from ctx import make_ctx
    v = asyncio.run(make_ctx().store.get(sp_mod.PLAY_SPARE))
    return v["id"] if isinstance(v, dict) else v


def _ready(pid="sp1", age=60):
    """An empty Frizz playlist that has been waiting for `age` seconds."""
    import asyncio
    from ctx import make_ctx
    asyncio.run(make_ctx().store.set(sp_mod.PLAY_SPARE, {"id": pid, "at": time.time() - age}))


def _steps(mock):
    """What was done to playlists, in order: create, add:<id>, play:<playlist or album id, or "uris">, delete:<id>."""
    out = []
    for method, url, body in mock.calls:
        path = urlparse(url).path
        if method == "POST" and path == "/v1/me/playlists":
            out.append("create")
        elif method == "POST" and path.endswith("/items"):
            out.append("add:" + path.split("/")[3])
        elif method == "PUT" and path == "/v1/me/player/play":
            ctx = json.loads(body).get("context_uri", "uris")
            out.append("play:" + ctx.split(":")[-1])
        elif method == "DELETE" and path == "/v1/me/library":
            out.append("delete:" + parse_qs(urlparse(url).query)["uris"][0].split(":")[-1])
    return out


def _deletes(mock):
    return [x for x in _steps(mock) if x.startswith("delete")]


def _setup_play(mock, existing=(), player=True):
    mock.add("GET", "/v1/me/player/devices", {"devices": [DEVICES["devices"][0]]})
    if player:
        state = sim_player(mock)
        mock.add("GET", "/v1/me/player", lambda req: state["now"])
    mock.add("GET", "/v1/search", {"tracks": {"items": [{
        "type": "track", "name": "New Song", "uri": "spotify:track:new", "artists": [{"name": "A"}],
        "album": {"uri": "spotify:album:al", "images": []}}]}})
    return mock_play_lists(mock, existing)


def _direct_play(uri):
    """The tool called without the web layer: the background part is never run (as when the platform cuts it off)."""
    import asyncio
    from ctx import make_ctx
    return asyncio.run(sp_mod.Plugin().call("play", {"uri": uri}, make_ctx()))


def test_song_plays_from_the_ready_playlist_and_the_chores_follow(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    made = _setup_play(mock)
    _ready("sp1")
    call(client, "play", uri="spotify:track:t0")
    assert json.loads(mock.hits("POST", "/playlists/sp1/items")[0][2]) == {"uris": ["spotify:track:t0"]}
    assert _steps(mock) == ["add:sp1", "play:sp1", "create"]  # the song first; the next ready playlist after it
    assert [m["public"] for m in made] == [False] and made[0]["name"] == "Frizz" and made[0]["description"].startswith("Frizz plays")
    assert _spare() == "new1" and _frizz_state() == {"current": "sp1", "old": []}
    call(client, "play", uri="spotify:track:t1")
    assert _steps(mock)[3:] == ["add:new1", "play:new1", "create", "delete:sp1"]  # song first, chores after
    assert _spare() == "new2" and _frizz_state() == {"current": "new1", "old": []}


def test_without_a_ready_playlist_the_song_comes_from_its_album(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    _setup_play(mock)
    assert call(client, "play", query="new song")["result"]["playing"] == "New Song"
    assert _steps(mock) == ["play:al", "create"]  # nothing was made on the spot; the ready one comes after the reply
    assert _spare() == "new1" and _frizz_state() == {"current": None, "old": []}
    call(client, "play", query="new song")  # now there is one
    assert _steps(mock)[2:4] == ["add:new1", "play:new1"]


def test_cut_off_housekeeping_heals_on_a_later_play(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    _setup_play(mock)
    _ready("sp1")
    _direct_play("spotify:track:t0")
    _direct_play("spotify:track:t1")  # the ready one is gone and nothing makes the next: this one comes from "uris"
    assert _spare() is None and _frizz_state() == {"current": None, "old": ["sp1"]}
    mock.calls.clear()
    call(client, "play", uri="spotify:track:t2")  # still nothing ready, but the chores now run
    assert _steps(mock) == ["play:uris", "create", "delete:sp1"]
    assert _spare() == "new1" and _frizz_state() == {"current": None, "old": []}


def test_two_quick_songs_never_share_the_ready_playlist(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    _setup_play(mock)
    _ready("ready")
    _direct_play("spotify:track:t0")
    _direct_play("spotify:track:t1")  # the ready one is taken: this one plays without a playlist
    assert _steps(mock) == ["add:ready", "play:ready", "play:uris"]


def test_cold_store_removes_leftovers_but_not_the_ones_in_use(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    users = {"id": "u1", "name": "Frizz", "uri": "spotify:playlist:u1", "description": "my own"}
    _setup_play(mock, [_mine("a"), users, _mine("b"), _mine("new1")])  # new1: the ready one this play will make
    call(client, "play", uri="spotify:track:t1")
    assert _deletes(mock) == ["delete:a", "delete:b"]  # not the user's own "Frizz", not the ready one
    assert call(client, "list_my_playlists")["result"]["playlists"] == ["Frizz"]  # theirs is the only one listed


def test_earlier_formats_of_the_saved_state_are_cleaned_up(client, sp_env, mock):
    import asyncio
    from ctx import make_ctx
    asyncio.run(put_tokens())
    store = make_ctx().store
    _setup_play(mock)
    asyncio.run(store.set(sp_mod.PLAY_KEY, {"ids": ["a", "b"], "last": 1}))  # two playlists taking turns
    call(client, "play", uri="spotify:track:t1")
    assert _deletes(mock) == ["delete:a", "delete:b"]
    mock.calls.clear()
    asyncio.run(store.set(sp_mod.PLAY_KEY, {"current": "c", "old": ["d"]}))  # a new playlist for every song
    call(client, "play", uri="spotify:track:t2")
    assert _deletes(mock) == ["delete:d", "delete:c"]
    assert not mock.hits("GET", "/v1/me/playlists")  # remembered, so no library listing


def test_spare_in_the_old_format_still_works(client, sp_env, mock):
    import asyncio
    from ctx import make_ctx
    asyncio.run(put_tokens())
    _setup_play(mock)
    asyncio.run(make_ctx().store.set(sp_mod.PLAY_SPARE, "plain-id"))  # before the creation time was kept
    call(client, "play", uri="spotify:track:t1")
    assert _steps(mock)[:2] == ["add:plain-id", "play:plain-id"]


def test_playlist_that_cannot_be_removed_is_retried_later(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("DELETE", "/v1/me/library", {"error": {"message": "no"}}, 403)
    mock.add("DELETE", "/followers", {"error": {"message": "gone"}}, 403)
    _setup_play(mock)
    _ready("sp1")
    call(client, "play", uri="spotify:track:t1")
    assert call(client, "play", uri="spotify:track:t2")["result"]["playing"]  # a failed removal never fails the play
    assert _frizz_state() == {"current": "new1", "old": ["sp1"]}
    mock.routes[:] = [r for r in mock.routes if r[1] not in ("/v1/me/library", "/followers")]
    mock.add("DELETE", "/v1/me/library", None)
    call(client, "play", uri="spotify:track:t3")
    assert _deletes(mock)[-2:] == ["delete:sp1", "delete:new1"]
    assert _frizz_state() == {"current": "new2", "old": []}


def test_older_unfollow_call_is_the_second_try(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("DELETE", "/v1/me/library", {"error": {"message": "no"}}, 403)
    mock.add("DELETE", "/playlists/sp1/followers", None)
    _setup_play(mock)
    _ready("sp1")
    call(client, "play", uri="spotify:track:t1")
    call(client, "play", uri="spotify:track:t2")
    assert mock.hits("DELETE", "/playlists/sp1/followers") and _frizz_state()["old"] == []


PUBLIC = {"x-forwarded-proto": "https", "host": "frizz.example.com"}  # as seen behind Vercel


def _public_play(client, uri="spotify:track:t0"):
    return client.post("/api/tools/play", headers={**HEADERS, **PUBLIC}, json={"args": {"uri": uri}}).json()


def _qstash(mock, status=201):
    seen = []
    mock.add("POST", "qstash", lambda req: seen.append(req) or httpx.Response(status, json={"messageId": "m"}))
    return seen


def test_housekeeping_goes_to_qstash_and_runs_when_it_calls_back(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    monkeypatch.setenv("QSTASH_TOKEN", "qt")
    _setup_play(mock)
    _ready("sp1")
    seen = _qstash(mock)  # QStash answers 201 (Created)
    assert _public_play(client)["result"]["playing"]
    assert len(seen) == 1 and seen[0].headers["authorization"] == "Bearer qt" and seen[0].headers["upstash-retries"] == "2"
    url = str(seen[0].url)
    prefix = "https://qstash.upstash.io/v2/publish/https://frizz.example.com/api/spotify/housekeeping/"
    assert url.startswith(prefix)
    assert _steps(mock) == ["add:sp1", "play:sp1"]  # the hub itself did nothing after the song
    key = url[len(prefix):]
    assert client.post(f"/api/spotify/housekeeping/{key}").json() == {"ok": True}  # QStash calling back
    assert _steps(mock) == ["add:sp1", "play:sp1", "create"] and _spare() == "new1"
    assert client.post(f"/api/spotify/housekeeping/{key}").json() == {"ok": True}  # a retry changes nothing
    assert _steps(mock) == ["add:sp1", "play:sp1", "create"]


def test_housekeeping_route_needs_the_one_time_key(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    _setup_play(mock)
    r = client.post("/api/spotify/housekeeping/made-up")
    assert r.status_code == 489 and r.headers["upstash-nonretryable-error"] == "true"
    assert _steps(mock) == []


def test_regional_qstash_address_is_used(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    monkeypatch.setenv("QSTASH_TOKEN", "qt")
    monkeypatch.setenv("QSTASH_URL", "https://qstash-us-east-1.upstash.io/")
    _setup_play(mock)
    seen = _qstash(mock)
    _public_play(client)
    assert str(seen[0].url).startswith("https://qstash-us-east-1.upstash.io/v2/publish/https://frizz.example.com/")


def test_refusing_qstash_means_the_hub_does_it_itself(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    monkeypatch.setenv("QSTASH_TOKEN", "qt")
    _setup_play(mock)
    _ready("sp1")
    _qstash(mock, status=401)
    assert _public_play(client)["result"]["playing"]
    assert _steps(mock) == ["add:sp1", "play:sp1", "create"]  # the ready playlist, made in-process after the song


def test_any_2xx_from_qstash_counts_as_taken(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    monkeypatch.setenv("QSTASH_TOKEN", "qt")
    _setup_play(mock)
    _ready("sp1")
    _qstash(mock, status=200)
    _public_play(client)
    assert _steps(mock) == ["add:sp1", "play:sp1"]  # not also done in-process


def test_qstash_is_not_used_without_a_public_https_address(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    monkeypatch.setenv("QSTASH_TOKEN", "qt")
    _setup_play(mock)
    _ready("sp1")
    seen = _qstash(mock)
    call(client, "play", uri="spotify:track:t0")  # http://testserver, like a local run
    assert not seen and _steps(mock) == ["add:sp1", "play:sp1", "create"]


def _qstash_health(client):
    return client.get("/api/health", headers=HEADERS).json()["qstash"]


def test_health_says_whether_qstash_is_set_up_and_what_happened(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    _setup_play(mock)
    assert _qstash_health(client) == {"configured": False, "url": "https://qstash.upstash.io", "last": None, "play_last": None}
    monkeypatch.setenv("QSTASH_TOKEN", "qt")
    assert _qstash_health(client)["configured"] is True
    call(client, "play", uri="spotify:track:t0")  # a local-looking address
    last = _qstash_health(client)["last"]
    assert last["ok"] is False and "public https" in last["why"] and "testserver" in last["why"]
    _qstash(mock, status=401)
    _public_play(client, "spotify:track:t1")
    last = _qstash_health(client)["last"]
    assert last["ok"] is False and "HTTP 401" in last["why"]
    mock.routes[:] = [r for r in mock.routes if r[1] != "qstash"]
    _qstash(mock)
    _public_play(client, "spotify:track:t2")
    assert _qstash_health(client)["last"]["ok"] is True and _qstash_health(client)["last"]["why"] == "handed to QStash"
    assert "qt" not in json.dumps(client.get("/api/health", headers=HEADERS).json())  # never the token


def test_health_says_how_the_last_song_started(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    _setup_play(mock)
    _ready("sp1", age=42)
    call(client, "play", uri="spotify:track:t0")
    last = _qstash_health(client)["play_last"]
    assert last["how"] == "playlist" and last["check"] == "ok" and 41 <= last["spare_age"] <= 44
    call(client, "play", uri="spotify:track:t1")  # the next ready playlist was only just made
    assert _qstash_health(client)["play_last"]["spare_age"] < 5


def _play_with_player_states(mock, states):
    """Playback state as the player reports it, one entry per request (the last one repeats)."""
    left = list(states)
    mock.add("GET", "/v1/me/player/devices", {"devices": [DEVICES["devices"][0]]})
    mock.add("GET", "/v1/me/player", lambda req: left.pop(0) if len(left) > 1 else left[0])
    mock.add("GET", "/v1/search", {"tracks": {"items": [{
        "type": "track", "name": "New Song", "uri": "spotify:track:new", "artists": [{"name": "A"}],
        "album": {"uri": "spotify:album:al", "images": []}}]}})
    made = mock_play_lists(mock)
    mock.add("PUT", "/v1/me/player/play", None)
    _ready("sp1")
    return made


def _plays(mock):
    return [x for x in _steps(mock) if x.startswith("play")]


def test_wrong_song_from_an_outdated_playlist_is_replaced(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    _play_with_player_states(mock, [_now("spotify:track:old", "spotify:playlist:sp1")])
    assert call(client, "play", query="new song")["result"]["playing"] == "New Song"
    assert _plays(mock) == ["play:sp1", "play:al"]
    st = _frizz_state()  # not playing from it after all: it goes
    assert st["current"] is None and ("delete:sp1" in _steps(mock) or "sp1" in st["old"])
    assert _qstash_health(client)["play_last"]["check"] == "wrong"


def test_nothing_loaded_when_the_time_is_up_counts_as_wrong(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())  # the player has our playlist (it was cached empty) but never plays the song
    _play_with_player_states(mock, [{"context": {"uri": "spotify:playlist:sp1"}}])
    call(client, "play", query="new song")
    assert _plays(mock) == ["play:sp1", "play:al"]


def test_player_with_no_state_at_all_gets_the_song_from_its_album(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())  # it could not load the playlist and gave up: nothing is playing, no device state
    _play_with_player_states(mock, [{}])
    call(client, "play", query="new song")
    assert _plays(mock) == ["play:sp1", "play:al"]
    assert _qstash_health(client)["play_last"]["check"] == "nothing"


def test_a_silent_player_is_given_up_on_after_a_few_empty_polls(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    _play_with_player_states(mock, [{}])
    call(client, "play", query="new song")
    polls = len(mock.hits("GET", "/v1/me/player")) - len(mock.hits("GET", "/v1/me/player/devices"))
    assert polls <= sp_mod.EMPTY_POLLS + 1  # not all of VERIFY_POLLS (one more is the device lookup's own state read, if any)
    assert _plays(mock) == ["play:sp1", "play:al"]


def test_right_song_is_left_alone(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    _play_with_player_states(mock, [_now("spotify:track:new", "spotify:playlist:sp1")])
    call(client, "play", query="new song")
    assert _plays(mock) == ["play:sp1"]


def test_same_song_under_another_id_is_the_right_one(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())  # market relinking: the player reports the other id and says where it came from
    relinked = _now("spotify:track:other", "spotify:playlist:sp1")
    relinked["item"]["linked_from"] = {"uri": "spotify:track:new"}
    _play_with_player_states(mock, [relinked])
    call(client, "play", query="new song")
    assert _plays(mock) == ["play:sp1"]


def test_player_still_on_the_previous_song_is_not_a_failure(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())  # slow to switch: still the previous context. Wait, do not replay
    _play_with_player_states(mock, [_now("spotify:track:before", "spotify:album:zz")])
    call(client, "play", query="new song")
    assert _plays(mock) == ["play:sp1"]
    assert _qstash_health(client)["play_last"]["check"] == "lag"


def test_a_newer_request_is_never_overridden_by_the_check(client, sp_env, mock):
    import asyncio
    from ctx import make_ctx
    asyncio.run(put_tokens())
    _play_with_player_states(mock, [_now("spotify:track:old", "spotify:playlist:sp1")])
    ctx = make_ctx()
    asyncio.run(ctx.store.set(sp_mod.PLAY_KEY, {"current": "new2", "old": []}))  # song B was asked for since
    sp = sp_mod.Spotify(ctx)
    check = lambda: asyncio.run(sp_mod.check_started(sp, "spotify:playlist:sp1", "spotify:track:new", "sp1"))
    assert check() == "newer"
    asyncio.run(ctx.store.set(sp_mod.PLAY_KEY, {"current": "sp1", "old": []}))
    assert check() == "wrong"


def test_song_falls_back_to_its_album(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("GET", "/v1/me/player/devices", {"devices": [DEVICES["devices"][0]]})
    mock.add("GET", "/v1/search", {"tracks": {"items": [{
        "type": "track", "name": "Song", "uri": "spotify:track:t1", "artists": [{"name": "A"}],
        "album": {"uri": "spotify:album:al", "images": []}}]}})
    mock.add("GET", "/v1/me/playlists", {"error": {"message": "nope"}}, 403)
    mock.add("PUT", "/v1/me/player/play", None)
    assert call(client, "play", query="song")["result"]["playing"] == "Song"
    assert _played(mock) == ["spotify:album:al"]


def test_no_device_clear_error(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("GET", "/v1/me/player/devices", {"devices": []})
    r = call(client, "pause")
    assert "Open Spotify on" in r["error"]


def test_premium_and_no_active_device_errors(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("GET", "/v1/me/player/devices", {"devices": [DEVICES["devices"][0]]})
    mock.add("PUT", "/v1/me/player/pause", {"error": {"status": 403, "message": "Player command failed: Premium required", "reason": "PREMIUM_REQUIRED"}}, 403)
    assert "Premium" in call(client, "pause")["error"]


def test_401_triggers_refresh_and_retry(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    state = {"n": 0}

    def whats(req):
        state["n"] += 1
        if req.headers["authorization"] == "Bearer AT":
            return httpx.Response(401, json={"error": {"message": "expired"}})
        return httpx.Response(200, json={"is_playing": True, "device": {"name": "Tab"}, "item": {
            "type": "track", "name": "Song", "uri": "spotify:track:1", "artists": [{"name": "A"}, {"name": "B"}],
            "album": {"name": "Alb", "images": []}}})

    mock.add("GET", "/v1/me/player", whats)
    mock.add("POST", "accounts.spotify.com/api/token", {"access_token": "FRESH", "expires_in": 3600})
    j = call(client, "whats_playing")
    assert j["result"]["title"] == "Song" and j["result"]["artists"] == "A, B" and j["ui"]["type"] == "now_playing"
    assert state["n"] == 2


def test_like_current_uses_library_endpoint(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("GET", "/v1/me/player", {"is_playing": True, "item": {"type": "track", "name": "S", "uri": "spotify:track:abc", "artists": [{"name": "X"}]}})
    mock.add("PUT", "/v1/me/library", None)
    mock.add("DELETE", "/v1/me/library", None)
    assert call(client, "like_current_song")["result"]["liked"] == "S"
    assert "uris=spotify%3Atrack%3Aabc" in mock.hits("PUT", "/v1/me/library")[0][1]
    assert call(client, "unlike_current_song")["result"]["removed_from_liked"] == "S"
    assert mock.hits("DELETE", "/v1/me/library")


def test_play_my_playlist_fuzzy_and_shuffle(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("GET", "/v1/me/playlists", {"items": [
        {"name": n["name"], "id": n["id"], "uri": f"spotify:playlist:{n['id']}", "owner": {"id": "me", "display_name": "Me"}} for n in PLAYLISTS], "next": None})
    mock.add("GET", "/v1/me/player/devices", {"devices": [DEVICES["devices"][0]]})
    mock.add("PUT", "/v1/me/player/shuffle", None)
    mock.add("PUT", "/v1/me/player/play", None)
    j = call(client, "play_my_playlist", name="my gym playlist", shuffle=True)
    assert j["result"]["playing"] == "Gym Beast Mode"
    assert "state=true" in mock.hits("PUT", "/me/player/shuffle")[0][1]
    assert json.loads(mock.hits("PUT", "/me/player/play")[0][2]) == {"context_uri": "spotify:playlist:p1"}
    err = call(client, "play_my_playlist", name="death metal")
    assert "couldn't find a playlist" in err["error"]


def test_add_current_to_playlist_uses_items_endpoint(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("GET", "/v1/me/player", {"item": {"type": "track", "name": "S", "uri": "spotify:track:abc", "artists": [{"name": "X"}]}})
    mock.add("GET", "/v1/me/playlists", {"items": [
        {"name": "Chill Evenings", "id": "p2", "uri": "u", "owner": {"id": "me"}},
        {"name": "Chill Not Mine", "id": "p9", "uri": "u", "owner": {"id": "other"}}], "next": None})
    mock.add("GET", "/v1/me", {"id": "me"})
    mock.add("POST", "/v1/playlists/p2/items", {"snapshot_id": "s"})
    j = call(client, "add_current_to_playlist", name="chill evening")
    assert j["result"]["to"] == "Chill Evenings"
    assert json.loads(mock.hits("POST", "/playlists/p2/items")[0][2]) == {"uris": ["spotify:track:abc"]}


def _tr(i, name, artist):
    return {"type": "track", "name": name, "uri": f"spotify:track:{i}", "artists": [{"name": artist}],
            "album": {"images": []}}


def setup_reco(mock, monkeypatch):
    prompts = []

    async def fake_json(prompt, system=None):
        prompts.append(prompt)
        return {"suggestions": [
            {"title": "Fresh One", "artist": "Somebody Else"},  # same title, other artist -> rejected
            {"title": "Fresh One", "artist": "Atif Aslam"},
            {"title": "Fresh Two", "artist": "Neha Kakkar"},
            {"title": "Ghost Track", "artist": "Nobody"}]}      # not found on Spotify

    monkeypatch.setattr(gemini, "generate_json", fake_json)

    def search(req):
        q = parse_qs(urlparse(str(req.url)).query)["q"][0]
        table = {"Fresh One": _tr("n1", "Fresh One", "Atif Aslam"),
                 "Fresh Two": _tr("n2", "Fresh Two", "Neha Kakkar")}
        for k, v in table.items():
            if k in q:
                return {"tracks": {"items": [v]}}
        return {"tracks": {"items": []}}

    mock.add("GET", "/v1/search", search)
    return prompts


def test_recommend_ignores_listening_history(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    prompts = setup_reco(mock, monkeypatch)
    j = call(client, "recommend", request="upbeat songs", count=5)
    assert j["result"]["suggestions"] == ["Fresh One by Atif Aslam", "Fresh Two by Neha Kakkar"]
    assert j["result"]["web_search"] is False and "queue_songs" in j["result"]["note"]
    assert "upbeat songs" in prompts[0] and "<web>" not in prompts[0]
    for path in ("/me/top/", "/me/player/recently-played", "/me/tracks"):
        assert not mock.hits("GET", path)


def test_recommend_does_not_repeat_itself(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    prompts = setup_reco(mock, monkeypatch)
    first = call(client, "recommend", request="upbeat", count=1)["result"]["suggestions"]
    second = call(client, "recommend", request="upbeat", count=1)["result"]["suggestions"]
    assert first != second
    assert "Suggested recently" not in prompts[0] and first[0].split(" by ")[0] in prompts[1]
    # everything has been suggested now: repeat rather than fail
    assert len(call(client, "recommend", request="upbeat", count=5)["result"]["suggestions"]) == 2


def test_old_suggestions_come_back_rarely(monkeypatch):
    import random
    random.seed(1)
    found = [_tr(i, f"S{i}", "A") for i in range(30)]
    old = [t["uri"] for t in found[:10]]  # suggested long ago
    newer = [f"spotify:track:x{i}" for i in range(sp_mod.REPEAT_GAP)]
    runs = [sp_mod.choose(found, old + newer, 5) for _ in range(500)]
    share = sum(t["uri"] in old for r in runs for t in r) / (500 * 5)
    assert 0.05 < share < 0.15 and all(len(r) == 5 for r in runs)
    # suggested just now: not by chance, only when there is nothing else
    assert all(t["uri"] not in old for _ in range(50) for t in sp_mod.choose(found, old, 5))
    assert len(sp_mod.choose(found[:3], old, 5)) == 3


def test_recommend_uses_web_search(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    monkeypatch.setenv("TAVILY_API_KEY", "tvly-t")
    prompts = setup_reco(mock, monkeypatch)
    mock.add("POST", "api.tavily.com/search", {"results": [
        {"title": "Chart", "url": "https://x.example/a", "content": "Web Pick by Someone"}]})
    assert call(client, "recommend", request="new punjabi")["result"]["web_search"] is True
    assert "Web Pick by Someone" in prompts[0]
    body = json.loads(mock.hits("POST", "tavily.com")[0][2])
    assert body["query"].startswith("new punjabi songs 20") and body["time_range"] == "month"


def test_recommend_survives_failed_web_search(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    monkeypatch.setenv("TAVILY_API_KEY", "tvly-t")
    setup_reco(mock, monkeypatch)
    mock.add("POST", "api.tavily.com/search", {}, 432)
    j = call(client, "recommend", request="calm")["result"]
    assert j["suggestions"] and j["web_search"] is False


def test_recommend_queue_play_and_create_playlist(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    setup_reco(mock, monkeypatch)
    mock.add("GET", "/v1/me/player/devices", {"devices": [DEVICES["devices"][0]]})
    mock.add("POST", "/v1/me/player/queue", None)
    mock.add("PUT", "/v1/me/player/play", None)
    mock.add("POST", "/v1/me/playlists", {"id": "newpl"})
    mock.add("POST", "/v1/playlists/newpl/items", {"snapshot_id": "x"})

    assert call(client, "recommend", request="r", action="queue")["result"]["queued"] == 2
    assert len(mock.hits("POST", "/me/player/queue")) == 2
    assert call(client, "recommend", request="r", action="play")["result"]["playing"].startswith("Fresh One")
    assert json.loads(mock.hits("PUT", "/me/player/play")[0][2]) == {"uris": ["spotify:track:n1", "spotify:track:n2"]}
    j = call(client, "recommend", request="gym vibes", action="create_playlist", playlist_name="Sweat")
    assert j["result"]["created_playlist"] == "Sweat"
    assert json.loads(mock.hits("POST", "/v1/me/playlists")[0][2])["public"] is False
    assert json.loads(mock.hits("POST", "/playlists/newpl/items")[0][2])["uris"] == ["spotify:track:n1", "spotify:track:n2"]


def test_recommend_based_on_playlist_reads_items(client, sp_env, mock, monkeypatch):
    import asyncio
    asyncio.run(put_tokens())
    prompts = setup_reco(mock, monkeypatch)
    mock.add("GET", "/v1/me/playlists", {"items": [{"name": "Gym Beast Mode", "id": "p1", "uri": "u", "owner": {"id": "me"}}], "next": None})
    # new Feb-2026 shape uses `item`; older shape `track` must also work
    mock.add("GET", "/v1/playlists/p1/items", {"items": [{"item": _tr("s1", "Seed Song", "Seed Artist")}, {"track": _tr("s2", "Old Shape", "Other")}]})
    call(client, "recommend", request="more like this", based_on_playlist="gym")
    assert "Seed Song" in prompts[0] and "Old Shape" in prompts[0]


def test_missing_player_is_marked_for_the_tablet(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("GET", "/v1/me/player/devices", {"devices": []})
    out = call(client, "resume")
    assert out["code"] == "spotify_no_device" and "Spotify" in out["error"]


def test_player_that_is_listed_but_gone_is_marked_too(client, sp_env, mock):
    import asyncio
    asyncio.run(put_tokens())
    mock.add("GET", "/v1/me/player/devices", {"devices": [{"id": "tab", "name": "Tab", "is_active": False}]})
    mock.add("PUT", "/v1/me/player", {"error": {"message": "Device not found"}}, status=404)
    assert call(client, "resume")["code"] == "spotify_no_device"
