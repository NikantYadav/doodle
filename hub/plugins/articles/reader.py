"""Turn an HTML page or an RSS/Atom feed into plain text (stdlib only). Everything returned is UNTRUSTED web content."""
from __future__ import annotations

import html
import json
import re
import xml.etree.ElementTree as ET
from dataclasses import dataclass, field
from email.utils import parsedate_to_datetime
from html.parser import HTMLParser
from typing import Optional
from urllib.parse import urljoin, urlsplit

MAX_TEXT = 30_000
SKIP = {"script", "style", "noscript", "svg", "nav", "footer", "aside", "form", "button", "header", "iframe", "template",
        "select", "dialog", "figcaption"}
BLOCK = {"p", "div", "section", "article", "main", "h1", "h2", "h3", "h4", "h5", "h6", "li", "blockquote", "pre", "tr",
         "ul", "ol", "table", "br", "hr", "figure"}
PAYWALL_TEXT = re.compile(r"(this post is for (paid )?subscribers|subscribe to (continue|keep) reading|upgrade to paid|"
                          r"this article is for (paid )?(members|subscribers)|become a (paid )?(member|subscriber) to (read|continue)|"
                          r"to continue reading,? (please )?(subscribe|sign in|log in))", re.I)


@dataclass
class Page:
    title: str = ""
    author: str = ""
    site: str = ""
    date: str = ""
    image: str = ""
    description: str = ""
    canonical: str = ""
    text: str = ""
    paywalled: bool = False
    substack: bool = False
    meta: dict = field(default_factory=dict)


class _Extract(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.meta: dict[str, str] = {}
        self.title = ""
        self._in_title = False
        self.canonical = ""
        self.skip = 0
        self.stack: list[str] = []
        self.parts: dict[str, list[str]] = {"article": [], "main": [], "body": []}
        self.open = {"article": 0, "main": 0, "body": 0}
        self.paywall_class = False
        self.ldjson: list[str] = []
        self._in_ld = False
        self.substack = False

    def handle_starttag(self, tag, attrs):
        a = dict(attrs)
        if tag == "meta":
            k = (a.get("property") or a.get("name") or "").lower()
            if k and a.get("content"):
                self.meta.setdefault(k, a["content"].strip())
        elif tag == "link" and "canonical" in (a.get("rel") or "").lower():
            self.canonical = a.get("href") or ""
        elif tag == "title":
            self._in_title = True
        if "substack" in (a.get("src") or "") + (a.get("href") or "") + (a.get("content") or ""):
            self.substack = True
        cls = (a.get("class") or "").lower()
        if re.search(r"(^|\s)(paywall|paywall-cta|paywall-wrapper|locked-content)(\s|$)", cls):
            self.paywall_class = True
        if tag == "script" and "ld+json" in (a.get("type") or ""):
            self._in_ld = True
            self.ldjson.append("")
        if tag in SKIP:
            self.skip += 1
            return
        if tag in ("article", "main", "body"):
            self.open[tag] += 1
        if tag in BLOCK and not self.skip:
            self._put("\n\n" if tag != "br" else "\n")
            if tag == "li":
                self._put("• ")

    def handle_endtag(self, tag):
        if tag == "title":
            self._in_title = False
        if tag == "script":
            self._in_ld = False
        if tag in SKIP:
            self.skip = max(0, self.skip - 1)
            return
        if tag in ("article", "main", "body"):
            self.open[tag] = max(0, self.open[tag] - 1)
        if tag in BLOCK and not self.skip:
            self._put("\n\n" if tag != "br" else "\n")

    def handle_data(self, data):
        if self._in_title:
            self.title += data
        if self._in_ld and self.ldjson:
            self.ldjson[-1] += data
        if not self.skip and not self._in_ld:
            self._put(data)

    def _put(self, s):
        for k in ("article", "main", "body"):
            if self.open[k]:
                self.parts[k].append(s)


def _clean(s: str) -> str:
    s = html.unescape(s).replace("\xa0", " ")
    paras = []
    for p in re.split(r"\n\s*\n", s):
        p = re.sub(r"[ \t\r\f\v]+", " ", p)
        p = re.sub(r" ?\n ?", "\n", p).strip()
        if len(p) >= 2 and re.search(r"\w", p) and (not paras or paras[-1] != p):  # no '...' / '***' placeholder paragraphs
            paras.append(p)
    return "\n\n".join(paras)


def parse_html(body: bytes, url: str) -> Page:
    text = body.decode("utf-8", "replace")
    p = _Extract()
    try:
        p.feed(text)
    except Exception:  # noqa: BLE001  - broken markup: use what we got
        pass
    m = p.meta
    best = _clean("".join(p.parts["body"]))
    # prefer <article>, then <main>, when they hold a real body; else the whole body
    for k in ("article", "main"):
        t = _clean("".join(p.parts[k]))
        if len(t) >= 400:
            best = t
            break
    pg = Page(title=html.unescape(m.get("og:title") or p.title or "").strip()[:200],
              author=m.get("author") or m.get("article:author", ""), site=m.get("og:site_name", ""),
              date=(m.get("article:published_time") or m.get("date") or "")[:10], description=html.unescape(m.get("og:description") or m.get("description") or "")[:300],
              canonical=urljoin(url, p.canonical) if p.canonical else "", text=best[:MAX_TEXT])
    img = m.get("og:image", "")
    pg.image = urljoin(url, img) if img.startswith(("https://", "/")) else ""
    pg.substack = p.substack or (urlsplit(url).hostname or "").endswith(".substack.com")
    free = True
    for blob in p.ldjson:
        try:
            for node in (lambda d: d if isinstance(d, list) else [d])(json.loads(blob)):
                if isinstance(node, dict) and str(node.get("isAccessibleForFree", "")).lower() == "false":
                    free = False
        except ValueError:
            pass
    pg.paywalled = (not free) or p.paywall_class or bool(PAYWALL_TEXT.search(text[:600_000]) and len(pg.text) < 6000) \
        or bool(PAYWALL_TEXT.search(pg.text[-1200:]))
    return pg


# ----------------------------------------------------------------------------- feeds
@dataclass
class Item:
    title: str
    url: str
    date: str = ""
    author: str = ""
    summary: str = ""
    full_text: str = ""
    site: str = ""
    sort: float = 0.0


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1].lower()


def parse_feed(body: bytes, site_hint: str = "") -> tuple[str, list[Item]]:
    head = body[:4096].lower()
    if b"<!doctype" in head or b"<!entity" in head or b"<!entity" in body[:200_000].lower():
        raise ValueError("feed rejected (DTD)")
    root = ET.fromstring(body)
    chan = next((e for e in root.iter() if _local(e.tag) in ("channel", "feed")), root)
    site = next((html.unescape(e.text or "").strip() for e in chan if _local(e.tag) == "title"), site_hint)
    items: list[Item] = []
    for e in root.iter():
        if _local(e.tag) not in ("item", "entry"):
            continue
        d = {}
        for c in e:
            k = _local(c.tag)
            if k == "link":
                d.setdefault("link", (c.attrib.get("href") if c.attrib.get("href") else (c.text or "")).strip())
            elif k in ("title", "pubdate", "published", "updated", "creator", "author", "description", "summary", "encoded", "content"):
                d.setdefault(k, "".join(c.itertext()).strip() if k in ("author",) else (c.text or "").strip())
        url = d.get("link", "")
        if not url.startswith("https://") or not d.get("title"):
            continue
        raw = d.get("pubdate") or d.get("published") or d.get("updated") or ""
        ts, date = 0.0, ""
        try:
            dt = parsedate_to_datetime(raw) if "," in raw or raw[:1].isalpha() else None
            if dt is None:
                from datetime import datetime
                dt = datetime.fromisoformat(raw.replace("Z", "+00:00"))
            ts, date = dt.timestamp(), dt.date().isoformat()
        except Exception:  # noqa: BLE001
            pass
        content = d.get("encoded") or d.get("content") or ""
        full = _clean(_strip_tags(content)) if content else ""
        items.append(Item(title=html.unescape(d["title"])[:200], url=url, date=date, author=(d.get("creator") or d.get("author") or "")[:80],
                          summary=_clean(_strip_tags(d.get("description") or d.get("summary") or ""))[:300], full_text=full[:MAX_TEXT],
                          site=site, sort=ts))
    items.sort(key=lambda i: -i.sort)
    return site, items


def _strip_tags(h: str) -> str:
    p = _Extract()
    try:
        p.feed("<body>" + h + "</body>")
    except Exception:  # noqa: BLE001
        return re.sub(r"<[^>]+>", " ", h)
    return "".join(p.parts["body"])


def looks_paywalled_item(it: Item) -> bool:
    # Substack ends the feed text of a paid post with a bare "Read more" line after the free preview
    return bool(PAYWALL_TEXT.search(it.full_text[-800:] + it.summary)) or (not it.full_text) \
        or bool(re.search(r"(?:^|\n)\s*(?:Read more|Continue reading|Keep reading)\s*$", it.full_text))
