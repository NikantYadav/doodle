from datetime import datetime, timedelta

import config

from conftest import HEADERS


def call(client, n, **a):
    return client.post(f"/api/tools/{n}", headers=HEADERS, json={"args": a}).json()


def test_add_list_events_delete(client):
    r = call(client, "add_reminder", text="call mom", in_minutes=10)
    assert r["result"]["text"] == "call mom" and r["ui"]["type"] == "text"
    at = r["result"]["at"]
    assert abs(at - (config.now_ms() + 10 * 60_000)) < 5_000
    assert [x["text"] for x in call(client, "list_reminders")["result"]["reminders"]] == ["call mom"]

    # not due yet
    j = client.get("/api/events?since=0", headers=HEADERS).json()
    assert j["events"] == [] and abs(j["now"] - config.now_ms()) < 5_000
    # due: poll with a window that straddles `at`
    ev = client.get("/api/events", params={"since": at - 1000}, headers=HEADERS)
    assert ev.json()["events"] == []  # `now` < at still
    # delete by fuzzy text
    assert call(client, "delete_reminder", query="mom")["result"]["deleted"] == "call mom"
    assert call(client, "list_reminders")["result"]["reminders"] == []
    assert "error" in call(client, "delete_reminder", query="nothing here")


async def test_due_events_window_and_prune(monkeypatch):
    from ctx import make_ctx
    from plugins.reminders import KEY, due_events
    ctx = make_ctx()
    now = 10_000_000_000
    day = 24 * 3600 * 1000
    await ctx.store.set(KEY, [
        {"id": "old", "text": "ancient", "at": now - 2 * day},
        {"id": "a", "text": "A", "at": now - 5000},
        {"id": "b", "text": "B", "at": now - 1000},
        {"id": "c", "text": "C", "at": now + 5000},
    ])
    ev = await due_events(ctx, now - 3000, now)
    assert ev == [{"id": "b", "type": "reminder", "text": "B", "at": now - 1000}]
    ev = await due_events(ctx, 0, now)
    assert [e["id"] for e in ev] == ["a", "b"]
    assert [r["id"] for r in await ctx.store.get(KEY)] == ["a", "b", "c"]  # old pruned
    assert await due_events(ctx, now - 1000, now) == []  # since is exclusive


def test_iso_when_naive_uses_user_tz(client):
    when = (config.now() + timedelta(hours=2)).replace(tzinfo=None, microsecond=0).isoformat()
    r = call(client, "add_reminder", text="x", when=when)
    expected = datetime.fromisoformat(when).replace(tzinfo=config.tz()).timestamp() * 1000
    assert r["result"]["at"] == int(expected)
    assert "error" in call(client, "add_reminder", text="x", when="2001-01-01T00:00:00")
    assert "error" in call(client, "add_reminder", text="x")
    assert "error" in call(client, "add_reminder", text="x", when="garbage")


def test_events_endpoint_returns_due(client):
    import asyncio
    from ctx import make_ctx
    from plugins.reminders import KEY
    now = config.now_ms()
    asyncio.run(make_ctx().store.set(KEY, [{"id": "r1", "text": "tea", "at": now - 2000}]))
    j = client.get("/api/events", params={"since": now - 60_000}, headers=HEADERS).json()
    assert j["events"] == [{"id": "r1", "type": "reminder", "text": "tea", "at": now - 2000}]
    assert j["now"] >= now
    j2 = client.get("/api/events", params={"since": j["now"]}, headers=HEADERS).json()
    assert j2["events"] == []
