"""Allowlist sanitiser for the `display` tool: HTML + inline SVG + CSS, rebuilt from a parsed tree.

Nothing is "stripped with regexes": the fragment is tokenised by html.parser, every element and attribute is checked against an
allowlist, and the output is re-serialised from scratch (own escaping), so what the tablet parses is exactly what was approved.
CSS (`<style>` and `style=""`) goes through a small tokenising parser (strings, parentheses and comments aware) and is rebuilt too.
Anything unknown is dropped; dangerous elements are dropped WITH their content; unknown harmless wrappers (a, form, button...) are
unwrapped (their text stays). JavaScript never runs on the tablet anyway (JS off, CSP, no network); this is the second wall.
"""
from __future__ import annotations

import html as _html
import re
from html.parser import HTMLParser

MAX_INPUT = 40_000          # contract: hard limit 40 KB
MAX_OUTPUT = 90_000
MAX_ELEMENTS = 4000
MAX_DEPTH = 40
MAX_CSS_RULES = 400
MAX_DECLS = 4000
MAX_IMG_DATA = 60_000

HTML_TAGS = {
    "div", "span", "p", "br", "hr", "h1", "h2", "h3", "h4", "h5", "h6", "ul", "ol", "li", "dl", "dt", "dd", "table", "thead", "tbody",
    "tfoot", "tr", "th", "td", "caption", "colgroup", "col", "strong", "b", "em", "i", "u", "s", "small", "sub", "sup", "mark", "code",
    "pre", "kbd", "samp", "var", "blockquote", "cite", "q", "abbr", "figure", "figcaption", "section", "article", "header", "footer",
    "nav", "aside", "main", "details", "summary", "time", "data", "meter", "progress", "wbr", "bdi", "del", "ins", "dfn", "img",
}
VOID = {"br", "hr", "wbr", "col", "img"}
# SVG tag names are case-sensitive in the output; html.parser lowercases them, so keep the canonical spelling here.
SVG_TAGS = {t.lower(): t for t in (
    "svg", "g", "defs", "symbol", "use", "path", "rect", "circle", "ellipse", "line", "polyline", "polygon", "text", "tspan", "title",
    "desc", "linearGradient", "radialGradient", "stop", "clipPath", "mask", "marker", "pattern", "animate", "animateTransform",
    "animateMotion", "set")}
# dropped together with everything inside them
DROP_WITH_CONTENT = {
    "script", "iframe", "frame", "frameset", "object", "embed", "applet", "template", "noscript", "noembed", "noframes", "xmp",
    "plaintext", "textarea", "select", "option", "optgroup", "datalist", "math", "foreignobject", "audio", "video", "canvas", "head",
    "meta", "link", "base", "svg:image", "image", "feimage", "filter", "mpath", "style_unsafe", "portal", "dialog", "slot", "iframe",
    "input", "button", "form", "keygen", "param", "source", "track", "map", "area", "picture", "fencedframe",
}

GLOBAL_ATTRS = {"class", "id", "title", "lang", "dir", "role", "aria-label", "aria-hidden", "aria-describedby", "aria-labelledby", "style"}
HTML_ATTRS = {
    "colspan", "rowspan", "scope", "start", "reversed", "value", "max", "min", "low", "high", "optimum", "datetime", "open", "alt",
    "width", "height", "src", "span", "cite", "type",
}
PRESENTATION = {
    "fill", "stroke", "stroke-width", "stroke-linecap", "stroke-linejoin", "stroke-dasharray", "stroke-dashoffset", "stroke-opacity",
    "stroke-miterlimit", "fill-opacity", "fill-rule", "clip-rule", "opacity", "transform", "text-anchor", "dominant-baseline",
    "font-size", "font-family", "font-weight", "font-style", "letter-spacing", "clip-path", "mask", "marker-start", "marker-mid",
    "marker-end", "stop-color", "stop-opacity", "vector-effect", "paint-order", "visibility", "display", "alignment-baseline",
    "text-decoration", "color", "transform-origin", "transform-box", "shape-rendering", "text-rendering",
}
SVG_GEOMETRY = {
    "viewbox", "preserveaspectratio", "x", "y", "cx", "cy", "r", "rx", "ry", "x1", "y1", "x2", "y2", "d", "points", "offset",
    "gradientunits", "gradienttransform", "patternunits", "patterntransform", "patterncontentunits", "markerwidth", "markerheight",
    "refx", "refy", "orient", "markerunits", "pathlength", "dx", "dy", "rotate", "textlength", "lengthadjust", "fx", "fy",
    "spreadmethod", "clippathunits", "maskunits", "maskcontentunits", "width", "height", "zoomandpan", "xml:space",
}
ANIM_ATTRS = {"attributename", "values", "from", "to", "by", "dur", "begin", "end", "repeatcount", "repeatdur", "keytimes", "keysplines",
              "calcmode", "additive", "accumulate", "path", "type", "fill", "min", "max", "restart", "keypoints"}
# attributeName of an animation may only target plain presentation/geometry attributes, never href/style/on*
ANIM_TARGETS = {a.lower() for a in PRESENTATION | {"cx", "cy", "r", "rx", "ry", "x", "y", "x1", "x2", "y1", "y2", "d", "points",
                                                  "width", "height", "offset", "dx", "dy", "rotate", "viewbox", "stroke-dashoffset"}}
CANON_ATTR = {"viewbox": "viewBox", "preserveaspectratio": "preserveAspectRatio", "gradientunits": "gradientUnits",
              "gradienttransform": "gradientTransform", "patternunits": "patternUnits", "patterntransform": "patternTransform",
              "patterncontentunits": "patternContentUnits", "markerwidth": "markerWidth", "markerheight": "markerHeight",
              "refx": "refX", "refy": "refY", "markerunits": "markerUnits", "pathlength": "pathLength", "textlength": "textLength",
              "lengthadjust": "lengthAdjust", "spreadmethod": "spreadMethod", "clippathunits": "clipPathUnits",
              "maskunits": "maskUnits", "maskcontentunits": "maskContentUnits", "zoomandpan": "zoomAndPan", "attributename": "attributeName",
              "repeatcount": "repeatCount", "repeatdur": "repeatDur", "keytimes": "keyTimes", "keysplines": "keySplines",
              "calcmode": "calcMode", "keypoints": "keyPoints"}

_FRAG = re.compile(r"#[A-Za-z0-9_\-:.]{1,64}")
_URL_FRAG = re.compile(r"url\(\s*(['\"]?)#[A-Za-z0-9_\-:.]{1,64}\1\s*\)", re.I)
_DATA_IMG = re.compile(r"data:image/(?:png|jpeg|jpg|gif|webp);base64,[A-Za-z0-9+/=\s]+\Z", re.I)
_IDENT = re.compile(r"[A-Za-z0-9_\- :.]{0,200}\Z")
_PROP = re.compile(r"(?:--[a-z0-9_-]{1,60}|-?[a-z][a-z0-9-]{0,60})\Z")
_SELECTOR_OK = re.compile(r"[A-Za-z0-9_\-#.:,>+~*()\[\]=\"'^$|\s%]+\Z")
_BAD_VALUE = re.compile(r"expression|javascript|vbscript|livescript|behaviou?r|binding|@import|image-set|image\(|src\(|attr\(|element\(|"
                        r"cross-fade|paint\(|-moz-document|data:|!important\s*\w", re.I)
_BAD_ATTR = re.compile(r"javascript|vbscript|livescript|data:|expression", re.I)
_CTRL = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]")
_DENY_PROPS = {"behavior", "-moz-binding", "binding", "-ms-behavior", "filter", "backdrop-filter", "box-shadow", "text-shadow"}  # last four: house style, no glow/blur
_OK_AT = {"media", "keyframes", "-webkit-keyframes", "supports"}
_GOOD_MEDIA = re.compile(r"[A-Za-z0-9_\-:.,()\s%/>=]*\Z")


# --------------------------------------------------------------------------------------------------------------------- CSS
def _squash(s: str) -> str:
    """Remove comments (CSS has no nesting of them). An unterminated comment swallows the rest, like a browser would."""
    out, i, n = [], 0, len(s)
    while i < n:
        if s.startswith("/*", i):
            j = s.find("*/", i + 2)
            if j < 0:
                break
            out.append(" ")
            i = j + 2
        else:
            out.append(s[i])
            i += 1
    return "".join(out)


def _split_top(s: str, sep: str) -> list[str]:
    """Split on `sep` outside strings and parentheses/brackets."""
    parts, cur, depth, q, i = [], [], 0, "", 0
    while i < len(s):
        c = s[i]
        if q:
            cur.append(c)
            if c == q:
                q = ""
        elif c in "\"'":
            q = c
            cur.append(c)
        elif c in "([":
            depth += 1
            cur.append(c)
        elif c in ")]":
            depth = max(0, depth - 1)
            cur.append(c)
        elif c == sep and depth == 0:
            parts.append("".join(cur))
            cur = []
        else:
            cur.append(c)
        i += 1
    parts.append("".join(cur))
    return parts


def safe_value(v: str) -> bool:
    """A CSS value / presentation attribute is acceptable when it can fetch nothing and cannot hide code."""
    if not v or len(v) > 1500 or "\\" in v or "<" in v or "\x00" in v or _CTRL.search(v):
        return False
    if _BAD_VALUE.search(v):
        return False
    rest = _URL_FRAG.sub("", v)
    if re.search(r"url\s*\(", rest, re.I):
        return False
    # unbalanced quotes / parentheses could swallow what follows in the rebuilt stylesheet
    depth, q = 0, ""
    for c in v:
        if q:
            if c == q:
                q = ""
        elif c in "\"'":
            q = c
        elif c == "(":
            depth += 1
        elif c == ")":
            depth -= 1
            if depth < 0:
                return False
    return depth == 0 and not q and "{" not in v and "}" not in v and ";" not in v


def _decls(body: str, budget: list) -> list[str]:
    out = []
    for d in _split_top(body, ";"):
        if ":" not in d:
            continue
        name, _, val = d.partition(":")
        name, val = name.strip().lower(), val.strip()
        if not _PROP.match(name) or name in _DENY_PROPS or not safe_value(val):
            continue
        budget[0] -= 1
        if budget[0] < 0:
            break
        out.append(f"{name}:{val}")
    return out


def _blocks(css: str):
    """Yield (prelude, body) for top-level `prelude{body}` and (prelude, None) for `@rule ...;` statements."""
    i, n = 0, len(css)
    while i < n:
        while i < n and css[i] in " \t\r\n\f;":
            i += 1
        if i >= n:
            return
        j, depth, q = i, 0, ""
        start_body = -1
        while j < n:
            c = css[j]
            if q:
                if c == q:
                    q = ""
            elif c in "\"'":
                q = c
            elif c in "([":
                depth += 1
            elif c in ")]":
                depth = max(0, depth - 1)
            elif c == "{" and depth == 0:
                start_body = j
                break
            elif c == ";" and depth == 0:
                break
            j += 1
        if start_body < 0:
            yield css[i:j].strip(), None
            i = j + 1
            continue
        k, d2, q = start_body + 1, 1, ""
        while k < n and d2:
            c = css[k]
            if q:
                if c == q:
                    q = ""
            elif c in "\"'":
                q = c
            elif c == "{":
                d2 += 1
            elif c == "}":
                d2 -= 1
            k += 1
        yield css[i:start_body].strip(), css[start_body + 1:k - 1 if d2 == 0 else k]
        i = k


def sanitize_css(css: str, budget: list | None = None, depth: int = 0) -> str:
    budget = budget if budget is not None else [MAX_DECLS, MAX_CSS_RULES]
    css = _squash(css).replace("<!--", " ").replace("-->", " ")
    out: list[str] = []
    for prelude, body in _blocks(css):
        if body is None or not prelude:
            continue                                   # @import, @charset, @namespace ... and stray text
        if prelude.startswith("@"):
            m = re.match(r"@([A-Za-z-]+)\s*(.*)\Z", prelude, re.S)
            if not m or m.group(1).lower() not in _OK_AT or depth >= 2:
                continue                               # @font-face, @page, @property ... dropped with their block
            kind, arg = m.group(1).lower(), m.group(2).strip()
            if kind in ("keyframes", "-webkit-keyframes"):
                good = bool(re.fullmatch(r"[A-Za-z0-9_-]{1,40}", arg))
            else:
                good = bool(_GOOD_MEDIA.match(arg)) and not _BAD_VALUE.search(arg) and "\\" not in arg and "url(" not in arg.lower()
            if not good:
                continue
            inner = sanitize_css(body, budget, depth + 1)
            if inner:
                out.append(f"@{kind} {arg}{{{inner}}}")
            continue
        if budget[1] <= 0:
            break
        if "\\" in prelude or not _SELECTOR_OK.match(prelude) or len(prelude) > 300:
            continue
        ds = _decls(body, budget)
        if ds:
            budget[1] -= 1
            sel = re.sub(r"\s+", " ", prelude)
            out.append(sel + "{" + ";".join(ds) + "}")
    return "".join(out).replace("<", "")


def sanitize_style_attr(v: str) -> str:
    return ";".join(_decls(_squash(v), [200]))


# --------------------------------------------------------------------------------------------------------------------- HTML
def _clean_attr_value(v: str) -> bool:
    return (len(v) <= 8000 and "<" not in v and ">" not in v and "\\" not in v and not _CTRL.search(v)
            and not _BAD_ATTR.search(re.sub(r"[\s\x00-\x20]+", "", v)))


class _Builder(HTMLParser):
    def __init__(self):
        super().__init__(convert_charrefs=True)
        self.out: list[str] = []
        self.stack: list[tuple[str, str]] = []        # (source tag, emitted tag or "" for unwrapped)
        self.skip = 0                                 # >0: inside an element dropped with its content
        self.skip_tag = ""
        self.in_style = False
        self.style_buf: list[str] = []
        self.svg_depth = 0
        self.elements = 0
        self.css_budget = [MAX_DECLS, MAX_CSS_RULES]
        self.notes: set[str] = set()

    # -- helpers
    def _attrs(self, tag: str, attrs, in_svg: bool) -> str:
        parts = []
        seen = set()
        for k, v in attrs:
            k = k.lower()
            v = "" if v is None else v
            if k in seen:
                continue
            ok = False
            if k in GLOBAL_ATTRS:
                if k == "style":
                    v = sanitize_style_attr(v)
                    ok = bool(v)
                elif k in ("class", "id", "aria-describedby", "aria-labelledby"):
                    ok = bool(_IDENT.match(v))
                else:
                    ok = _clean_attr_value(v) and len(v) <= 300
            elif in_svg:
                if k in PRESENTATION:
                    ok = safe_value(v)
                elif k in SVG_GEOMETRY:
                    ok = _clean_attr_value(v)
                elif k in ("href", "xlink:href"):
                    ok = tag == "use" and bool(_FRAG.fullmatch(v.strip()))
                    v = v.strip()
                elif k in ANIM_ATTRS and tag in ("animate", "animatetransform", "animatemotion", "set"):
                    if k == "attributename":
                        ok = v.strip().lower() in ANIM_TARGETS
                    else:
                        ok = _clean_attr_value(v) and not re.search(r"url\s*\(", v, re.I)
                elif k == "points" or k == "d":
                    ok = _clean_attr_value(v)
            else:
                if k == "src" and tag == "img":
                    ok = bool(_DATA_IMG.match(v.strip())) and len(v) <= MAX_IMG_DATA
                    v = re.sub(r"\s+", "", v)
                elif k in HTML_ATTRS and k != "src":
                    ok = _clean_attr_value(v) and len(v) <= 300
            if ok:
                seen.add(k)
                name = CANON_ATTR.get(k, k)
                parts.append(f' {name}="{_html.escape(v, quote=True)}"')
        return "".join(parts)

    def _open(self, tag: str, attrs, selfclose: bool):
        if self.skip:
            if not selfclose and tag == self.skip_tag:
                self.skip += 1
            return
        in_svg = self.svg_depth > 0 or tag == "svg"
        if tag in DROP_WITH_CONTENT or (tag == "title" and not in_svg):
            if not selfclose and tag not in VOID:
                self.skip, self.skip_tag = 1, tag
            return
        if tag == "style":
            self.in_style, self.style_buf = True, []
            self.stack.append(("style", "style"))
            return
        name = None
        if in_svg and tag in SVG_TAGS:
            name = SVG_TAGS[tag]
        elif not in_svg and tag in HTML_TAGS:
            name = tag
        elif tag == "svg":
            name = "svg"
        if name is None or len(self.stack) >= MAX_DEPTH or self.elements >= MAX_ELEMENTS:
            if not selfclose:
                self.stack.append((tag, ""))           # unknown wrapper: children survive, tag does not
            return
        self.elements += 1
        self.out.append(f"<{name}{self._attrs(tag if in_svg else name, attrs, in_svg)}>")
        if name in VOID:
            return
        if name == "svg":
            self.svg_depth += 1
        if selfclose:
            self._close(name)
            return
        self.stack.append((tag, name))

    def _close(self, name: str):
        self.out.append(f"</{name}>")
        if name == "svg":
            self.svg_depth = max(0, self.svg_depth - 1)

    # -- parser callbacks
    def handle_starttag(self, tag, attrs):
        self._open(tag.lower(), attrs, False)

    def handle_startendtag(self, tag, attrs):
        t = tag.lower()
        if t in DROP_WITH_CONTENT or t == "style":
            return
        self._open(t, attrs, True)

    def handle_endtag(self, tag):
        tag = tag.lower()
        if self.skip:
            if tag == self.skip_tag:
                self.skip -= 1
            return
        if tag in VOID:
            return
        for i in range(len(self.stack) - 1, -1, -1):
            if self.stack[i][0] == tag:
                while len(self.stack) > i:
                    src, emitted = self.stack.pop()
                    if src == "style":
                        self._end_style()
                    elif emitted:
                        self._close(emitted)
                return
        # a stray end tag with no open element is ignored

    def _end_style(self):
        css = sanitize_css("".join(self.style_buf), self.css_budget)
        self.in_style = False
        if css:
            self.out.append(f"<style>{css}</style>")

    def handle_data(self, data):
        if self.skip:
            return
        if self.in_style:
            self.style_buf.append(data)
            return
        if "\x00" in data:
            data = data.replace("\x00", "")
        self.out.append(_html.escape(data, quote=False))

    def close_all(self):
        self.close()
        while self.stack:
            src, emitted = self.stack.pop()
            if src == "style":
                self._end_style()
            elif emitted:
                self._close(emitted)


def sanitize_fragment(src: str) -> str:
    """Return the safe, re-serialised fragment. Raises ValueError for input over the size limit."""
    if len(src.encode("utf-8", "replace")) > MAX_INPUT:
        raise ValueError(f"html is larger than {MAX_INPUT // 1000} KB")
    b = _Builder()
    try:
        b.feed(src)
        b.close_all()
    except Exception:  # noqa: BLE001  - html.parser is lenient, but never let a parser quirk turn into a 500
        raise ValueError("the html could not be parsed") from None
    out = "".join(b.out)
    if len(out) > MAX_OUTPUT:
        raise ValueError("the html is too large after cleaning")
    return out


def has_visible_content(fragment: str) -> bool:
    """False when cleaning left nothing to look at (only whitespace, empty tags or a stylesheet)."""
    body = re.sub(r"<style>.*?</style>", "", fragment, flags=re.S)
    return bool(re.search(r"[^\s<>/]", re.sub(r"<[^>]*>", "", body))) or bool(re.search(r"<(svg|img|hr|table|meter|progress)\b", body))
