"""Model fallback on top of the key pool: rotation is over (key, model) pairs."""
import logging
import re
from datetime import datetime, timedelta, timezone

import pytest
from google.genai import errors as genai_errors

import config
import gemini
import keypool
import session as session_mod
from conftest import HEADERS

RAW = {"A": "AIzaSyRAWKEY-AAAAAAAAAAAAAAAAAAAAAAAAAA", "B": "AIzaSyRAWKEY-BBBBBBBBBBBBBBBBBBBBBBBBBB"}
ID = {k: keypool.key_id(v) for k, v in RAW.items()}
NOW = datetime(2026, 6, 10, 12, 0, 0, tzinfo=timezone.utc)  # 05:00 PDT
T1, T2, T3 = "t-one", "t-two", "t-three"
L1, L2 = "live-one", "live-two"


@pytest.fixture
def clock(monkeypatch):
    c = {"now": NOW}
    monkeypatch.setattr(keypool, "_now", lambda: c["now"])
    return c


@pytest.fixture
def pool(monkeypatch, clock):
    monkeypatch.setenv("GEMINI_API_KEYS", ",".join(RAW.values()))
    monkeypatch.setenv("GEMINI_TEXT_MODELS", f"{T1},{T2},{T3}")
    monkeypatch.setenv("GEMINI_LIVE_MODELS", f"{L1},{L2}")
    monkeypatch.setenv("GEMINI_KEY_LIMITS", "rpm=0,rpd=0,sessions_per_day=0")
    return clock


def api_error(code, status, message, details=None):
    body = {"error": {"code": code, "message": message, "status": status, "details": details or []}}
    return (genai_errors.ClientError if code < 500 else genai_errors.ServerError)(code, body)


DAILY = [{"@type": "type.googleapis.com/google.rpc.QuotaFailure",
          "violations": [{"quotaId": "GenerateRequestsPerDayPerProjectPerModel-FreeTier"}]}]


def quota(daily=False):
    return api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded", DAILY if daily else None)


def not_found(model):
    return api_error(404, "NOT_FOUND", f"models/{model} is not found for API version v1beta, or is not supported for generateContent.")


class Backend:
    """Fake Gemini: `fail[(raw_key, model)]` -> exception to raise; records every (key, model) call."""

    def __init__(self):
        self.fail = {}
        self.calls = []

    async def __call__(self, model):
        k = gemini._api_key()
        self.calls.append((k, model))
        for (fk, fm), exc in self.fail.items():
            if (fk is None or fk == k) and fm == model:
                raise exc
        return f"ok:{model}"


async def rm(be, models=(T1, T2, T3), kind="text", exclude=None):
    return await keypool.run_models(be, list(models), kind=kind, exclude=exclude)


async def snap(model, kind="text"):
    return {s.id: s for s in await keypool.snapshot(kind, model=model)}


# ----------------------------------------------------------------------------- config
def test_defaults_are_the_verified_high_tier_lists():
    assert config.text_models() == ["gemini-3.5-flash-lite", "gemini-3.8-flash", "gemini-4-hydrogen",
                                    "gemini-3.6-flash", "gemini-3-flash-preview"]
    assert config.live_models() == ["gemini-4-live", "gemini-3.8-live", "gemini-3.1-flash-live-preview"]
    for m in config.text_models() + config.live_models():
        assert "gemma" not in m and not re.search(r"(^|-)2(\.\d)?-", m)
        assert "lite" not in m or m == "gemini-3.5-flash-lite"
    assert config.text_model() == "gemini-3.5-flash-lite" and config.live_model() == "gemini-4-live"


def test_models_list_env_wins_and_cleans(monkeypatch):
    monkeypatch.setenv("GEMINI_TEXT_MODELS", " models/a-1 , b-2;a-1\nc-3 ")
    monkeypatch.setenv("GEMINI_TEXT_MODEL", "ignored")
    assert config.text_models() == ["a-1", "b-2", "c-3"]


def test_single_text_model_backcompat(monkeypatch):
    monkeypatch.setenv("GEMINI_TEXT_MODEL", "my-text")
    assert config.text_models() == ["my-text"] + list(config.DEFAULT_TEXT_MODELS)
    monkeypatch.setenv("GEMINI_TEXT_MODEL", "gemini-3.5-flash-lite")  # already a default: no duplicate
    assert config.text_models() == list(config.DEFAULT_TEXT_MODELS)
    monkeypatch.setenv("GEMINI_TEXT_MODEL", "gemini-4-hydrogen")  # moved to the front
    assert config.text_models()[:2] == ["gemini-4-hydrogen", "gemini-3.5-flash-lite"]
    assert len(config.text_models()) == len(set(config.text_models())) == 5


def test_single_live_model_backcompat(monkeypatch):
    monkeypatch.setenv("GEMINI_LIVE_MODEL", "my-live")
    assert config.live_models() == ["my-live"] + list(config.DEFAULT_LIVE_MODELS)
    assert config.live_model() == "my-live"
    monkeypatch.setenv("GEMINI_LIVE_MODEL", "gemini-3.8-live")
    assert config.live_models() == ["gemini-3.8-live", "gemini-4-live", "gemini-3.1-flash-live-preview"]


def test_model_limits_defaults_override_and_fallback(monkeypatch):
    kl = keypool.DEFAULT_LIMITS
    assert keypool.limits_for("gemini-3.5-flash-lite") == {"rpm": 12, "rpd": 400, "sessions_per_day": kl["sessions_per_day"]}
    assert keypool.limits_for("gemini-3.8-flash")["rpm"] == 4 and keypool.limits_for("gemini-3.8-flash")["rpd"] == 16
    assert keypool.limits_for("gemini-4-live") == {"rpm": 0, "rpd": 0, "sessions_per_day": 0}
    assert keypool.limits_for("some-other-model") == kl  # GEMINI_KEY_LIMITS default for unknown models
    assert keypool.limits_for(None) == kl
    monkeypatch.setenv("GEMINI_KEY_LIMITS", "rpm=7")
    monkeypatch.setenv("GEMINI_MODEL_LIMITS", "gemini-3.8-flash:rpd=5 ; new-model:rpm=1,rpd=2,bogus=3")
    assert keypool.limits_for("some-other-model")["rpm"] == 7
    assert keypool.limits_for("gemini-3.8-flash")["rpd"] == 5 and keypool.limits_for("gemini-3.8-flash")["rpm"] == 4
    assert keypool.limits_for("new-model")["rpm"] == 1 and keypool.limits_for("new-model")["rpd"] == 2


def test_comma_separated_keys_in_single_var(monkeypatch):
    monkeypatch.setenv("GEMINI_API_KEY", f"{RAW['A']},{RAW['B']}")
    assert keypool.configured_keys() == [RAW["A"], RAW["B"]]


# ----------------------------------------------------------------------------- selection order
async def test_preferred_model_first_across_all_keys(pool):
    be = Backend()
    for _ in range(4):
        assert (await rm(be))[2] == T1
    assert {m for _, m in be.calls} == {T1} and {k for k, _ in be.calls} == set(RAW.values())  # both keys, one model


async def test_key_before_model_fallback(pool):
    """Key A is rate limited on T1; key B still serves T1, so T2 is NOT used (quality first, then keys, then models)."""
    be = Backend()
    be.fail[(RAW["A"], T1)] = quota()
    for _ in range(3):
        res, kid, m = await rm(be)
        assert (m, kid) == (T1, ID["B"])
    assert T2 not in {m for _, m in be.calls}


async def test_falls_back_to_next_model_when_all_keys_exhausted_for_model(pool):
    be = Backend()
    be.fail[(None, T1)] = quota()  # every key is out of quota for T1
    res, kid, m = await rm(be)
    assert (res, m) == (f"ok:{T2}", T2)
    assert len([c for c in be.calls if c[1] == T1]) == 2  # each key tried once on T1 before moving on
    n = len(be.calls)
    assert (await rm(be))[2] == T2 and len(be.calls) == n + 1  # T1 is cooling on both keys: not even tried
    be.fail[(None, T2)] = quota()
    assert (await rm(be))[2] == T3
    be.fail[(None, T3)] = quota()
    with pytest.raises(keypool.AllKeysExhausted, match=r"All Gemini keys are rate limited; next available in \d+ s") as ei:
        await rm(be)
    assert 1 <= ei.value.retry_after <= 60
    # a minute later T1 is back (quality first again)
    be.fail.clear()
    pool["now"] = NOW + timedelta(seconds=61)
    assert (await rm(be))[2] == T1


async def test_per_model_rpd_limit_triggers_fallback(pool, monkeypatch):
    monkeypatch.setenv("GEMINI_MODEL_LIMITS", f"{T1}:rpd=2,rpm=0")  # per key AND per model
    be = Backend()
    used = [(await rm(be))[2] for _ in range(6)]
    assert used == [T1] * 4 + [T2] * 2  # 2 requests/day on each of the 2 keys for T1, then T2 (unlimited)
    assert [s.day_used for s in (await snap(T1)).values()] == [2, 2]
    assert sum(s.day_used for s in (await snap(T2)).values()) == 2
    assert {s.reason for s in (await snap(T1)).values()} == {"day_limit"}
    assert all(s.usable for s in (await snap(T2)).values())


async def test_per_model_rpm_with_two_keys(pool, monkeypatch):
    monkeypatch.setenv("GEMINI_MODEL_LIMITS", f"{T1}:rpm=1")
    be = Backend()
    assert [(await rm(be))[2] for _ in range(3)] == [T1, T1, T2]  # 1 req/min/key on T1 x 2 keys


async def test_exclude_is_soft_within_a_model(pool):
    be = Backend()
    assert (await rm(be, exclude=ID["A"]))[1] == ID["B"]
    be.fail[(RAW["B"], T1)] = quota()
    assert (await rm(be, exclude=ID["A"]))[1:] == (ID["A"], T1)  # only usable key for T1 -> still used, no model fallback


# ----------------------------------------------------------------------------- cooldown scoping
async def test_daily_quota_cools_only_that_key_model_pair(pool):
    be = Backend()
    be.fail[(RAW["A"], T1)] = quota(daily=True)
    await rm(be, exclude=ID["B"])  # prefers A (first), hits daily quota, B serves T1
    a1, b1, a2 = (await snap(T1))[ID["A"]], (await snap(T1))[ID["B"]], (await snap(T2))[ID["A"]]
    assert not a1.usable and a1.cooldown_remaining == 19 * 3600  # until Pacific midnight
    assert b1.usable and a2.usable and a2.cooldown_remaining == 0  # other key / other model untouched
    be.fail.clear()
    be.calls.clear()
    for _ in range(3):
        await rm(be)
    assert all(k == RAW["B"] for k, m in be.calls)  # A is skipped for T1 for the rest of the day
    pool["now"] = datetime(2026, 6, 11, 7, 0, 1, tzinfo=timezone.utc)  # just after Pacific midnight
    assert (await snap(T1))[ID["A"]].usable


async def test_key_level_report_shows_pair_state(pool):
    be = Backend()
    be.fail[(RAW["A"], T1)] = quota(daily=True)
    await rm(be, exclude=ID["B"])
    j = await keypool.keys_report()
    a = {k["id"]: k for k in j["keys"]}[ID["A"]]
    per = {m["model"]: m for m in a["models"]}
    assert not per[T1]["enabled"] and per[T1]["cooldown_remaining_s"] == 19 * 3600 and per[T1]["unavailable_reason"] == "cooldown"
    assert per[T2]["enabled"] and per[T3]["enabled"]
    assert a["cooldown_remaining_s"] == 0 and not a["invalid"]  # nothing key-wide happened
    assert a["enabled"] is False  # cannot serve the preferred text model


async def test_invalid_key_affects_all_models(pool):
    be = Backend()
    be.fail[(RAW["A"], T1)] = api_error(400, "INVALID_ARGUMENT", "API key not valid. Please pass a valid API key.")
    for _ in range(3):
        assert (await rm(be))[1] == ID["B"]
    for m in (T1, T2, T3):
        s = (await snap(m))[ID["A"]]
        assert not s.usable and s.reason == "invalid"
    for m in (L1, L2):
        assert (await snap(m, "session"))[ID["A"]].reason == "invalid"
    assert sum(1 for k, m in be.calls if k == RAW["A"]) == 1  # probed once, then skipped everywhere
    k = {x["id"]: x for x in (await keypool.keys_report())["keys"]}[ID["A"]]
    assert k["invalid"] and not k["enabled"] and all(m["unavailable_reason"] == "invalid" for m in k["models"])


async def test_all_keys_invalid_message(pool):
    be = Backend()
    be.fail[(None, T1)] = api_error(403, "PERMISSION_DENIED", "denied")
    with pytest.raises(keypool.AllKeysExhausted, match="invalid"):
        await rm(be)
    assert be.calls and all(m == T1 for _, m in be.calls)  # no pointless retry of other models: keys are dead everywhere
    n = len(be.calls)
    with pytest.raises(keypool.AllKeysExhausted, match="invalid"):
        await rm(be)
    assert len(be.calls) == n


# ----------------------------------------------------------------------------- model not found
async def test_model_not_found_skipped_for_24h_for_all_keys(pool, caplog):
    be = Backend()
    be.fail[(None, T1)] = not_found(T1)
    with caplog.at_level(logging.WARNING, logger="frizz.keypool"):
        res, kid, m = await rm(be)
    assert m == T2
    assert [c for c in be.calls if c[1] == T1] == [be.calls[0]]  # not retried on the other key
    warn = " ".join(r.getMessage() for r in caplog.records)
    assert T1 in warn and "not found" in warn and "GEMINI_TEXT_MODELS" in warn
    for s in (await snap(T1)).values():  # unavailable for ALL keys, and keys are not blamed
        assert s.reason == "model_unavailable" and 86390 <= s.available_in <= 86400
    assert all(s.usable for s in (await snap(T2)).values())
    assert all(s.state.get("cooldown_until", 0) == 0 and not s.state.get("invalid") for s in (await snap(T1)).values())
    n = len(be.calls)
    assert (await rm(be))[2] == T2 and len(be.calls) == n + 1  # T1 never called again
    be.fail.clear()
    pool["now"] = NOW + timedelta(hours=24, seconds=5)
    assert (await rm(be))[2] == T1  # retried after 24 h


@pytest.mark.parametrize("exc", [
    api_error(400, "INVALID_ARGUMENT", "models/x is not found for API version v1alpha"),
    api_error(400, "INVALID_ARGUMENT", "Model x is not supported for generateContent. Call ListModels."),
    RuntimeError("1007 models/x is not found for API version v1beta, or is not supported for bidiGenerateContent"),
])
def test_classify_model_not_found(exc):
    assert keypool.classify(exc).kind == keypool.KIND_MODEL
    assert keypool.classify(exc).cooldown_s == 24 * 3600


def test_classify_does_not_confuse_other_errors():
    assert keypool.classify(api_error(400, "INVALID_ARGUMENT", "Search grounding is not supported with JSON mode")).kind == "other"
    assert keypool.classify(api_error(429, "RESOURCE_EXHAUSTED", "Quota exceeded for model x")).kind == "rate_limit"
    assert keypool.classify(api_error(400, "INVALID_ARGUMENT", "API key not found. Please pass a valid API key.")).kind == "invalid"


async def test_not_found_that_does_not_name_the_model_disables_nothing(pool):
    be = Backend()
    be.fail[(None, T1)] = api_error(404, "NOT_FOUND", "Requested entity was not found.")
    with pytest.raises(genai_errors.ClientError):  # treated like any other non-quota error: re-raised, no fallback
        await rm(be)
    for m in (T1, T2, T3):
        assert all(s.usable for s in (await snap(m)).values())
    assert (await keypool.keys_report())["models"][0]["unavailable_reason"] is None


class _FakeTokens:
    def __init__(self, exc_for):
        self.exc_for = exc_for
        self.calls = []

    async def create(self, config):
        self.calls.append(config.get("live_connect_constraints", {}).get("model"))
        raise self.exc_for


async def test_mint_token_not_found_both_versions(pool, monkeypatch):
    """The model is tried on both API versions (it may exist on one) and only then reported unavailable."""
    tokens = _FakeTokens(not_found(L1))

    class FakeClient:
        class aio:
            auth_tokens = tokens

    monkeypatch.setattr(gemini, "_client", lambda ver=None: FakeClient())
    with pytest.raises(keypool.ModelUnavailable):
        await keypool.run(lambda: gemini.mint_token(L1), kind="session", model=L1)
    assert len(tokens.calls) == 4  # v1beta/v1alpha x locked/unlocked
    assert all(s.reason == "model_unavailable" for s in (await snap(L1, "session")).values())
    assert all(s.usable for s in (await snap(L2, "session")).values())


async def test_mint_token_unnamed_404_does_not_disable_models(pool, monkeypatch):
    tokens = _FakeTokens(api_error(404, "NOT_FOUND", "Requested entity was not found."))

    class FakeClient:
        class aio:
            auth_tokens = tokens

    monkeypatch.setattr(gemini, "_client", lambda ver=None: FakeClient())
    with pytest.raises(gemini.GeminiError):
        await keypool.run_models(lambda m: gemini.mint_token(m), [L1, L2], kind="session")
    for m in (L1, L2):
        assert all(s.usable for s in (await snap(m, "session")).values())


async def test_all_models_not_found(pool):
    be = Backend()
    for m in (T1, T2, T3):
        be.fail[(None, m)] = not_found(m)
    with pytest.raises(keypool.AllKeysExhausted, match="No Gemini model is available") as ei:
        await rm(be)
    assert ei.value.reason == "model" and ei.value.retry_after > 0
    n = len(be.calls)
    with pytest.raises(keypool.AllKeysExhausted):
        await rm(be)
    assert len(be.calls) == n


async def test_generate_text_falls_back_and_pins_explicit_model(pool, monkeypatch):
    seen = []

    async def once(prompt, system, search, json_mode, model):
        seen.append(model)
        if model == T1:
            raise quota()
        return {"text": f"from {model}", "sources": []}

    monkeypatch.setattr(gemini, "_generate_text_once", once)
    assert (await gemini.generate_text("q"))["text"] == f"from {T2}"
    assert seen == [T1, T1, T2]  # both keys tried on T1 first
    seen.clear()
    assert (await gemini.generate_text("q", model=T3))["text"] == f"from {T3}" and seen == [T3]


# ----------------------------------------------------------------------------- session (live model)
def fake_mint(monkeypatch, fail=None):
    minted = []
    fail = fail if fail is not None else {}

    async def mint(model, lock=True):
        k = gemini._api_key()
        minted.append((k, model))
        if model in fail:
            raise fail[model]
        return {"name": f"auth_tokens/{model}", "api_version": "v1beta", "locked": lock, "attempts": []}

    monkeypatch.setattr(gemini, "mint_token", mint)
    return minted, fail


def test_session_returns_chosen_live_model_and_setup_matches(client, pool, monkeypatch):
    minted, _ = fake_mint(monkeypatch)
    j = client.get("/api/session", headers=HEADERS).json()
    assert j["model"] == L1 and j["setup"]["model"] == f"models/{L1}" and j["token"] == f"auth_tokens/{L1}"
    assert minted[0][1] == L1


def test_session_falls_back_to_next_live_model(client, pool, monkeypatch):
    minted, fail = fake_mint(monkeypatch, {L1: quota()})
    j = client.get("/api/session", headers=HEADERS).json()
    assert j["model"] == L2 and j["setup"]["model"] == f"models/{L2}" and j["token"] == f"auth_tokens/{L2}"
    assert [m for _, m in minted] == [L1, L1, L2]  # both keys tried on L1 before moving on
    fail.clear()  # still cooling: next session goes straight to L2
    minted.clear()
    assert client.get("/api/session", headers=HEADERS).json()["model"] == L2 and [m for _, m in minted] == [L2]


def test_session_skips_live_model_not_found(client, pool, monkeypatch):
    minted, _ = fake_mint(monkeypatch, {L1: not_found(L1)})
    assert client.get("/api/session", headers=HEADERS).json()["model"] == L2
    minted.clear()
    client.get("/api/session", headers=HEADERS)
    assert all(m == L2 for _, m in minted)
    h = client.get("/api/health", headers=HEADERS).json()
    assert h["active_live_model"] == L2 and h["live_model"] == L1


def test_session_all_live_models_exhausted_503(client, pool, monkeypatch):
    fake_mint(monkeypatch, {L1: quota(), L2: quota()})
    client.get("/api/session", headers=HEADERS)
    r = client.get("/api/session", headers=HEADERS)
    assert r.status_code == 503 and re.fullmatch(r"All Gemini keys are rate limited; next available in \d+ s", r.json()["error"])
    assert r.headers["retry-after"] == str(r.json()["retry_after"])


def test_session_model_in_setup_uses_default_when_no_keys(client, monkeypatch):
    async def mint(model, lock=True):
        return {"name": f"auth_tokens/{model}", "api_version": "v1beta", "locked": lock, "attempts": []}

    monkeypatch.setattr(gemini, "mint_token", mint)
    j = client.get("/api/session", headers=HEADERS).json()
    assert j["key_id"] is None and j["model"] == "gemini-4-live" and j["setup"]["model"] == "models/gemini-4-live"


async def test_build_setup_model_param():
    from ctx import make_ctx
    from registry import get_registry
    assert (await session_mod.build_setup(make_ctx(), get_registry(), "xyz"))["model"] == "models/xyz"


def test_session_locked_token_config_uses_chosen_model():
    cfg = gemini._token_config("live-two", True)
    assert cfg["live_connect_constraints"]["model"] == "live-two"


# ----------------------------------------------------------------------------- tablet reports
def report(client, key, **kw):
    return client.post("/api/keys/report", headers=HEADERS, json={"key_id": key, **kw})


def test_report_infers_model_from_minted_record(client, pool, monkeypatch):
    fake_mint(monkeypatch)
    j = client.get("/api/session", headers=HEADERS).json()
    kid = j["key_id"]
    r = report(client, kid, error="429 RESOURCE_EXHAUSTED quota exceeded", code=1011).json()
    assert r == {"ok": True, "key_id": kid, "kind": "rate_limit", "cooldown_s": 60, "model": L1}
    keys = {k["id"]: k for k in client.get("/api/keys", headers=HEADERS).json()["keys"]}
    per = {m["model"]: m for m in keys[kid]["models"]}
    assert per[L1]["cooldown_remaining_s"] == 60 and per[L2]["cooldown_remaining_s"] == 0
    assert keys[kid]["cooldown_remaining_s"] == 0  # scoped: nothing key-wide
    # the next session avoids that (key, model) pair: the other key serves L1
    j2 = client.get("/api/session", headers=HEADERS).json()
    assert j2["model"] == L1 and j2["key_id"] != kid


def test_report_explicit_model_wins_and_unknown_model_ignored(client, pool, monkeypatch):
    fake_mint(monkeypatch)
    kid = client.get("/api/session", headers=HEADERS).json()["key_id"]
    r = report(client, kid, error="daily quota: 429 per day", model=L2).json()
    assert r["kind"] == "daily_quota" and r["cooldown_s"] == 19 * 3600 and r["model"] == L2
    r = report(client, kid, error="429 rate limit", model="models/not-in-config").json()
    assert r["model"] == L1  # unknown model string ignored -> falls back to the minted record
    per = {m["model"]: m for m in {k["id"]: k for k in client.get("/api/keys", headers=HEADERS).json()["keys"]}[kid]["models"]}
    assert per[L2]["cooldown_remaining_s"] == 19 * 3600 and per[L1]["cooldown_remaining_s"] == 60


def test_report_without_any_model_is_key_wide(client, pool):
    r = report(client, ID["A"], error="429 rate limit").json()
    assert r == {"ok": True, "key_id": ID["A"], "kind": "rate_limit", "cooldown_s": 60}
    per = {m["model"]: m for m in {k["id"]: k for k in client.get("/api/keys", headers=HEADERS).json()["keys"]}[ID["A"]]["models"]}
    assert all(not m["enabled"] and m["cooldown_remaining_s"] == 60 for m in per.values())


def test_report_invalid_is_all_models_even_with_model(client, pool):
    r = report(client, ID["A"], error="API key not valid", model=L1).json()
    assert r["kind"] == "invalid"
    per = {m["model"]: m for m in {k["id"]: k for k in client.get("/api/keys", headers=HEADERS).json()["keys"]}[ID["A"]]["models"]}
    assert all(m["unavailable_reason"] == "invalid" for m in per.values())


def test_report_unnamed_not_found_marks_nothing(client, pool):
    r = report(client, ID["A"], error="404 NOT_FOUND requested entity was not found", model=L1).json()
    assert r["kind"] == "other" and r["cooldown_s"] == 0
    j = client.get("/api/keys", headers=HEADERS).json()
    assert all(m["available_keys"] == 2 for m in j["models"])


def test_report_model_not_found_marks_model_unavailable(client, pool):
    r = report(client, ID["A"], error=f"models/{L1} is not found for API version v1alpha, or is not supported for bidiGenerateContent",
               code=1008, model=L1).json()
    assert r["kind"] == "model_unavailable" and r["model"] == L1 and r["cooldown_s"] == 86400
    j = client.get("/api/keys", headers=HEADERS).json()
    m = {x["model"]: x for x in j["models"]}
    assert m[L1]["unavailable_reason"] == "model_unavailable" and m[L1]["available_keys"] == 0 and m[L2]["available_keys"] == 2
    assert all(k["invalid"] is False and k["cooldown_remaining_s"] == 0 for k in j["keys"])  # keys not blamed


# ----------------------------------------------------------------------------- /api/keys + /api/health
def test_keys_endpoint_shape_with_models(client, pool, monkeypatch):
    fake_mint(monkeypatch)
    client.get("/api/session", headers=HEADERS)
    j = client.get("/api/keys", headers=HEADERS).json()
    k = j["keys"][0]
    for f in ("id", "enabled", "minute", "day", "sessions_today", "cooldown_remaining_s", "invalid", "models"):
        assert f in k
    assert [m["model"] for m in k["models"]] == [T1, T2, T3, L1, L2]
    for f in ("model", "kind", "enabled", "unavailable_reason", "available_in_s", "minute", "day", "sessions_today",
              "utilisation", "cooldown_remaining_s", "last_error"):
        assert f in k["models"][0]
    assert [m["kind"] for m in k["models"]] == ["text"] * 3 + ["live"] * 2
    assert sum(x["sessions_today"]["used"] for x in j["keys"]) == 1
    assert [m["model"] for m in j["models"]] == [T1, T2, T3, L1, L2]
    for m in j["models"]:
        assert m["available_keys"] == 2 and m["unavailable_reason"] is None
    assert j["active_models"] == {"text": T1, "live": L1}
    assert [m["active"] for m in j["models"]] == [True, False, False, True, False]
    assert j["summary"]["total"] == 2 and j["summary"]["available"] == 2


def test_model_summary_reasons_and_active_follow_state(client, pool, monkeypatch):
    for k in RAW:
        report(client, ID[k], error="daily quota 429 per day", model=T1)
    j = client.get("/api/keys", headers=HEADERS).json()
    m = {x["model"]: x for x in j["models"]}
    assert m[T1]["available_keys"] == 0 and m[T1]["unavailable_reason"] == "cooldown" and m[T1]["available_in_s"] == 19 * 3600
    assert m[T2]["available_keys"] == 2 and j["active_models"]["text"] == T2 and m[T2]["active"]
    assert j["summary"]["available"] == 0  # no key can serve the preferred text model
    h = client.get("/api/health", headers=HEADERS).json()
    assert h["active_text_model"] == T2 and h["text_model"] == T1 and h["active_live_model"] == L1
    assert h["text_models"] == [T1, T2, T3] and h["live_models"] == [L1, L2]


def test_health_active_none_when_nothing_usable(client, pool):
    for k in RAW:
        for m in (L1, L2):
            report(client, ID[k], error="429 per day quota", model=m)
    assert client.get("/api/health", headers=HEADERS).json()["active_live_model"] is None


def test_health_without_keys_reports_preferred_models(client):
    h = client.get("/api/health", headers=HEADERS).json()
    assert h["active_text_model"] == "gemini-3.5-flash-lite" and h["active_live_model"] == "gemini-4-live"


def test_model_limits_shown_in_models_summary(client, pool, monkeypatch):
    monkeypatch.setenv("GEMINI_MODEL_LIMITS", f"{T1}:rpm=4,rpd=16")
    j = client.get("/api/keys", headers=HEADERS).json()
    assert {m["model"]: m for m in j["models"]}[T1]["limits"]["rpd"] == 16
    assert j["keys"][0]["models"][0]["minute"] == {"used": 0, "limit": 4} and j["keys"][0]["models"][0]["day"]["limit"] == 16


# ----------------------------------------------------------------------------- secrecy
def test_raw_keys_never_in_model_outputs(client, pool, monkeypatch, tmp_path, caplog):
    async def mint(model, lock=True):
        k = gemini._api_key()
        raise api_error(429, "RESOURCE_EXHAUSTED", f"Quota exceeded for ?key={k} {RAW['B']}")

    monkeypatch.setattr(gemini, "mint_token", mint)
    with caplog.at_level(logging.DEBUG):
        blobs = [client.get("/api/session", headers=HEADERS).text]
        report(client, ID["A"], error=f"models/{L1} is not found {RAW['A']}", model=L1)
        report(client, ID["B"], error=f"bad {RAW['B']} 403", model=L2)
        blobs += [client.get("/api/keys", headers=HEADERS).text, client.get("/api/health", headers=HEADERS).text,
                  (tmp_path / "store.json").read_text(), caplog.text]
    for blob in blobs:
        for raw in RAW.values():
            assert raw not in blob, blob[:300]
