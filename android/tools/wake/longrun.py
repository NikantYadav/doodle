"""Does the engine still detect after hours of continuous audio (streaming model state + frontend noise estimate)?

One frontend handle and one interpreter live for the whole run (the app's listener does the same between restarts).
Every `--every` seconds a "Hey Jarvis" clip (random voice/level) is mixed into the background, which cycles through
digital silence, room noise, TV-like speech, synthetic music and loud synthetic music.  Peak of the 5-window average
probability is reported per insertion, grouped by hour and background.

  python tools/wake/longrun.py --hours 6 --every 60
"""
import argparse, collections, glob, random
from evalkit import *

ap = argparse.ArgumentParser(); ap.add_argument("--hours", type=float, default=6); ap.add_argument("--every", type=int, default=60)
ap.add_argument("--cutoff", type=float, default=0.97); ap.add_argument("--seed", type=int, default=1); a = ap.parse_args()
rng = np.random.default_rng(a.seed); random.seed(a.seed)
pos = [p for n, p in load_dir("pos") if "__HJ__" in n and not n.startswith("hindi")]
neg = [p for _, p in load_dir("neg")]
SR = 16000

def music(n, db):
    """Synthetic 'music': 4-voice harmonic chords changing every 2 s plus a kick/hat pattern."""
    t = np.arange(n) / SR; x = np.zeros(n)
    notes = [220, 247, 262, 294, 330, 349, 392, 440]
    for seg in range(0, n, 2 * SR):
        e = min(n, seg + 2 * SR); tt = t[seg:e]
        for f in random.sample(notes, 3):
            for h in (1, 2, 3, 4): x[seg:e] += np.sin(2 * np.pi * f * h * tt) / h
    beat = (np.arange(n) % (SR // 2)) / SR
    x += 3 * np.exp(-beat * 25) * np.sin(2 * np.pi * 60 * beat) + 0.6 * np.exp(-((np.arange(n) % (SR // 4)) / SR) * 60) * rng.standard_normal(n)
    return x / np.sqrt((x ** 2).mean()) * 32768 * 10 ** (db / 20)

def background(kind, n):
    if kind == "silence": return np.zeros(n)
    if kind == "room": return noise("pink", n, -52, rng)
    if kind == "tv":
        out = np.zeros(n); i = 0
        while i < n:
            s = neg[rng.integers(len(neg))].astype(np.float64) * 10 ** (-12 / 20); e = min(n, i + len(s)); out[i:e] = s[: e - i]; i = e
        return out + noise("pink", n, -55, rng)
    if kind == "music": return music(n, -32) + noise("pink", n, -55, rng)
    if kind == "loudmusic": return music(n, -20) + noise("pink", n, -55, rng)

KINDS = ["silence", "room", "tv", "music", "loudmusic"]
fe = lib.mww_frontend_create(10)
it, inp, out, man = model("hey_jarvis"); stride = inp["shape"][1]; window = man["sliding_window_size"]
buf = np.zeros((1, stride, 40), np.int8); step = 0; probs_all = []
def feed(pcm):
    global step
    pcm = np.ascontiguousarray(pcm); res = []
    for i in range(0, len(pcm), 640):
        c = pcm[i:i + 640]; n = len(c); o8 = np.zeros((n // 160 + 2, 40), np.int8)
        k = lib.mww_frontend_process(fe, c.ctypes.data, n, o8.ctypes.data, None)
        for f in o8[:k]:
            buf[0, step] = f; step += 1
            if step >= stride:
                step = 0; it.set_tensor(inp["index"], buf); it.invoke(); res.append(int(it.get_tensor(out["index"])[0][0]))
    return res

total = int(a.hours * 3600); stats = collections.defaultdict(list); fa = collections.Counter(); sec = 0; bi = 0
while sec < total:
    kind = KINDS[(sec // 300) % len(KINDS)]
    n = a.every * SR; bg = background(kind, n)
    # insert a Hey Jarvis (start at 20 s into the slot) at a random speech level -50..-30 dBFS rms
    clip = pos[rng.integers(len(pos))].astype(np.float64); lvl = rng.uniform(-27, -7)
    c = clip[SR:]; s0 = 20 * SR; seg = bg.copy(); seg[s0:s0 + len(c)] += c * 10 ** (lvl / 20)
    p = feed(to_i16(seg)); sec += a.every
    k0 = s0 // 160 // stride; k1 = (s0 + len(c)) // 160 // stride + 1
    pk = peak_avg(np.array(p[k0:k1]), window); stats[(int(sec // 3600), kind)].append(pk)
    pre = detect(p[:k0 - 5], stride, window, a.cutoff, warm=0); fa[kind] += len(pre)  # false detections before the word in the slot
    probs_all += p
print("hour/background: n  median-peak  min-peak  detect@%.2f" % a.cutoff)
for (h, kind), v in sorted(stats.items()):
    v = np.array(v); print(f"h{h:<2d} {kind:10s} n={len(v):3d} med={np.median(v):.3f} min={v.min():.3f} det={100*np.mean(v>a.cutoff*1.0):.0f}%")
print("false detections BEFORE the word (spurious, per background):", dict(fa))
lib.mww_frontend_free(fe)
