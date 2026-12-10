import wave
import io

from plugins import recognize

from conftest import HEADERS

AUDIO = b"\x01\x02" * recognize.RATE * 5  # 5 s

ANSWER = {"matches": [{"id": "1"}], "track": {
    "title": "Bohemian Rhapsody", "subtitle": "Queen",
    "images": {"coverart": "https://img/small.jpg", "coverarthq": "https://img/big.jpg"},
    "sections": [{"type": "SONG", "metadata": [{"title": "Album", "text": "A Night At the Opera"}]}]}}


def fake(monkeypatch, answer):
    sent = []

    async def shazam(wav):
        sent.append(wav)
        if isinstance(answer, Exception):
            raise answer
        return answer

    monkeypatch.setattr(recognize, "shazam", shazam)
    return sent


def post(client, body=AUDIO, headers=HEADERS):
    return client.post("/api/recognize", headers=headers, content=body)


def test_names_the_song_from_raw_audio(client, monkeypatch):
    sent = fake(monkeypatch, ANSWER)
    j = post(client).json()
    assert j["result"] == {"found": True, "title": "Bohemian Rhapsody", "artist": "Queen", "album": "A Night At the Opera"}
    assert j["ui"] == {"type": "song", "title": "Bohemian Rhapsody", "subtitle": "Queen", "image": "https://img/big.jpg"}
    with wave.open(io.BytesIO(sent[0])) as w:
        assert (w.getframerate(), w.getnchannels(), w.getsampwidth()) == (16_000, 1, 2)
        assert w.readframes(w.getnframes()) == AUDIO
    assert client.get("/api/health", headers=HEADERS).json()["recognize"]["why"] == "match"


def test_no_match_is_not_an_error(client, monkeypatch):
    fake(monkeypatch, {"matches": []})
    assert post(client).json() == {"result": {"found": False}}


def test_failure_is_reported_and_noted(client, monkeypatch):
    fake(monkeypatch, RuntimeError("refused"))
    assert "error" in post(client).json()
    last = client.get("/api/health", headers=HEADERS).json()["recognize"]
    assert last["ok"] is False and "refused" in last["why"]


def test_rate_limit_says_so(client, monkeypatch):
    from shazamio.exceptions import RateLimited

    fake(monkeypatch, RateLimited("slow down"))
    assert "too many" in post(client).json()["error"]


def test_needs_the_key_and_a_sensible_length(client, monkeypatch):
    sent = fake(monkeypatch, ANSWER)
    assert post(client, headers={}).status_code == 401
    assert post(client, b"\0" * 1000).status_code == 400
    assert post(client, b"\0" * (recognize.MAX_BYTES + 2)).status_code == 400
    assert not sent
