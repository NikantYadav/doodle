"""display tool: allowlist sanitiser (bypass attempts), limits, wrapper, theme marker, guest use."""
import json
import re
from html.parser import HTMLParser

import pytest

from conftest import HEADERS
from plugins.display import sanitize, style

G = {**HEADERS, "X-Frizz-Guest": "1"}


class Audit(HTMLParser):
    """Independent re-parse of the OUTPUT: only allowlisted tags/attributes, no event handler, no external reference."""

    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.tags, self.attrs, self.css = [], [], []
        self._style = False

    def handle_starttag(self, tag, attrs):
        self.tags.append(tag)
        self._style = tag == "style"
        self.attrs += [(tag, k, v or "") for k, v in attrs]

    def handle_endtag(self, tag):
        self._style = False

    def handle_data(self, d):
        if self._style:
            self.css.append(d)


def audit(frag):
    a = Audit()
    a.feed(frag)
    low = {t.lower() for t in sanitize.HTML_TAGS | set(sanitize.SVG_TAGS) | {"style", "title"}}
    assert {t.lower() for t in a.tags} <= low, a.tags
    for tag, k, v in a.attrs:
        assert not k.lower().startswith("on"), (tag, k)
        assert k.lower() not in ("srcdoc", "formaction", "action", "background", "poster", "ping", "srcset"), k
        if k.lower() in ("href", "xlink:href"):
            assert tag == "use" and v.startswith("#"), (tag, k, v)
        if k.lower() == "src":
            assert tag == "img" and v.lower().startswith("data:image/"), (tag, v)
        if k == "style":
            a.css.append(v)
    blob = " ".join(a.css) + " " + " ".join(v for _, _, v in a.attrs)
    assert not re.search(r"@import|expression|javascript|vbscript|behavior|binding|image-set|\\", blob, re.I), blob
    assert not re.search(r"url\((?!\s*['\"]?#)", blob, re.I), blob
    assert "<" not in " ".join(a.css)
    assert not re.search(r"<\s*/?\s*(script|iframe|object|embed|foreignobject|form|input|button|link|meta|base|image)\b", frag, re.I)
    return a


def clean(src):
    out = sanitize.sanitize_fragment(src)
    audit(out)
    return out


# ----------------------------------------------------------------------------- sanitiser
@pytest.mark.parametrize("src", [
    "<script>alert(1)</script>", "<SCRIPT SRC=//evil/x.js></SCRIPT>", "<scr<script>ipt>alert(1)</scr</script>ipt>",
    "<svg><script>alert(1)</script></svg>", "<svg/onload=alert(1)>", "<img src=x onerror=alert(1)>", "<div onclick='x()' onmouseover=y()>t</div>",
    "<body onload=alert(1)>t</body>", "<a href='javascript:alert(1)'>x</a>", "<a href=' jav&#x61;script:alert(1)'>x</a>",
    "<a href='data:text/html,<script>alert(1)</script>'>x</a>", "<iframe src=//evil></iframe>", "<iframe srcdoc='<script>x</script>'></iframe>",
    "<object data=x></object><embed src=x>", "<form action=//evil><input name=a><button formaction=//evil>go</button></form>",
    "<meta http-equiv=refresh content='0;url=//evil'>", "<link rel=stylesheet href=//evil/x.css>", "<base href=//evil/>",
    "<math><mi xlink:href=javascript:alert(1)>x</mi></math>", "<template><script>x</script></template>", "<noscript><img src=x onerror=y></noscript>",
    "<video src=x onerror=y></video><audio src=x></audio>", "<xmp><script>alert(1)</script></xmp>", "<![CDATA[<script>x</script>]]>",
    "<!--<script>alert(1)</script>-->", "<textarea><script>alert(1)</script></textarea>", "<select><option onclick=x>a</option></select>",
])
def test_html_vectors_leave_nothing_active(src):
    out = clean(src)                      # audit() inside clean() is the assertion: only allowlisted tags/attributes remain
    assert "<script" not in out.lower()


@pytest.mark.parametrize("src", [
    "<svg><foreignObject><div onclick=x>hi</div><script>x</script></foreignObject></svg>",
    "<svg><use href='https://evil/x.svg#a'/></svg>", "<svg><use xlink:href='data:image/svg+xml,<svg/>'/></svg>",
    "<svg><use href='javascript:alert(1)'/></svg>", "<svg><a xlink:href='javascript:alert(1)'><text>x</text></a></svg>",
    "<svg><animate attributeName='href' to='javascript:alert(1)'/></svg>", "<svg><animate attributeName='xlink:href' values='javascript:x'/></svg>",
    "<svg><set attributeName='onload' to='alert(1)'/></svg>", "<svg><set attributeName=href to=javascript:alert(1) /></svg>",
    "<svg><animateMotion><mpath href='#p'/></animateMotion></svg>", "<svg><image href='https://evil/x.png'/></svg>",
    "<svg><image xlink:href='javascript:alert(1)'/></svg>", "<svg><filter><feImage href='https://evil/x'/></filter></svg>",
    "<svg><style>@import url(//evil/x.css);</style></svg>", "<svg><circle style='fill:url(https://evil/x#a)'/></svg>",
    "<svg><circle fill='url(https://evil/x#a)'/></svg>", "<svg><switch><foreignObject/></switch></svg>",
    "<svg><title><script>alert(1)</script></title></svg>", "<svg><desc><![CDATA[<script>x</script>]]></desc></svg>",
])
def test_svg_vectors(src):
    out = clean(src)
    assert "foreignObject" not in out and "evil" not in out and "<image" not in out and "<feImage" not in out


@pytest.mark.parametrize("css", [
    "@import url(//evil/x.css);", "@import '//evil/x.css';", "body{background:url(https://evil/x.png)}", "body{background:url( 'https://evil/x' )}",
    "body{background:UrL(//evil/x)}", "body{background:u\\72l(//evil/x)}", "body{background:\\75 rl(//evil/x)}", "body{background:\\000075rl(//evil/x)}",
    "p{width:expression(alert(1))}", "p{behavior:url(x.htc)}", "p{-moz-binding:url(//evil/x)}", "p{background:image-set('//evil/x' 1x)}",
    "p{background:url(javascript:alert(1))}", "p{list-style:url(data:image/svg+xml,<svg onload=x>)}", "p{cursor:url(//evil/c.cur),auto}",
    "p{content:url(//evil/x)}", "@font-face{font-family:x;src:url(//evil/f.woff)}", "p{background:url(&#x2f;&#x2f;evil)}",
    "p/*x*/{background:u/**/rl(//evil/x)}", "p{background:url(x}) ;color:red}", "</style><script>alert(1)</script><style>",
    "p{color:red;}/*</style><script>alert(1)</script>*/", "@media all{p{background:url(//evil/x)}}", "@keyframes a{to{background:url(//evil)}}",
    "p{background:url(//evil/x)", "p{color:red;background:url(//evil/x)",
])
def test_css_vectors(css):
    out = clean(f"<style>{css}</style><p style=\"{css.replace(chr(34), '')}\">x</p>")
    assert "@import" not in out and not re.search(r"url\((?!#)", out, re.I)
    if "/**/" not in css:
        assert "evil" not in out        # (a comment between two letters just makes two harmless tokens, `u rl(`)


def test_good_css_survives_and_is_rebuilt():
    out = clean("<style>/*c*/.a, h1 > b {color:#123; margin: 0 auto;} @media (max-width:600px){.a{display:none}} "
                "@keyframes k{from{opacity:0}to{opacity:1}} .x{animation:k 2s infinite;fill:url(#g);--n:3}</style>")
    assert ".a, h1 > b{color:#123;margin:0 auto}" in out and "@media (max-width:600px){.a{display:none}}" in out
    assert "@keyframes k{from{opacity:0}to{opacity:1}}" in out and "fill:url(#g)" in out and "--n:3" in out


def test_good_svg_survives_with_camel_case():
    out = clean('<svg viewBox="0 0 100 50" width="300"><defs><linearGradient id="g"><stop offset="0" stop-color="#fff"/></linearGradient></defs>'
                '<g transform="translate(5,5)"><circle cx="10" cy="10" r="5" class="f1" fill="url(#g)"><animate attributeName="r" values="5;9;5" '
                'dur="2s" repeatCount="indefinite"/></circle><text x="1" y="2" class="t-mid">Hi &amp; bye</text></g><use href="#g"/></svg>')
    for frag in ['viewBox="0 0 100 50"', "<linearGradient", 'attributeName="r"', 'repeatCount="indefinite"', 'fill="url(#g)"', "Hi &amp; bye", 'href="#g"']:
        assert frag in out, frag


def test_images_only_as_small_data_uris():
    ok = "data:image/png;base64,iVBORw0KGgo="
    assert f'src="{ok}"' in clean(f'<img src="{ok}" alt="x">')
    out = clean('<img src="https://evil/x.png"><img src="//evil/x"><img src="data:image/svg+xml;base64,PHN2Zy8+"><img src="data:text/html;base64,AAA">')
    assert "src=" not in out
    big = "data:image/png;base64," + "A" * 70000
    assert "src=" not in sanitize.sanitize_fragment(f'<img src="{big}">') if len(big) < sanitize.MAX_INPUT else True


def test_malformed_markup_is_balanced_and_safe():
    out = clean("<div><p>one<b>two<i>three</div></span></p><svg><g><circle><table><tr><td>x")
    assert out.count("<div>") == out.count("</div>") and out.count("<svg>") == out.count("</svg>") and out.count("<table>") == out.count("</table>")
    assert clean("<<<>>>&&&<p/><div/>text</p></div></a>").count("text") == 1
    assert "\x00" not in clean("a\x00b<p\x00 onclick=x>")
    assert clean("<style>p{color:red") in ("", "<style>p{color:red}</style>")   # html.parser version dependent; both are safe
    assert clean("<p title='\"><script>alert(1)</script>'>x</p>") == "<p>x</p>"


def test_wrappers_are_unwrapped_and_attrs_checked():
    assert clean("<a href='https://x'><span class='k' data-x=1 onclick=y>link text</span></a>") == '<span class="k">link text</span>'
    assert clean("<p class='a\"><x'>t</p>") == "<p>t</p>"
    assert clean("<div id='ok-1' role='img' aria-label='A chart'>x</div>") == '<div id="ok-1" role="img" aria-label="A chart">x</div>'


def test_limits():
    with pytest.raises(ValueError):
        sanitize.sanitize_fragment("a" * (sanitize.MAX_INPUT + 1))
    deep = "<div>" * 500 + "x" + "</div>" * 500
    out = clean(deep)
    assert out.count("<div>") <= sanitize.MAX_DEPTH and "x" in out
    many = "<b>a</b>" * 4900
    assert clean(many).count("<b>") <= sanitize.MAX_ELEMENTS
    css = "".join(f".c{i}{{color:red}}" for i in range(1000))
    assert clean(f"<style>{css}</style><p>x</p>").count("{color:red}") <= sanitize.MAX_CSS_RULES


# ----------------------------------------------------------------------------- wrapper
def test_document_wrapper_theme_marker_and_csp():
    doc = style.document("Solar <system>", "<h1>x</h1>")
    assert doc.startswith('<!DOCTYPE html><html data-theme="auto"')
    assert doc.count('data-theme="auto"') == 1 and "&lt;system&gt;" in doc
    assert "default-src 'none'; style-src 'unsafe-inline'; img-src data:" in doc
    audit(re.search(r"<main>(.*)</main>", doc, re.S).group(1))
    css = style.CSS
    assert "gradient(" not in css and "box-shadow" not in css and "text-shadow" not in css and "blur(" not in css and "url(" not in css
    assert "[data-theme=dark]" in css and "prefers-color-scheme:dark" in css and "@import" not in css
    for helper in (".big", ".cols", ".fig", ".center", ".card", ".f1", ".s1", ".fill-accent"):
        assert helper in css
    # no purple/violet hues anywhere in the palette
    for hexv in re.findall(r"#([0-9a-fA-F]{6})\b", css):
        r, g, b = (int(hexv[i:i + 2], 16) for i in (0, 2, 4))
        assert not (b > r + 25 and b > g + 25 and r > g + 25), hexv


# ----------------------------------------------------------------------------- tool
def show(client, headers=HEADERS, **a):
    return client.post("/api/tools/display", headers=headers, json={"args": a}).json()


def test_tool_returns_complete_document_card(client):
    j = show(client, title="Solar system", html="<h1>Planets</h1><svg viewBox='0 0 10 10'><circle cx=5 cy=5 r=2 class=f1 /></svg><script>x()</script>")
    assert j["result"] == {"shown": "Solar system"}
    ui = j["ui"]
    assert ui["type"] == "display" and ui["title"] == "Solar system"
    assert ui["html"].startswith('<!DOCTYPE html><html data-theme="auto"') and "<script" not in ui["html"].split("</style>", 1)[1]
    body = ui["html"].split("<main>")[1]
    assert "<circle" in body and "x()" not in body and "<script" not in body


@pytest.mark.parametrize("html", ["", "   ", None, "<script>1</script>", "<p> </p>", "<style>p{color:red}</style>", "<iframe src=x></iframe>"])
def test_empty_or_all_stripped_is_an_error_for_the_model(client, html):
    j = show(client, title="t", html=html)
    assert "error" in j and "ui" not in j


def test_oversized_is_an_error_and_title_is_clamped(client):
    j = show(client, title="t", html="<p>" + "a" * 41000 + "</p>")
    assert "40 KB" in j["error"]
    j = show(client, title="x" * 500, html="<p>ok</p>")
    assert len(j["result"]["shown"]) <= 120


def test_guest_may_use_display(client):
    j = show(client, headers=G, title="Hi", html="<p>hello</p>")
    assert j["ui"]["type"] == "display"
    import registry
    assert "display" in registry.get_registry().tool_targets(True)


def test_cols_n_classes_work_without_cols():
    """Real Live run: the model wrote class="cols-4" alone and got a single column."""
    assert re.search(r"\.cols,\.cols-2,\.cols-3,\.cols-4\{display:grid", style.CSS)


def test_glow_and_blur_properties_are_dropped():
    out = clean('<div style="color:red;filter:drop-shadow(0 0 9px #f80);box-shadow:0 0 9px red">x</div><style>p{text-shadow:0 0 5px red;color:blue}</style>')
    assert "shadow" not in out and "filter" not in out and "color:red" in out and "color:blue" in out
