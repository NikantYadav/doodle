"""Small fuzzy string matching helpers (no deps)."""
from __future__ import annotations

import re
import unicodedata
from difflib import SequenceMatcher
from typing import Callable, Iterable, Optional, TypeVar

T = TypeVar("T")


def norm(s: str) -> str:
    s = unicodedata.normalize("NFKD", s or "").encode("ascii", "ignore").decode()
    s = s.lower().replace("&", " and ")
    s = re.sub(r"[^a-z0-9\s]", " ", s)
    s = re.sub(r"\b(my|the|a|playlist|songs?|music|mix)\b", " ", s)  # filler words users add
    return re.sub(r"\s+", " ", s).strip()


def score(query: str, candidate: str) -> float:
    q, c = norm(query), norm(candidate)
    if not q or not c:
        # nothing left after ASCII folding / filler removal: other scripts (Hindi, Punjabi...) or names made of filler words
        q, c = (re.sub(r"\s+", " ", unicodedata.normalize("NFC", x or "").casefold()).strip() for x in (query, candidate))
        if not q or not c:
            return 0.0
    if q == c:
        return 1.0
    qt, ct = set(q.split()), set(c.split())
    containment = len(qt & ct) / len(qt) if qt else 0.0
    seq = SequenceMatcher(None, q, c).ratio()
    substr = 0.92 if (q in c or c in q) else 0.0
    return max(seq, substr, 0.9 * containment if containment == 1 else 0.6 * containment + 0.3 * seq)


def best_match(
    query: str, items: Iterable[T], key: Callable[[T], str] = lambda x: x, threshold: float = 0.6
) -> Optional[T]:
    best, best_s = None, 0.0
    for it in items:
        s = score(query, key(it))
        if s > best_s:
            best, best_s = it, s
    return best if best is not None and best_s >= threshold else None


def ranked(query: str, items: Iterable[T], key: Callable[[T], str] = lambda x: x, threshold: float = 0.5):
    out = [(score(query, key(it)), it) for it in items]
    return [it for s, it in sorted(out, key=lambda t: -t[0]) if s >= threshold]
