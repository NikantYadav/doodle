"""SSRF-safe fetcher for URLs that come from the model or from the web (articles, feeds).

Rules, applied to the first URL AND to every redirect hop:
  * https only, port 443 only, no user:password@, no IP-literal tricks (decimal/octal/hex forms are normalised by `ipaddress`);
  * the host is resolved here and EVERY address must be public (no loopback, private, link-local, CGNAT, multicast, reserved,
    unspecified, IPv4-mapped/NAT64/6to4 forms of those);
  * the connection goes to the address we validated (pinned; Host header and TLS SNI/certificate check stay the real
    host), so DNS rebinding between check and connect cannot redirect us;
  * redirects are followed by hand (max 4); response size is capped on the DECODED bytes; one overall time limit;
  * only text-like content types; no cookies, no credentials, no proxies from the environment.
Tests inject a resolver with `set_resolver` and a transport through `util.set_transport`.
"""
from __future__ import annotations

import asyncio
import ipaddress
import re
from dataclasses import dataclass
from typing import Awaitable, Callable, Optional
from urllib.parse import urljoin, urlsplit

import httpx

import util

MAX_BYTES = 2_000_000
TOTAL_TIMEOUT_S = 15.0
MAX_REDIRECTS = 4
TEXT_TYPES = ("text/html", "application/xhtml+xml", "application/xml", "text/xml", "application/rss+xml",
              "application/atom+xml", "text/plain")
UA = "Mozilla/5.0 (compatible; FrizzHub/1.0; personal reader)"

_Resolver = Callable[[str], Awaitable[list]]
_RESOLVER: Optional[_Resolver] = None


class UnsafeURL(ValueError):
    """The URL (or a redirect hop) is not allowed. The message is safe to show the user."""


class FetchError(RuntimeError):
    pass


@dataclass
class Fetched:
    url: str
    status: int
    content_type: str
    body: bytes
    truncated: bool


def set_resolver(fn: Optional[_Resolver]) -> None:
    global _RESOLVER
    _RESOLVER = fn


async def _resolve(host: str) -> list[str]:
    if _RESOLVER is not None:
        return list(await _RESOLVER(host))
    infos = await asyncio.get_running_loop().getaddrinfo(host, 443, type=0, proto=0)
    return list(dict.fromkeys(i[4][0] for i in infos))


def is_public_ip(addr) -> bool:
    ip = ipaddress.ip_address(addr) if not isinstance(addr, (ipaddress.IPv4Address, ipaddress.IPv6Address)) else addr
    if isinstance(ip, ipaddress.IPv6Address):
        if ip.ipv4_mapped:
            return is_public_ip(ip.ipv4_mapped)
        if ip.sixtofour:
            return is_public_ip(ip.sixtofour)
        if ip in ipaddress.ip_network("64:ff9b::/96"):  # NAT64: the low 32 bits are an IPv4 address
            return is_public_ip(ipaddress.IPv4Address(int(ip) & 0xFFFFFFFF))
        if ip.teredo:
            return False
    return bool(ip.is_global) and not (ip.is_multicast or ip.is_loopback or ip.is_link_local or ip.is_private
                                       or ip.is_reserved or ip.is_unspecified)


async def check_url(url: str) -> tuple[str, list[str]]:
    """Validate `url`; returns (hostname, public addresses). Raises UnsafeURL."""
    try:
        p = urlsplit(url.strip())
        port = p.port
    except ValueError:
        raise UnsafeURL("that is not a valid web address") from None
    if p.scheme != "https":
        raise UnsafeURL("only https:// addresses are allowed")
    host = (p.hostname or "").rstrip(".").lower()
    if not host or p.username is not None or p.password is not None:
        raise UnsafeURL("that address is not allowed")
    if port not in (None, 443):
        raise UnsafeURL("only the standard https port is allowed")
    if host == "localhost" or host.endswith((".localhost", ".local", ".internal", ".lan", ".home.arpa")):
        raise UnsafeURL("that address is not public")
    if re.fullmatch(r"(0x[0-9a-f]+|\d+)(\.(0x[0-9a-f]+|\d+)){0,3}", host) and not re.fullmatch(r"\d{1,3}(\.\d{1,3}){3}", host):
        raise UnsafeURL("that address is not allowed")  # 2130706433, 0x7f.1, 017700000001 ...: legacy IPv4 spellings
    try:
        literal = ipaddress.ip_address(host.strip("[]"))
        addrs = [str(literal)]
    except ValueError:
        try:
            addrs = await _resolve(host)
        except Exception:  # noqa: BLE001
            raise FetchError("could not look up that site") from None
    if not addrs:
        raise FetchError("could not look up that site")
    for a in addrs:
        if not is_public_ip(a):
            raise UnsafeURL("that address is not public")
    return host, addrs


def _pinned(url: str, host: str, addr: str) -> str:
    p = urlsplit(url)
    ip = f"[{addr}]" if ":" in addr else addr
    return p._replace(netloc=ip).geturl()


async def fetch(url: str, *, max_bytes: int = MAX_BYTES, timeout: float = TOTAL_TIMEOUT_S,
                accept: str = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.5") -> Fetched:
    try:
        return await asyncio.wait_for(_fetch(url, max_bytes, accept), timeout)
    except asyncio.TimeoutError:
        raise FetchError("the site took too long to answer") from None


async def _fetch(url: str, max_bytes: int, accept: str) -> Fetched:
    cur = url
    for hop in range(MAX_REDIRECTS + 1):
        host, addrs = await check_url(cur)
        last: Optional[Exception] = None
        resp_info = None
        for addr in addrs[:3]:
            try:
                resp_info = await _get_once(_pinned(cur, host, addr), host, accept, max_bytes)
                break
            except (httpx.ConnectError, httpx.ConnectTimeout) as e:  # try the next validated address
                last = e
        if resp_info is None:
            raise FetchError("could not connect to that site") from last
        status, headers, body, truncated = resp_info
        if status in (301, 302, 303, 307, 308) and headers.get("location"):
            if hop == MAX_REDIRECTS:
                raise FetchError("too many redirects")
            cur = urljoin(cur, headers["location"])  # re-validated at the top of the loop
            continue
        ctype = (headers.get("content-type") or "").split(";")[0].strip().lower()
        if status < 400 and ctype and not ctype.startswith(TEXT_TYPES) and ctype not in TEXT_TYPES:
            raise FetchError(f"that address is not a web page or feed ({ctype})")
        return Fetched(cur, status, ctype, body, truncated)
    raise FetchError("too many redirects")


async def _get_once(pinned_url: str, host: str, accept: str, max_bytes: int):
    headers = {"Host": host, "User-Agent": UA, "Accept": accept, "Accept-Language": "en"}
    kw = {"follow_redirects": False, "timeout": httpx.Timeout(8.0, connect=5.0), "trust_env": False}
    async with util.http_client(**kw) as c:
        async with c.stream("GET", pinned_url, headers=headers, extensions={"sni_hostname": host}) as r:
            buf = bytearray()
            truncated = False
            if r.status_code < 300 or r.status_code >= 400:
                async for chunk in r.aiter_bytes():
                    buf += chunk
                    if len(buf) > max_bytes:
                        del buf[max_bytes:]
                        truncated = True
                        break
            return r.status_code, {k.lower(): v for k, v in r.headers.items()}, bytes(buf), truncated
