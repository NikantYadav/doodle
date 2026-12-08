import json
from datetime import date, datetime

import httpx
import pytest

import config
import util
from conftest import HEADERS
from lifeos_fixture import state
from plugins.lifeos import client as lc, logic

BASE = "https://lifeos.example"
NOW = datetime(2026, 12, 8, 10, 15)  # Tuesday, plan week index 12, letter A


@pytest.fixture(autouse=True)
def lifeos_env(monkeypatch):
    monkeypatch.setenv("LIFEOS_URL", BASE)
    monkeypatch.setenv("LIFEOS_EMAIL", "me@example.com")
    monkeypatch.setenv("LIFEOS_PASSWORD", "pw-secret")
    monkeypatch.setattr(config, "now", lambda: NOW.replace(tzinfo=config.tz()))
    lc._state_cache.update(at=0.0, state=None)


class Server:
    def __init__(self, st=None, login=None, state_status=None):
        self.sent, self.st = [], st or state()
        self.login_resp = login or (lambda r: httpx.Response(303, headers={"location": "/", "set-cookie": "lifeos_auth=TOK1; Path=/; HttpOnly"}))
        self.state_status = state_status  # callable(n) -> status
        self.n_state = 0

    def __call__(self, req: httpx.Request):
        self.sent.append((req.method, req.url.path))
        if req.url.path == "/api/login":
            return self.login_resp(req)
        if req.url.path == "/api/state":
            self.n_state += 1
            if req.headers.get("cookie") != "lifeos_auth=TOK1":
                return httpx.Response(401, json={"error": "unauthorized"})
            if self.state_status and self.state_status(self.n_state) != 200:
                return httpx.Response(self.state_status(self.n_state), json={})
            return httpx.Response(200, json=self.st)
        return httpx.Response(404)


def call(client, section=None, headers=HEADERS):
    args = {"section": section} if section else {}
    return client.post("/api/tools/lifeos_read", headers=headers, json={"args": args}).json()


# ----------------------------------------------------------------------------- ports of dates.ts / habits / tasks
def test_week_index_letter_and_dates():
    assert logic.current_week_index(date(2026, 12, 8), "2026-09-15") == 12
    assert logic.current_week_index(date(2026, 12, 6), "2026-09-15") == 11  # Sunday still belongs to the previous Monday week
    assert logic.current_week_index(date(2026, 12, 7), "2026-09-15") == 12
    assert logic.current_week_index(date(2026, 9, 1), "2026-09-15") == 0       # clamped
    assert logic.current_week_index(date(2030, 1, 1), "2026-09-15") == 23      # clamped to TOTAL_WEEKS - 1
    assert [logic.week_letter(i) for i in (0, 1, 12, 13)] == ["A", "B", "A", "B"]
    assert logic.week_dates(12, "2026-09-15")[0] == "2026-12-07" and logic.week_dates(12, "2026-09-15")[6] == "2026-12-13"
    assert logic.js_dow(date(2026, 12, 6)) == 0 and logic.js_dow(date(2026, 12, 8)) == 2


def test_schedule_block_lookup_wraps_midnight():
    rows = [["20:00", "Out"], ["02:00", "Home"]]
    assert logic.current_sched_index(rows, datetime(2026, 1, 1, 21, 0)) == 0
    assert logic.current_sched_index(rows, datetime(2026, 1, 1, 1, 0)) == 0   # past midnight, still Out
    assert logic.current_sched_index(rows, datetime(2026, 1, 1, 3, 0)) == 1
    assert logic.current_sched_index(rows, datetime(2026, 1, 1, 12, 0)) == 1   # same as the TS: the last row runs on
    assert logic.current_sched_index([["09:00", "x"]], datetime(2026, 1, 1, 8, 0)) == -1


def test_habit_due_rules():
    t = date(2026, 12, 8)
    H = lambda cad, last: {"cadence": cad, "lastDone": last}  # noqa: E731
    assert logic.habit_due(H({"kind": "everyNDays", "n": 3}, "2026-12-05"), t)
    assert not logic.habit_due(H({"kind": "everyNDays", "n": 3}, "2026-12-06"), t)
    assert logic.habit_due(H({"kind": "everyNWeeks", "n": 2}, "2026-11-24"), t)
    assert not logic.habit_due(H({"kind": "everyNWeeks", "n": 2}, "2026-12-01"), t)
    assert logic.habit_due(H({"kind": "weeklyOnDays", "days": [2]}, "2026-12-01"), t)
    assert not logic.habit_due(H({"kind": "weeklyOnDays", "days": [2]}, "2026-12-08"), t)  # already done today
    assert logic.habit_due({"cadence": {"kind": "everyNDays", "n": 9}}, t)  # never done


def test_birthday_feb29_and_year_rollover():
    assert logic.days_to_birthday({"birthday": "12-10"}, date(2026, 12, 8)) == 2
    assert logic.days_to_birthday({"birthday": "12-08"}, date(2026, 12, 8)) == 0
    assert logic.days_to_birthday({"birthday": "01-01"}, date(2026, 12, 8)) == 24
    assert logic.days_to_birthday({"birthday": "02-29"}, date(2026, 12, 8)) == (date(2027, 3, 1) - date(2026, 12, 8)).days


# ----------------------------------------------------------------------------- summaries
def test_today_summary(client):
    srv = Server()
    util.set_transport(httpx.MockTransport(srv))
    r = call(client, "today")["result"]
    assert r["date"] == "2026-12-08" and r["weekday"] == "Tuesday"
    assert r["week"] == {"number": 13, "of": 24, "letter": "A"}
    # 10:15 falls inside "Deep work" (09:30-13:00); the week-A Gym block (07:00-09:30) is over
    assert r["now"]["block"] == "Deep work" and r["next"]["block"] == "Lunch" and r["next"]["in_minutes"] == 165
    assert "Run" not in json.dumps(r)                    # B-week row excluded in an A week
    assert "Gym" not in r["activities_left"]             # ticked today
    assert "Protein" in r["activities_left"]             # due Tue (days [1,2,3]), not ticked
    assert "Stretch" not in r["activities_left"]         # due Saturday only
    assert "Kegels" not in json.dumps(r)                 # sensitive check dropped
    assert r["habits_due"] == ["Water plants", "Call mum"]
    assert r["overdue_tasks"] == 1 and r["tasks_waiting"] == ["Renew passport", "Book dentist"]
    assert r["milestones_due"] == ["Gym week 13"]        # week 12 reached, 2 already checked, 30 in the future, kegels hidden
    assert "SENSITIVE" not in json.dumps(r)
    assert srv.sent == [("POST", "/api/login"), ("GET", "/api/state")]


def test_week_b_uses_other_rows():
    st = state()
    st["startDate"] = "2026-09-08"  # shifts the plan: today becomes week 13 (letter B)
    out = logic.summarise("today", st, NOW)
    assert out["week"]["letter"] == "B" and out["now"]["block"] == "Deep work"
    assert "Run" in json.dumps(logic.rows_for_week(st["schedule"]["2"][1], "B"))


def test_other_sections(client):
    util.set_transport(httpx.MockTransport(Server()))
    wk = call(client, "week")["result"]
    assert wk["targets"] == {"gym": "2 of 3", "out": "1 of 1", "protein": "0 of 5"} and wk["from"] == "2026-12-07"
    assert wk["score_percent"] == round((2 / 3 + 1 + 0) / 3 * 100)
    t = call(client, "tasks")["result"]
    assert [x["title"] for x in t["tasks"]] == ["Renew passport", "Book dentist"] and t["parked"] == 1 and t["overdue"] == 1
    h = call(client, "habits")["result"]["habits"]
    assert [x["title"] for x in h if x["due"]] == ["Water plants", "Call mum"]
    g = call(client, "goals")["result"]["goals"]
    assert g == [{"title": "Run 10k", "area": "health", "status": "active", "steps": "1 of 2", "next_step": "Run 8k", "days_to_target": 20}]
    hl = call(client, "health")["result"]
    assert hl["today"]["sleep_hours"] == 7 and hl["average_last_7_days"]["sleep_hours"] == 6.0 and hl["recent_weights_kg"] == [80.5, 79.9]
    m = call(client, "money")["result"]
    assert m["month"] == "2026-12" and m["spent"] == "Rs 9,000" and m["income"] == "Rs 45,000" and m["near_or_over_budget"] == ["Food: Rs 9,000 of Rs 10,000"]
    f = call(client, "family")["result"]
    assert f["family_and_friends"][0]["name"] == "Mum" and f["family_and_friends"][0]["overdue_to_contact"] is True
    assert f["to_dos"] == [{"title": "Gift for Mum", "for": "Mum", "due": "2026-12-07", "overdue": True}]
    ap = call(client, "appointments")["result"]["appointments"]
    assert ap == [{"title": "Dentist", "date": "2026-12-10", "in_days": 2}]


def test_private_data_never_in_any_summary(client):
    util.set_transport(httpx.MockTransport(Server()))
    blob = ""
    for s in ("today", "week", "tasks", "habits", "goals", "health", "money", "family", "appointments"):
        blob += json.dumps(call(client, s))
    for secret in ("PERSONNAME", "PLACEXYZ", "APPROACHPLACE", "OPENERTEXT", "LESSONTEXT", "PRIVATENOTE", "PRIVATEHEALTHNOTE",
                   "Sexual", "condoms", "Kegels", "SENSITIVEMILESTONE", "bring card"):
        assert secret not in blob, secret


def test_bad_section_and_unreadable_state(client):
    util.set_transport(httpx.MockTransport(Server()))
    assert "unknown section" in call(client, "people")["error"]
    lc._state_cache.update(at=0.0, state=None)
    util.set_transport(httpx.MockTransport(Server(st={"days": 5, "schedule": "x"})))
    assert "error" in call(client, "today") or "result" in call(client, "today")


# ----------------------------------------------------------------------------- login, cookie, backoff
async def test_login_cached_and_relogin_once_on_401(monkeypatch):
    import store as store_mod
    srv = Server()
    util.set_transport(httpx.MockTransport(srv))
    st = store_mod.get_store()
    await lc.get_state(st)
    await lc.get_state(st, fresh=True)
    assert [m for m, p in srv.sent if p == "/api/login"] == ["POST"]       # cookie cached in the store
    assert await st.get(lc.COOKIE_KEY) == "TOK1"
    await st.set(lc.COOKIE_KEY, "STALE")                                     # server now answers 401 to the cached cookie
    await lc.get_state(st, fresh=True)
    assert [p for m, p in srv.sent].count("/api/login") == 2                 # exactly one re-login
    # a second 401 right after the re-login is final: no login loop
    srv2 = Server(login=lambda r: httpx.Response(303, headers={"location": "/", "set-cookie": "lifeos_auth=OTHER; Path=/"}))
    util.set_transport(httpx.MockTransport(srv2))
    await st.set(lc.COOKIE_KEY, "STALE")
    with pytest.raises(lc.LifeOSError, match="unauthorized"):
        await lc.get_state(st, fresh=True)
    assert [p for m, p in srv2.sent].count("/api/login") == 1


@pytest.mark.parametrize("loc,secs,word", [("/login?locked=1", 2 * 3600, "rate-limited"), ("/login?error=1", 12 * 3600, "rejected")])
async def test_login_failure_backs_off_for_hours(loc, secs, word):
    import store as store_mod
    srv = Server(login=lambda r: httpx.Response(303, headers={"location": loc}))
    util.set_transport(httpx.MockTransport(srv))
    st = store_mod.get_store()
    with pytest.raises(lc.LifeOSError, match=word):
        await lc.get_state(st)
    for _ in range(3):  # the hub must not touch the server again during the back-off
        with pytest.raises(lc.LifeOSError, match="will not try again"):
            await lc.get_state(st, fresh=True)
    assert [p for m, p in srv.sent] == ["/api/login"]
    b = await st.get(lc.BACKOFF_KEY)
    assert secs - 5 <= b["until"] - __import__("time").time() <= secs


async def test_login_redirect_to_vercel_sso_and_missing_cookie():
    import store as store_mod
    st = store_mod.get_store()
    util.set_transport(httpx.MockTransport(Server(login=lambda r: httpx.Response(307, headers={"location": "https://vercel.com/sso/x"}))))
    with pytest.raises(lc.LifeOSError, match="Deployment Protection"):
        await lc.get_state(st)
    await st.delete(lc.BACKOFF_KEY)
    util.set_transport(httpx.MockTransport(Server(login=lambda r: httpx.Response(303, headers={"location": "/"}))))
    with pytest.raises(lc.LifeOSError, match="did not return a session"):
        await lc.get_state(st)


def test_tool_error_never_contains_secrets(client):
    util.set_transport(httpx.MockTransport(Server(login=lambda r: httpx.Response(303, headers={"location": "/login?error=1"}))))
    out = json.dumps(call(client, "today"))
    assert "pw-secret" not in out and "me@example.com" not in out and "lifeos.example" not in out


def test_only_login_and_state_are_ever_sent(client):
    """Read-only guarantee: across every section, a re-login and a failure, only POST /api/login and GET /api/state go out."""
    srv = Server()
    util.set_transport(httpx.MockTransport(srv))
    for s in ("today", "week", "tasks", "habits", "goals", "health", "money", "family", "appointments"):
        lc._state_cache.update(at=0.0, state=None)
        call(client, s)
    assert {(m, p) for m, p in srv.sent} <= {("POST", "/api/login"), ("GET", "/api/state")}
    assert not [1 for m, p in srv.sent if m in ("PUT", "PATCH", "DELETE") or p.startswith("/api/chat")]


async def test_client_refuses_any_other_call():
    for m, p in [("PUT", "/api/state"), ("POST", "/api/chat"), ("POST", "/api/chat/apply"), ("GET", "/api/review"), ("POST", "/api/state")]:
        with pytest.raises(lc.LifeOSError, match="only reads"):
            await lc._send(m, p)


def test_no_propose_or_apply_tools(client):
    import registry
    names = set(registry.get_registry().tool_targets())
    assert "lifeos_read" in names and not {n for n in names if n.startswith("lifeos_")} - {"lifeos_read"}
    r = client.post("/api/tools/lifeos_propose", headers=HEADERS, json={})
    assert r.status_code == 404


def test_plugin_disabled_without_env_and_https_required(client, monkeypatch):
    monkeypatch.setenv("LIFEOS_URL", "http://lifeos.example")
    util.set_transport(httpx.MockTransport(Server()))
    assert "https" in call(client, "today")["error"]
    monkeypatch.delenv("LIFEOS_PASSWORD")
    assert "disabled" in call(client, "today")["error"]


def test_guest_mode_blocks_lifeos(client, monkeypatch):
    srv = Server()
    util.set_transport(httpx.MockTransport(srv))
    g = {**HEADERS, "X-Frizz-Guest": "1"}
    assert call(client, "today", headers=g) == {"error": "Guest mode is on"} and srv.sent == []

    async def fake_mint(model, lock=True):
        return {"name": "auth_tokens/t", "api_version": "v1beta", "locked": lock, "attempts": []}

    import gemini
    monkeypatch.setattr(gemini, "mint_token", fake_mint)
    owner = client.get("/api/session", headers=HEADERS).json()
    guest = client.get("/api/session", headers=g).json()
    assert "lifeos_read" in owner["tool_targets"] and "lifeos_read" not in guest["tool_targets"]
    assert "LifeOS" in owner["setup"]["systemInstruction"]["parts"][0]["text"].replace("lifeos", "LifeOS")
    assert "read only" not in guest["setup"]["systemInstruction"]["parts"][0]["text"]


def test_base_url_adds_missing_https(monkeypatch):
    import pytest
    from plugins.lifeos import client
    for raw in ("life.example.app", " life.example.app/ ", "https://life.example.app/"):
        monkeypatch.setenv("LIFEOS_URL", raw)
        assert client.base_url() == "https://life.example.app"
    for bad in ("", "http://life.example.app", "ftp://life.example.app"):
        monkeypatch.setenv("LIFEOS_URL", bad)
        with pytest.raises(client.LifeOSError):
            client.base_url()
