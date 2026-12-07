import asyncio

import httpx
import pytest

import safefetch
import util

PUBLIC = "93.184.216.34"


@pytest.fixture(autouse=True)
def dns():
    table = {"example.com": [PUBLIC], "evil.example": ["10.0.0.5"], "mixed.example": [PUBLIC, "192.168.1.9"],
             "meta.example": ["169.254.169.254"], "loop.example": ["127.0.0.1"], "v6.example": ["::1"],
             "mapped.example": ["::ffff:127.0.0.1"], "cgnat.example": ["100.64.0.1"], "dec.example": ["127.0.0.1"],
             "other.example": ["8.8.8.8"]}

    async def resolver(host):
        return table[host]

    safefetch.set_resolver(resolver)
    yield table
    safefetch.set_resolver(None)


def serve(handler):
    util.set_transport(httpx.MockTransport(handler))


@pytest.mark.parametrize("url", [
    "http://example.com/", "ftp://example.com/", "https://user:pw@example.com/", "https://example.com:8443/",
    "https://localhost/", "https://foo.localhost/", "https://printer.local/", "https://metadata.internal/",
    "https://127.0.0.1/", "https://10.1.2.3/", "https://192.168.0.1/", "https://169.254.169.254/latest/meta-data",
    "https://[::1]/", "https://[::ffff:127.0.0.1]/", "https://[fe80::1]/", "https://0.0.0.0/", "https://100.64.0.1/",
    "https://2130706433/", "https://0x7f.1/", "https://017700000001/", "https://[64:ff9b::7f00:1]/", "https://[2002:7f00:1::]/",
    "https://evil.example/", "https://mixed.example/", "https://meta.example/", "https://loop.example/", "https://v6.example/",
    "https://mapped.example/", "https://cgnat.example/", "not a url", "https:///nohost",
])
async def test_rejects_unsafe_urls(url):
    serve(lambda r: pytest.fail("no request may be sent for an unsafe URL"))
    with pytest.raises((safefetch.UnsafeURL, safefetch.FetchError)):
        await safefetch.fetch(url)


async def test_public_fetch_is_pinned_to_the_validated_address():
    seen = {}

    def h(req):
        seen.update(url=str(req.url), host=req.headers["host"], sni=req.extensions.get("sni_hostname"))
        return httpx.Response(200, headers={"content-type": "text/html; charset=utf-8"}, text="<p>hi</p>")

    serve(h)
    r = await safefetch.fetch("https://example.com/a?b=1")
    assert r.body == b"<p>hi</p>" and r.status == 200 and r.content_type == "text/html"
    assert seen["url"] == f"https://{PUBLIC}/a?b=1" and seen["host"] == "example.com" and seen["sni"] == "example.com"


async def test_every_redirect_hop_is_revalidated(dns):
    for loc in ("https://evil.example/x", "http://example.com/x", "https://127.0.0.1/x", "https://169.254.169.254/",
                "//10.0.0.1/x"):
        serve(lambda r, loc=loc: httpx.Response(302, headers={"location": loc}))
        with pytest.raises((safefetch.UnsafeURL, safefetch.FetchError)):
            await safefetch.fetch("https://example.com/start")


async def test_redirect_to_public_host_works_and_loop_is_capped():
    def h(req):
        if req.headers["host"] == "example.com":
            return httpx.Response(301, headers={"location": "https://other.example/final"})
        return httpx.Response(200, headers={"content-type": "text/html"}, text="ok")

    serve(h)
    r = await safefetch.fetch("https://example.com/")
    assert r.url == "https://other.example/final" and r.body == b"ok"
    serve(lambda r: httpx.Response(302, headers={"location": "/again"}))
    with pytest.raises(safefetch.FetchError, match="redirects"):
        await safefetch.fetch("https://example.com/")


async def test_size_is_capped_on_decoded_bytes():
    serve(lambda r: httpx.Response(200, headers={"content-type": "text/html"}, content=b"x" * 50_000))
    r = await safefetch.fetch("https://example.com/", max_bytes=1000)
    assert len(r.body) == 1000 and r.truncated is True


async def test_rejects_binary_content_types():
    serve(lambda r: httpx.Response(200, headers={"content-type": "application/octet-stream"}, content=b"\x00"))
    with pytest.raises(safefetch.FetchError, match="not a web page"):
        await safefetch.fetch("https://example.com/")


async def test_overall_timeout():
    async def slow(req):
        await asyncio.sleep(2)
        return httpx.Response(200, headers={"content-type": "text/html"}, text="late")

    serve(slow)
    with pytest.raises(safefetch.FetchError, match="too long"):
        await safefetch.fetch("https://example.com/", timeout=0.2)


def test_is_public_ip():
    assert safefetch.is_public_ip("8.8.8.8") and safefetch.is_public_ip("2606:4700:4700::1111")
    for bad in ("127.0.0.1", "10.0.0.1", "172.16.5.5", "192.168.1.1", "169.254.1.1", "100.64.0.1", "224.0.0.1", "0.0.0.0",
                "::1", "fe80::1", "fc00::1", "::ffff:10.0.0.1"):
        assert not safefetch.is_public_ip(bad), bad
