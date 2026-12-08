"""House stylesheet + page wrapper for `display`. Changing this changes every screen without a new APK.

Design: plain semantic HTML should already look finished on a 10-inch tablet read at arm's length: large type, generous space,
neutrals plus ONE accent (blue; no purple), flat colour, no gradients, no glow, no shadows. Both colour sets are CSS variables so
inline SVG can use them (classes .f1-.f6 / .s1-.s6 / .fill-* / .stroke-*, or style="fill:var(--accent)").
The tablet replaces data-theme="auto" with light or dark before loading; "auto" still follows prefers-color-scheme if it does not.
"""
from __future__ import annotations

import html as _html

CSP = "default-src 'none'; style-src 'unsafe-inline'; img-src data:"

CSS = """
:root,[data-theme=light]{--bg:#f6f5f1;--fg:#1d1d1b;--muted:#5d5c57;--line:#d8d6cf;--card:#ffffff;--accent:#0b5cad;--accent-soft:#dbe8f6;--on-accent:#ffffff;--good:#1b7a43;--warn:#b25e00;--bad:#b3261e;--c1:#0b5cad;--c2:#d9731a;--c3:#2a8a52;--c4:#c23b32;--c5:#0f8b8d;--c6:#6b6a64;color-scheme:light}
[data-theme=dark]{--bg:#141413;--fg:#efede6;--muted:#a5a39b;--line:#3a3935;--card:#1e1e1c;--accent:#6fb0f0;--accent-soft:#1f3347;--on-accent:#0b1620;--good:#5fc283;--warn:#f0a049;--bad:#f2837b;--c1:#6fb0f0;--c2:#f0a049;--c3:#5fc283;--c4:#f2837b;--c5:#52c2c4;--c6:#a5a39b;color-scheme:dark}
@media (prefers-color-scheme:dark){[data-theme=auto]{--bg:#141413;--fg:#efede6;--muted:#a5a39b;--line:#3a3935;--card:#1e1e1c;--accent:#6fb0f0;--accent-soft:#1f3347;--on-accent:#0b1620;--good:#5fc283;--warn:#f0a049;--bad:#f2837b;--c1:#6fb0f0;--c2:#f0a049;--c3:#5fc283;--c4:#f2837b;--c5:#52c2c4;--c6:#a5a39b;color-scheme:dark}}
*{box-sizing:border-box}
html{font-size:clamp(20px,3.1vmin,34px);-webkit-text-size-adjust:100%;background:var(--bg)}
body{margin:0;min-height:100vh;min-height:100dvh;padding:max(4vmin,1rem);background:var(--bg);color:var(--fg);font-family:system-ui,-apple-system,"Segoe UI",Roboto,"Noto Sans",sans-serif;font-size:1.1rem;line-height:1.45;overflow-wrap:anywhere;-webkit-font-smoothing:antialiased}
main{max-width:78rem;margin:0 auto;min-height:calc(100vh - 2*max(4vmin,1rem));min-height:calc(100dvh - 2*max(4vmin,1rem));display:flex;flex-direction:column}
main>:first-child{margin-top:auto}main>:last-child{margin-bottom:auto}
main>svg,main>.fig,main>.fig>svg{width:100%}main>svg{flex:1 1 auto;max-height:calc(100dvh - 2*max(4vmin,1rem));min-height:50dvh}
main>.card:only-child{background:none;border:0;padding:0;border-radius:0}
h1,h2,h3,h4,h5,h6{margin:1.1em 0 .4em;line-height:1.15;font-weight:700;letter-spacing:-.01em}
h1{font-size:2.5rem;margin-top:0}h2{font-size:1.9rem}h3{font-size:1.5rem}h4,h5,h6{font-size:1.15rem;color:var(--muted)}
p{margin:.6em 0;max-width:38em}
ul,ol{margin:.6em 0;padding-left:1.4em}li{margin:.3em 0}li::marker{color:var(--accent)}
dl{margin:.6em 0}dt{font-weight:700;margin-top:.7em}dd{margin:.1em 0 0;color:var(--muted)}
a{color:inherit;text-decoration:none}
strong,b{font-weight:700}small,.small{font-size:.8em;color:var(--muted)}
mark{background:var(--accent-soft);color:var(--fg);padding:.05em .25em;border-radius:.2em}
code,kbd,samp,pre{font-family:ui-monospace,"SFMono-Regular",Menlo,Consolas,monospace;font-size:.92em}
code,kbd{background:var(--card);border:1px solid var(--line);border-radius:.25em;padding:.05em .3em}
pre{background:var(--card);border:1px solid var(--line);border-radius:.4em;padding:.8em 1em;overflow:auto;white-space:pre-wrap}
blockquote{margin:.8em 0;padding:.1em 0 .1em 1em;border-left:.25em solid var(--accent);color:var(--muted)}
hr{border:0;border-top:1px solid var(--line);margin:1.2em 0}
table{width:100%;border-collapse:collapse;margin:.8em 0;font-variant-numeric:tabular-nums}
caption{text-align:left;color:var(--muted);padding-bottom:.4em}
th,td{text-align:left;padding:.55em .7em;border-bottom:1px solid var(--line);vertical-align:top}
th{font-size:.9em;color:var(--muted);border-bottom:2px solid var(--fg)}
td:last-child,th:last-child{text-align:left}
figure{margin:1em 0}figcaption{color:var(--muted);font-size:.85em;margin-top:.4em}
img,svg{max-width:100%;height:auto}svg{display:block}
svg text{fill:var(--fg);font-family:inherit}
details{border:1px solid var(--line);border-radius:.4em;padding:.5em .9em;margin:.6em 0;background:var(--card)}summary{font-weight:700}
progress,meter{width:100%;height:1rem;accent-color:var(--accent)}
.center{text-align:center}.center p{margin-left:auto;margin-right:auto}
.right{text-align:right}.muted{color:var(--muted)}.accent{color:var(--accent)}.good{color:var(--good)}.warn{color:var(--warn)}.bad{color:var(--bad)}
.big{display:block;font-size:clamp(4rem,20vmin,13rem);font-weight:800;line-height:1;letter-spacing:-.02em;font-variant-numeric:tabular-nums;margin:.1em 0}
.big small,.unit{font-size:.3em;font-weight:600;color:var(--muted);letter-spacing:0;margin-left:.2em}
.label{display:block;font-size:1.05rem;font-weight:600;color:var(--muted)}
.center>.big,main>.big,main>.stat>.big{font-size:clamp(6rem,36vmin,24rem)}
.center>.label,main>.stat>.label{font-size:clamp(1.3rem,4.5vmin,2.4rem);margin-top:.3em}
.stat{padding:.2em 0}
.cols,.cols-2,.cols-3,.cols-4{display:grid;gap:1.2rem;margin:1em 0}
.cols{grid-template-columns:repeat(auto-fit,minmax(15rem,1fr))}
.cols-2{grid-template-columns:repeat(2,minmax(0,1fr))}.cols-3{grid-template-columns:repeat(3,minmax(0,1fr))}.cols-4{grid-template-columns:repeat(4,minmax(0,1fr))}
@media (orientation:portrait){.cols-3,.cols-4{grid-template-columns:repeat(2,minmax(0,1fr))}}
@media (max-width:600px){.cols-2,.cols-3,.cols-4{grid-template-columns:minmax(0,1fr)}}
.row{display:flex;flex-wrap:wrap;gap:1rem;align-items:center}.row.between{justify-content:space-between}
.card{background:var(--card);border:1px solid var(--line);border-radius:.6rem;padding:1rem 1.2rem}.cols .big,.card .big,.cols .stat .big{font-size:clamp(3rem,11vmin,6rem)}.card>:first-child{margin-top:0}.card>:last-child{margin-bottom:0}
.fig{margin:1em auto;text-align:center}.fig svg,.fig img{margin:0 auto;width:100%;max-height:calc(100dvh - 2*max(4vmin,1rem))}
.tag{display:inline-block;border:1.5px solid var(--accent);color:var(--accent);border-radius:99px;padding:.05em .7em;font-size:.8em;font-weight:700}
.tag.solid{background:var(--accent);color:var(--on-accent)}
.bar{height:1rem;border-radius:99px;background:var(--line);overflow:hidden}.bar>i{display:block;height:100%;background:var(--accent);border-radius:99px}
.steps{counter-reset:s;list-style:none;padding:0}.steps>li{counter-increment:s;position:relative;padding-left:2.6rem;margin:.8em 0}
.steps>li::before{content:counter(s);position:absolute;left:0;top:0;width:1.9rem;height:1.9rem;border-radius:50%;background:var(--accent);color:var(--on-accent);font-weight:800;text-align:center;line-height:1.9rem}
.fill-fg{fill:var(--fg)}.fill-muted{fill:var(--muted)}.fill-line{fill:var(--line)}.fill-card{fill:var(--card)}.fill-bg{fill:var(--bg)}.fill-accent{fill:var(--accent)}.fill-none{fill:none}
.stroke-fg{stroke:var(--fg)}.stroke-muted{stroke:var(--muted)}.stroke-line{stroke:var(--line)}.stroke-accent{stroke:var(--accent)}.stroke-none{stroke:none}
.f1{fill:var(--c1)}.f2{fill:var(--c2)}.f3{fill:var(--c3)}.f4{fill:var(--c4)}.f5{fill:var(--c5)}.f6{fill:var(--c6)}
.s1{stroke:var(--c1)}.s2{stroke:var(--c2)}.s3{stroke:var(--c3)}.s4{stroke:var(--c4)}.s5{stroke:var(--c5)}.s6{stroke:var(--c6)}
.thin{stroke-width:1.5}.thick{stroke-width:4}.round{stroke-linecap:round;stroke-linejoin:round}
.t-small{font-size:12px}.t-mid{font-size:16px}.t-big{font-size:24px;font-weight:700}.t-mid,.t-small,.t-big{text-anchor:middle}
@media (orientation:portrait){.big small{display:block;margin:.15em 0 0}}
@keyframes f-spin{to{transform:rotate(360deg)}}
@keyframes f-pulse{50%{opacity:.35}}
@keyframes f-bob{50%{transform:translateY(-6px)}}
.spin{animation:f-spin 12s linear infinite;transform-box:fill-box;transform-origin:center}.spin.fast{animation-duration:4s}.spin.slow{animation-duration:30s}
.pulse{animation:f-pulse 2s ease-in-out infinite}.bob{animation:f-bob 2.5s ease-in-out infinite}
@media (prefers-reduced-motion:reduce){.spin,.pulse,.bob{animation:none}}
"""

HELPERS = ("big (number; <small> unit), label, stat, cols/cols-2/cols-3, card, row, center, fig (centred svg), tag, bar>i, steps (ol), "
           "muted accent good warn bad; svg: fill-fg/-muted/-card/-accent/-none, stroke-fg/-muted/-line/-accent, f1-f6, s1-s6, "
           "t-mid (centred text), spin pulse bob; vars --fg --bg --muted --line --card --accent --c1..c6")


def document(title: str, fragment: str) -> str:
    t = _html.escape(title or "Frizz", quote=True)[:120]
    return ('<!DOCTYPE html><html data-theme="auto" lang="en"><head><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1">'
            f'<meta http-equiv="Content-Security-Policy" content="{CSP}"><title>{t}</title><style>{CSS}</style></head>'
            f'<body><main>{fragment}</main></body></html>')
