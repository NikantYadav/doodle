"""Simulates Vercel's rewrite: /api/<x>?q -> /api/index?__path=<x>&q"""


def test_rewritten_health_reaches_route(client, headers):
    r = client.get("/api/index?__path=health", headers=headers)
    assert r.status_code == 200 and r.json()["ok"] is True


def test_rewritten_without_key_is_401_not_404(client):
    assert client.get("/api/index?__path=health").status_code == 401


def test_rewritten_keeps_other_query_params(client, headers):
    r = client.get("/api/index?__path=events&since=0", headers=headers)
    assert r.status_code == 200 and "events" in r.json()


def test_rewritten_nested_path_and_post(client, headers):
    r = client.post("/api/index?__path=tools/get_time", headers=headers, json={"args": {}})
    assert r.status_code == 200


def test_original_path_still_works(client, headers):
    assert client.get("/api/health?__path=health", headers=headers).status_code == 200
    assert client.get("/api/health", headers=headers).status_code == 200


def test_public_health_and_404_path(client):
    assert client.get("/api/index?__path=health-public").json()["ok"] is True
    r = client.get("/api/nope")
    assert r.status_code == 404 and r.json()["path"] == "/api/nope"


def test_panels_work_through_the_rewrite(client, headers):
    assert client.get("/api/index?__path=panels", headers=headers).status_code == 200
    assert client.get("/api/index?__path=panels/", headers=headers).status_code == 200
    j = client.post("/api/index?__path=tools/display", headers=headers, json={"args": {"title": "t", "html": "<p>hi</p>"}})
    assert j.status_code == 404 or "error" in j.json()                                          # display is gone
    assert client.post("/api/index?__path=apps/x/build", headers=headers).status_code == 404   # generated apps are gone
