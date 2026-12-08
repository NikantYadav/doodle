"""Unasked LifeOS reminders and "today" through GET /api/events."""
import json
from datetime import date, datetime

import httpx
import pytest

import config
import util
from conftest import HEADERS
from lifeos_fixture import state
from plugins.lifeos import client as lc, nudges
from test_lifeos import Server

TUE = date(2026, 12, 8)  # plan week index 12, letter A
GUEST = {**HEADERS, "X-Frizz-Guest": "1"}
BLOCKS_ONLY = {"morning": "off", "checkins": "off"}
SECRETS = ("kegel", "condom", "sexual", "personname", "approach", "privatenote", "sensitivemilestone", "push day")


class Clock:
    def __init__(self, monkeypatch):
        self.mp = monkeypatch
        self.at(10, 15)

    def at(self, h, m, day=TUE):
        self.now = datetime(day.year, day.month, day.day, h, m, tzinfo=config.tz())
        self.mp.setattr(config, "now", lambda: self.now)


@pytest.fixture(autouse=True)
def lifeos_env(monkeypatch):
    monkeypatch.setenv("LIFEOS_URL", "https://lifeos.example")
    monkeypatch.setenv("LIFEOS_EMAIL", "me@example.com")
    monkeypatch.setenv("LIFEOS_PASSWORD", "pw-secret")
    lc._state_cache.update(at=0.0, state=None)


@pytest.fixture
def clock(monkeypatch):
    return Clock(monkeypatch)


def serve(srv=None):
    srv = srv or Server()
    util.set_transport(httpx.MockTransport(srv))
    return srv


def forget_read():
    """Drop the client's few-seconds memory of /api/state, so a second read would be visible."""
    lc._state_cache.update(at=0.0, state=None)


def ask(client, headers=HEADERS, since=0, **params):
    return client.get("/api/events", headers=headers, params={"since": since, "nudges": "1", "today": "1", **params}).json()


def poll(client, since=0, **params):
    return [e for e in ask(client, since=since, **params)["events"] if e["type"] == "lifeos"]


def texts(events):
    return [e["text"] for e in events]


def cfg(**changes):
    return {**nudges.settings({}), **changes}


def planned(**changes):
    return nudges.plan(state(), TUE, cfg(**changes))


def with_swim():
    st = state()
    st["schedule"]["2"][1].insert(5, ["18:00", "Swim", "", 1, "swim", None])
    st["schedule"]["2"][1].insert(6, ["19:00", "Dinner", "", 1, None, None])  # filler, even when flagged key
    return st


def ms(h, m):
    return int(datetime(2026, 12, 8, h, m, tzinfo=config.tz()).timestamp() * 1000)


# ----------------------------------------------------------------------------- delivery
def test_block_start_is_announced_for_ten_minutes_with_a_stable_id(client, clock):
    serve()
    clock.at(9, 29)
    assert "Now: Deep work." not in texts(poll(client, **BLOCKS_ONLY))
    clock.at(9, 31)
    first = poll(client, **BLOCKS_ONLY)
    assert texts(first) == ["Now: Deep work."] and first[0]["at"] == ms(9, 30)
    clock.at(9, 39)
    # a later `since` does not hide it: the tablet drops repeats by id, so a failed poll loses nothing
    assert poll(client, since=first[0]["at"] + 60_000, **BLOCKS_ONLY) == first
    clock.at(9, 40)
    assert poll(client, **BLOCKS_ONLY) == []


def test_guest_mode_gets_nothing_and_lifeos_is_not_even_asked(client, clock):
    srv = serve()
    clock.at(9, 31)
    body = ask(client, headers=GUEST)
    assert body["events"] == [] and "lifeos" not in body and srv.sent == []


def test_an_app_that_does_not_ask_gets_nothing(client, clock):
    srv = serve()
    clock.at(9, 31)
    body = client.get("/api/events?since=0", headers=HEADERS).json()  # an older APK
    assert body["events"] == [] and "lifeos" not in body
    off = ask(client, nudges="0", today="0")
    assert off["events"] == [] and "lifeos" not in off and srv.sent == []


def test_today_without_reminders(client, clock):
    serve()
    clock.at(9, 31)
    body = ask(client, nudges="0")
    day = body["lifeos"]
    assert body["events"] == [] and day["status"] == "ok" and day["date"] == "2026-12-08"
    assert [ms(9, 30), "Deep work"] in day["blocks"]
    assert day["left"] == ["Protein", "Water plants", "Call mum"] and day["tasks"] == 2


def test_reminders_without_today(client, clock):
    serve()
    clock.at(9, 31)
    body = ask(client, today="0")
    assert body["events"] and body["lifeos"] == {"status": "ok"}


def test_not_configured_says_so(client, clock, monkeypatch):
    monkeypatch.delenv("LIFEOS_PASSWORD")
    assert ask(client)["lifeos"] == {"status": "off"}


def test_polls_do_not_read_lifeos_every_time(client, clock):
    srv = serve()
    for _ in range(5):
        forget_read()
        poll(client)
    assert srv.n_state == 1


def test_lifeos_failure_still_delivers_reminders(client, clock):
    serve(Server(state_status=lambda n: 500))
    clock.at(9, 31)
    client.post("/api/tools/add_reminder", headers=HEADERS, json={"args": {"text": "tea", "in_minutes": 1}})
    clock.at(9, 33)
    body = ask(client)
    assert [e["text"] for e in body["events"]] == ["tea"] and body["lifeos"] == {"status": "error"}


# ----------------------------------------------------------------------------- the tablet's settings
def test_settings_from_the_tablet():
    got = nudges.settings({"blocks": "key", "headsup": "0", "morning": "off", "checkins": "21:00,13:00", "quiet": "off"})
    assert got == {"blocks": "key", "headsup": False, "morning": None, "checkins": [780, 1260], "quiet": None}


def test_unreadable_settings_fall_back_to_the_defaults(client, clock):
    serve()
    junk = {"blocks": "loud", "headsup": "x", "morning": "99:99", "checkins": "a,,b", "quiet": "late"}
    assert nudges.settings(junk) == nudges.settings({})
    assert client.get("/api/events", headers=HEADERS, params={"since": 0, "nudges": "1", **junk}).status_code == 200


def test_a_changed_setting_applies_on_the_next_poll(client, clock):
    srv = serve()
    clock.at(9, 31)
    assert "Now: Deep work." in texts(poll(client, **BLOCKS_ONLY))
    forget_read()
    assert poll(client, blocks="off", **BLOCKS_ONLY) == [] and srv.n_state == 2


def test_check_in_is_written_when_it_is_due_not_from_an_old_read(client, clock):
    srv = serve()
    clock.at(13, 58)
    poll(client)
    srv.st["days"]["2026-12-08"]["c"]["protein"] = True  # ticked in LifeOS just now
    forget_read()
    clock.at(14, 0)
    check = next(e for e in poll(client) if e["id"].startswith("lifeos:checkin:"))
    assert "Protein" not in check["text"] and "Water plants" in check["text"]
    forget_read()
    poll(client)
    assert srv.n_state == 2


# ----------------------------------------------------------------------------- what is said
def test_morning_brief_lists_what_is_open(client, clock):
    serve()
    clock.at(8, 40)
    [text] = texts(poll(client))
    assert text.startswith("Good morning.")
    assert "Today: Protein." in text            # gym is already ticked today
    assert "Habits due: Water plants, Call mum." in text
    assert "2 tasks waiting, 1 overdue: Renew passport, Book dentist." in text
    assert "Dentist is" not in text             # two days away: not yet


def test_morning_brief_has_tomorrows_dates():
    text = nudges.morning_text(state(), date(2026, 12, 9))
    assert "Dentist is tomorrow." in text and "Mum's birthday is tomorrow." in text


def test_nothing_private_in_any_text_or_in_today():
    st = state()
    st["schedule"]["2"][1].insert(1, ["08:45", "Kegels", "", 1, "kegels", None])
    st["habits"].append({"id": "h9", "title": "Kegel set", "cadence": {"kind": "everyNDays", "n": 1}})
    said = " ".join(e["text"] for e in nudges.plan(st, TUE, cfg()))
    shown = json.dumps(nudges.today_view(st, TUE))
    for secret in SECRETS:
        assert secret not in said.lower() and secret not in shown.lower()


def test_done_and_skipped_activities_are_not_nagged_about():
    st = state()
    assert "Protein" in nudges.checkin_text(st, TUE, last=False)
    st["skips"] = [{"id": "k", "date": TUE.isoformat(), "checkKey": "protein", "reason": "sick"}]
    assert "Protein" not in nudges.checkin_text(st, TUE, last=False)
    st.update(tasks=[], habits=[])
    assert nudges.checkin_text(st, TUE, last=False) is None


def test_after_midnight_rows_belong_to_the_next_day_and_quiet_hours_hold():
    at = {e["at"]: e["text"] for e in planned(quiet=None)}
    assert at[datetime(2026, 12, 9, 0, 30)] == "Now: Late reading."
    quiet = {e["at"] for e in planned()}  # default 00:45-08:15
    assert datetime(2026, 12, 8, 6, 30) not in quiet and datetime(2026, 12, 8, 9, 30) in quiet


def test_a_brief_set_inside_quiet_hours_is_still_said():
    at = {e["at"] for e in planned(morning=7 * 60 + 30, checkins=[8 * 60])}  # quiet is 00:45-08:15
    assert datetime(2026, 12, 8, 7, 30) in at and datetime(2026, 12, 8, 8, 0) in at
    assert datetime(2026, 12, 8, 6, 30) not in at


def test_week_letter_picks_the_row():
    blocks = [e["text"] for e in planned(quiet=None) if e["at"] == datetime(2026, 12, 8, 7, 0)]
    assert blocks == ["Now: Gym."]  # "Run" is the B week


def test_key_blocks_only_and_travel_heads_up():
    out = nudges.plan(with_swim(), TUE, cfg(blocks="key", morning=None, checkins=[]))
    got = {(e["at"], e["text"]) for e in out}
    assert (datetime(2026, 12, 8, 17, 45), "Get ready: Swim at 18:00.") in got
    assert (datetime(2026, 12, 8, 18, 0), "Now: Swim.") in got
    assert not any("Deep work" in t or "Dinner" in t for _, t in got)


def test_heads_up_can_be_turned_off_or_stand_alone():
    def kinds(**changes):
        return {e["id"].split(":")[1] for e in nudges.plan(with_swim(), TUE, cfg(morning=None, checkins=[], **changes))}

    assert kinds(headsup=False) == {"block"}
    assert kinds(blocks="off") == {"soon"}


def test_ids_are_unique():
    ids = [e["id"] for e in planned(quiet=None)]
    assert len(ids) == len(set(ids))
