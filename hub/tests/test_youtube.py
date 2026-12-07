import json

import httpx
import pytest

import util
from conftest import HEADERS
from plugins.youtube import extract_id, _duration

KEY = "YT-SECRET-KEY-123"


@pytest.fixture(autouse=True)
def yt_env(monkeypatch):
    monkeypatch.setenv("YOUTUBE_API_KEY", KEY)


def vid(i, embeddable=True, privacy="public", age=False, title=None):
    return {"id": i, "snippet": {"title": title or f"Title {i}", "channelTitle": "Chan",
                                 "thumbnails": {"high": {"url": f"https://i.ytimg.com/vi/{i}/hq.jpg"}}},
            "status": {"embeddable": embeddable, "privacyStatus": privacy, "uploadStatus": "processed"},
            "contentDetails": {"duration": "PT1H2M3S", **({"contentRating": {"ytRating": "ytAgeRestricted"}} if age else {})}}


class YT:
    def __init__(self, search_ids=("aaaaaaaaaa1", "bbbbbbbbbb2"), videos=None, search_status=200):
        self.calls, self.search_ids, self.search_status = [], search_ids, search_status
        self.videos = videos or {i: vid(i) for i in search_ids}

    def __call__(self, req):
        self.calls.append((req.url.path, dict(req.url.params), req.headers.get("x-goog-api-key")))
        if req.url.path.endswith("/search"):
            if self.search_status != 200:
                return httpx.Response(self.search_status, json={"error": {"errors": [{"reason": "quotaExceeded"}], "message": "quota"}})
            return httpx.Response(200, json={"items": [{"id": {"videoId": i}} for i in self.search_ids]})
        ids = req.url.params["id"].split(",")
        return httpx.Response(200, json={"items": [self.videos[i] for i in ids if i in self.videos]})

    def n(self, what):
        return len([c for c in self.calls if c[0].endswith(what)])


def play(client, q):
    return client.post("/api/tools/youtube_play", headers=HEADERS, json={"args": {"query": q}}).json()


def test_extract_id():
    i = "dQw4w9WgXcQ"
    for t in (i, f"https://www.youtube.com/watch?v={i}&t=5s", f"https://youtu.be/{i}?si=x", f"https://m.youtube.com/shorts/{i}",
              f"youtube.com/embed/{i}", f"https://music.youtube.com/watch?v={i}", f"https://www.youtube.com/live/{i}"):
        assert extract_id(t) == i, t
    for t in ("Interstellar", "lofi hip hop", "radiohead", "https://evil.com/watch?v=" + i, "https://youtube.com/watch?v=short", ""):
        assert extract_id(t) is None, t
    assert _duration("PT1H2M3S") == "1:02:03" and _duration("PT45S") == "0:45" and _duration("PT3M5S") == "3:05"


def test_plugin_off_without_key(client, monkeypatch):
    monkeypatch.delenv("YOUTUBE_API_KEY")
    assert "youtube" not in client.get("/api/health", headers=HEADERS).json()["plugins"]
    assert "disabled" in play(client, "x")["error"] and "YOUTUBE_API_KEY" in play(client, "x")["error"]


def test_search_picks_first_embeddable_and_caches(client):
    srv = YT(videos={"aaaaaaaaaa1": vid("aaaaaaaaaa1", embeddable=False), "bbbbbbbbbb2": vid("bbbbbbbbbb2", title="Good one")})
    util.set_transport(httpx.MockTransport(srv))
    j = play(client, "cute cats")
    assert j["ui"] == {"type": "video", "video_id": "bbbbbbbbbb2", "title": "Good one", "subtitle": "Chan",
                       "image": "https://i.ytimg.com/vi/bbbbbbbbbb2/hq.jpg"}
    assert j["result"]["duration"] == "1:02:03"
    s = [c for c in srv.calls if c[0].endswith("/search")][0]
    assert s[1]["videoEmbeddable"] == "true" and s[1]["videoSyndicated"] == "true" and s[1]["type"] == "video"
    assert all(c[2] == KEY and KEY not in json.dumps(c[1]) for c in srv.calls)  # key only in the header, never in the URL
    n = len(srv.calls)
    assert play(client, "  Cute   CATS ")["ui"]["video_id"] == "bbbbbbbbbb2"
    assert len(srv.calls) == n  # whole answer served from the cache


def test_pasted_link_costs_no_search(client):
    srv = YT(videos={"dQw4w9WgXcQ": vid("dQw4w9WgXcQ")})
    util.set_transport(httpx.MockTransport(srv))
    assert play(client, "https://youtu.be/dQw4w9WgXcQ")["ui"]["video_id"] == "dQw4w9WgXcQ"
    assert srv.n("/search") == 0 and srv.n("/videos") == 1


def test_unplayable_pasted_link_and_all_unplayable_results(client):
    srv = YT(videos={"dQw4w9WgXcQ": vid("dQw4w9WgXcQ", age=True)})
    util.set_transport(httpx.MockTransport(srv))
    assert "cannot be played" in play(client, "https://youtu.be/dQw4w9WgXcQ")["error"]
    srv2 = YT(videos={i: vid(i, privacy="private") for i in ("aaaaaaaaaa1", "bbbbbbbbbb2")})
    util.set_transport(httpx.MockTransport(srv2))
    assert "none of the results" in play(client, "something")["error"]


def test_daily_limit_and_quota_error_stop_searching(client, monkeypatch):
    monkeypatch.setenv("YOUTUBE_SEARCH_DAILY", "2")
    srv = YT()
    util.set_transport(httpx.MockTransport(srv))
    play(client, "q one"), play(client, "q two")
    assert "limit" in play(client, "q three")["error"] and srv.n("/search") == 2
    monkeypatch.setenv("YOUTUBE_SEARCH_DAILY", "90")
    srv2 = YT(search_status=403)
    util.set_transport(httpx.MockTransport(srv2))
    assert "quota" in play(client, "fresh query")["error"]
    n = len(srv2.calls)
    assert "quota" in play(client, "another fresh")["error"] and len(srv2.calls) == n  # blocked until the Pacific reset


def test_no_results_and_secret_not_leaked(client):
    util.set_transport(httpx.MockTransport(YT(search_ids=())))
    j = play(client, "zzz nothing")
    assert "no playable video" in j["error"] and KEY not in json.dumps(j)
