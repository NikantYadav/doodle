"""Tavily web search (https://docs.tavily.com/documentation/api-reference/endpoint/search).

POST https://api.tavily.com/search, header `Authorization: Bearer <TAVILY_API_KEY>`, JSON body (query, search_depth="basic",
topic general|news|finance, time_range day|week|month|year, include_domains, max_results, include_answer). A basic search costs 1
credit; the free plan has 1,000 credits a month. Errors: 401 bad key, 429 rate limit, 432/433 plan limit used up.

The hub keeps a monthly counter with a soft cap (TAVILY_MONTHLY_CAP, default 950) so it stops before the plan does, and a short
result cache, because the same question is often asked twice in a minute."""
from __future__ import annotations

import hashlib
import json
import re
import time
from typing import Optional
from urllib.parse import urlsplit

import httpx

import config
import util

URL = "https://api.tavily.com/search"
CACHE_TTL_S = 600
TIMEOUT_S = 10.0
DEFAULT_CAP = 950
_NEWSY = re.compile(r"\b(news|latest|today|tonight|yesterday|this (?:week|morning|evening)|right now|currently|just|breaking|headlines?|"
                    r"score|scores|won|result|results|election|live|update|updates|announced)\b", re.I)
_VERY_RECENT = re.compile(r"\b(today|tonight|yesterday|this morning|this evening|right now|live|breaking)\b", re.I)


class SearchError(Exception):
    """`spoken` is safe to read out loud (never contains the key)."""

    def __init__(self, spoken: str, kind: str = "error"):
        super().__init__(spoken)
        self.spoken, self.kind = spoken, kind


def api_key() -> Optional[str]:
    return config.env("TAVILY_API_KEY")


def configured() -> bool:
    return bool(api_key())


def monthly_cap() -> int:
    try:
        return max(1, int(config.env("TAVILY_MONTHLY_CAP", str(DEFAULT_CAP)) or DEFAULT_CAP))
    except ValueError:
        return DEFAULT_CAP


def _month_key() -> str:
    return "tavily:month:" + time.strftime("%Y-%m", time.gmtime())


def news_params(query: str) -> dict:
    """topic=news with a time window when the question is about recent events (Tavily: time_range filters by publish date)."""
    if not _NEWSY.search(query):
        return {}
    return {"topic": "news", "time_range": "day" if _VERY_RECENT.search(query) else "week"}


def _site(url: str) -> str:
    h = (urlsplit(url).hostname or "").lower()
    return h[4:] if h.startswith("www.") else h


async def usage(store) -> dict:
    used = int(await store.get(_month_key(), 0) or 0)
    return {"used": used, "cap": monthly_cap()}


async def search(store, query: str, *, max_results: int = 5, answer: bool = True, include_domains: Optional[list] = None,
                 topic: Optional[str] = None, time_range: Optional[str] = None) -> dict:
    """Returns {"answer": str, "results": [{"title","url","site","date","text"}]} or raises SearchError."""
    key = api_key()
    if not key:
        raise SearchError("Web search is not set up: the hub needs a TAVILY_API_KEY.", "missing")
    body: dict = {"query": query[:380], "search_depth": "basic", "max_results": max(1, min(10, max_results)),
                  "include_answer": "basic" if answer else False}
    if topic:
        body["topic"] = topic
    if time_range:
        body["time_range"] = time_range
    if include_domains:
        body["include_domains"] = include_domains[:20]
    ck = "tavily:c:" + hashlib.sha1(json.dumps(body, sort_keys=True).encode()).hexdigest()[:20]
    hit = await store.get(ck)
    if isinstance(hit, dict) and "results" in hit:
        return hit
    n = await store.incr(_month_key(), 40 * 86400)   # counted before the call: a timed-out call may still have been charged
    if n > monthly_cap():
        raise SearchError("This month's web search allowance is used up; it comes back next month, or raise TAVILY_MONTHLY_CAP.", "quota")
    try:
        async with util.http_client() as c:
            r = await c.post(URL, json=body, headers={"Authorization": f"Bearer {key}"}, timeout=TIMEOUT_S)
    except httpx.TimeoutException:
        raise SearchError("The web search timed out; try again in a moment.", "timeout") from None
    except httpx.HTTPError as e:
        raise SearchError(f"The web search service is not reachable ({type(e).__name__}).", "network") from None
    if r.status_code in (401, 403):
        raise SearchError("The Tavily key was rejected; check TAVILY_API_KEY.", "auth")
    if r.status_code in (432, 433):
        raise SearchError("The Tavily plan's search allowance is used up for this month.", "quota")
    if r.status_code == 429:
        raise SearchError("Web search is rate limited right now; try again in a minute.", "rate")
    if r.status_code >= 400:
        raise SearchError(f"The web search failed (HTTP {r.status_code}).", "error")
    try:
        data = r.json()
    except ValueError:
        raise SearchError("The web search returned something unreadable.", "error") from None
    out = {"answer": str(data.get("answer") or "")[:600] if isinstance(data, dict) else "", "results": []}
    for it in (data.get("results") or []) if isinstance(data, dict) else []:
        url = str(it.get("url") or "")
        if not url.startswith("https://"):
            continue
        out["results"].append({"title": re.sub(r"\s+", " ", str(it.get("title") or "")).strip()[:140], "url": url, "site": _site(url),
                               "date": str(it.get("published_date") or "")[:32],
                               "text": re.sub(r"\s+", " ", str(it.get("content") or "")).strip()})
    await store.set(ck, out, ttl=CACHE_TTL_S)
    return out
