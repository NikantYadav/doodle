"""Validation of model-written app documents. The tablet sandbox (no network, CSP) is the real security boundary;
this makes failures visible BEFORE the tablet sees a half-written or network-dependent page."""
from __future__ import annotations

import html as htmllib
import re

MAX_HTML_BYTES = 300 * 1024
MIN_HTML_CHARS = 300

_FENCE = re.compile(r"```(?:html|HTML)?\s*\n(.*?)```", re.S)
_URLISH_ATTR = re.compile(
    r"""\b(?:src|href|action|formaction|data|poster|srcset|background|ping|manifest|xlink:href)\s*=\s*(["']?)\s*"""
    r"""((?:https?:|ftp:|file:|wss?:|javascript:|//)[^"'\s>]*)""", re.I)
_CSS_URL = re.compile(r"""url\(\s*["']?\s*(?:https?:|//|ftp:|file:)""", re.I)
_CSS_IMPORT = re.compile(r"@import\b", re.I)
_BAD_TAGS = re.compile(
    r"<\s*(?:iframe|object|embed|base|frame|frameset|applet)\b"
    r"|<\s*link\b[^>]*\brel\s*=\s*[\"']?(?:stylesheet|preload|prefetch|modulepreload|dns-prefetch|preconnect|manifest|import)"
    r"|<\s*meta\b[^>]*http-equiv\s*=\s*[\"']?(?:refresh|set-cookie)", re.I)
_SCRIPT_SRC = re.compile(r"<\s*script\b[^>]*\bsrc\s*=", re.I)
_NET_JS = re.compile(
    r"\b(?:fetch\s*\(|XMLHttpRequest|WebSocket\s*\(|EventSource\s*\(|navigator\s*\.\s*sendBeacon|importScripts\s*\(|"
    r"serviceWorker|window\s*\.\s*open\s*\(|document\s*\.\s*cookie|localStorage|sessionStorage|indexedDB)"
    r"|\bimport\s*\(|\bimport\s+[^;\n]*\bfrom\s+[\"']", re.I)
_NAV_JS = re.compile(r"\b(?:window|document|top|parent|self)\s*\.\s*location\s*=(?!=)|\blocation\s*\.\s*(?:href\s*=(?!=)|assign\s*\(|replace\s*\()", re.I)


def extract_document(text: str) -> str:
    """Strip markdown fences / chatter around the document."""
    t = (text or "").strip()
    m = _FENCE.search(t)
    if m and "<" in m.group(1):
        t = m.group(1).strip()
    i = re.search(r"<!doctype\s+html|<html\b", t, re.I)
    if i and i.start() > 0:
        t = t[i.start():]
    j = t.lower().rfind("</html>")
    if j != -1:
        t = t[: j + 7]
    return t.strip()


def problems(doc: str) -> list[str]:
    """Empty list = acceptable. Messages are written for the repair prompt."""
    out: list[str] = []
    low = doc.lower()
    if len(doc.encode("utf-8")) > MAX_HTML_BYTES:
        out.append(f"the document is larger than {MAX_HTML_BYTES // 1024} KB; make it much smaller")
    if len(doc) < MIN_HTML_CHARS:
        out.append("the document is nearly empty")
    if not re.match(r"\s*<!doctype\s+html", doc, re.I):
        out.append("it must start with <!DOCTYPE html>")
    if "</html>" not in low or "<body" not in low or "</body>" not in low:
        out.append("the document is incomplete (needs <body> ... </body></html>); it may have been cut off, so write less code")
    if low.count("<script") != low.count("</script"):
        out.append("a <script> block is not closed")
    m = _URLISH_ATTR.search(doc)
    if m:
        out.append(f"external or scripted reference in an attribute: {m.group(2)[:60]} (use only inline resources, data: URIs or #anchors)")
    if _CSS_URL.search(doc) or _CSS_IMPORT.search(doc):
        out.append("CSS must not use remote url(...) or @import")
    if _BAD_TAGS.search(doc):
        out.append("do not use <iframe>, <object>, <embed>, <base>, <link rel=stylesheet|preload|...> or meta refresh")
    if _SCRIPT_SRC.search(doc):
        out.append("do not use <script src=...>; put all code inline")
    if _NET_JS.search(doc):
        out.append("no network, storage or popup APIs (fetch, XHR, WebSocket, localStorage, import(), window.open, cookies); use window.frizz.save/load")
    if _NAV_JS.search(doc):
        out.append("do not navigate (location=...); use window.frizz.close()")
    return out


def title_and_emoji(doc: str, fallback_title: str) -> tuple[str, str]:
    m = re.search(r"<title[^>]*>(.*?)</title>", doc, re.I | re.S)
    title = htmllib.unescape(re.sub(r"\s+", " ", m.group(1))).strip()[:60] if m else ""
    e = re.search(r"""<meta\s+name\s*=\s*["']emoji["']\s+content\s*=\s*["']([^"']{1,8})["']""", doc, re.I)
    emoji = e.group(1).strip() if e else ""
    return title or fallback_title[:60] or "App", emoji or "✨"
