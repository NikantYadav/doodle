"""Sweep the bundled wake word model over level / noise / reverb / voice conditions on the host.

  cd android && WAKE_WORK=... python tools/wake/sweep.py [--preproc NAME] [--model hey_jarvis] [--out file.json]

Per (phrase, voice group, condition): detection rate at several cutoffs and the peak of the 5-window average probability.
Negative speech (TTS, optional LibriSpeech) gives false accepts per hour for the same cutoffs.
"""
import argparse, json, sys, time, collections
from multiprocessing import Pool
from evalkit import *

CUTS = [0.97, 0.95, 0.90, 0.87, 0.85, 0.80, 0.70, 0.60, 0.50]
# (name, kwargs for condition())
CONDS = [("clean 0dB", dict(gain_db=0))] + [(f"clean {g}dB", dict(gain_db=g)) for g in (-10, -20, -30, -40, -50, -60)] + \
        [(f"room-noise(-50) {g}dB", dict(gain_db=g, noise_kind="pink", noise_db=-50)) for g in (0, -10, -20, -30)] + \
        [(f"noisy(-42) {g}dB", dict(gain_db=g, noise_kind="pink", noise_db=-42)) for g in (0, -10, -20)] + \
        [(f"babble(-45) {g}dB", dict(gain_db=g, noise_kind="babble", noise_db=-45)) for g in (0, -10)] + \
        [("reverb mild 0dB", dict(gain_db=0, rev=(0.4, 3))), ("reverb strong 0dB", dict(gain_db=0, rev=(0.8, 0))),
         ("reverb mild -20dB", dict(gain_db=-20, rev=(0.4, 3))), ("reverb strong -20dB", dict(gain_db=-20, rev=(0.8, 0)))] + \
        [(f"tabmic+room+reverb {g}dB", dict(gain_db=g, mic=True, rev=(0.4, 3), noise_kind="pink", noise_db=-50)) for g in (-10, -20, -30)]

PREPROC = {"none": None}
def register_preproc(name, fn): PREPROC[name] = fn
def _gain(db):   # saturating fixed software gain, same as WakeGain.kt
    return lambda y: np.clip(np.round(y.astype(np.float64) * 10 ** (db / 20)), -32768, 32767).astype(np.int16)
def agc(y, state=None, target=-12.0, ceil=-3.0, cap=24.0, up=0.24, rel=0.12, frame=640, g0=0.0):
    """Capped auto gain; MUST stay in sync with WakeAgc.kt (per 40 ms frame, instant gain-down, 6 dB/s gain-up)."""
    out = np.empty(len(y), np.int16); env = -90.0; g = g0
    for i in range(0, len(y), frame):
        x = y[i:i + frame].astype(np.float64); n = len(x)
        pk = np.abs(x).max() if n else 0
        pdb = -90.0 if pk == 0 else 20 * np.log10(pk / 32768)
        env = max(pdb, env - rel)
        desired = min(max(target - env, 0.0), cap)
        limit = cap if pk == 0 else max(ceil - pdb, 0.0)
        tgt = min(desired, limit)
        new = tgt if tgt < g else min(g + up, tgt)
        ramp = 10 ** ((new if new < g else g + (new - g) * (np.arange(n) + 1) / n) / 20)
        out[i:i + n] = np.clip(np.round(x * ramp), -32768, 32767)
        g = new
    return out
register_preproc("agc", agc)
for _g in (6, 12, 20, 30): register_preproc(f"gain{_g}", _gain(_g))

POOL = None
def pool():
    global POOL
    if POOL is None: POOL = [p for _, p in load_dir("neg")[:40]]
    return POOL

def run_clip(args):
    kind, name, pcm, cname, ckw, preproc, mdl, seed = args
    rng = np.random.default_rng(seed)
    kw = dict(ckw)
    y = condition(pcm, rng=rng, pool=pool() if kw.get("noise_kind") == "babble" else None, **kw)
    if preproc and PREPROC.get(preproc): y = PREPROC[preproc](y)
    i8, _ = native_features(y)
    probs, stride, window = model_probs(mdl, i8)
    res = dict(kind=kind, name=name, cond=cname, peak=peak_avg(probs, window), raw=int(probs.max()) if len(probs) else 0,
               level=speech_rms_db(y), dur=len(pcm) / 16000)
    res["det"] = {str(c): len(detect(probs, stride, window, c)) for c in CUTS}
    return res

def main():
    ap = argparse.ArgumentParser(); ap.add_argument("--preproc", default="none"); ap.add_argument("--model", default="hey_jarvis")
    ap.add_argument("--out", default=None); ap.add_argument("--conds", default=None); a = ap.parse_args()
    conds = [c for c in CONDS if not a.conds or any(t in c[0] for t in a.conds.split(","))]
    jobs = []
    for cname, ckw in conds:
        for i, (n, p) in enumerate(load_dir("pos")):
            jobs.append(("pos", n, p, cname, ckw, a.preproc, a.model, 1000 + i))
        for i, (n, p) in enumerate(load_dir("neg")):
            if i % 3 == 0: jobs.append(("neg", n, p, cname, ckw, a.preproc, a.model, 5000 + i))
    t = time.time()
    with Pool(int(os.environ.get("SWEEP_PROCS", "2"))) as pl: res = pl.map(run_clip, jobs, chunksize=8)
    print(f"{len(jobs)} clips in {time.time()-t:.0f}s", file=sys.stderr)
    if a.out: json.dump(res, open(a.out, "w"))
    report(res)

def report(res, phrases=("HJ", "J")):
    print(f"{'condition':26s} {'ph':3s} {'lvl':>5s} {'n':>3s} {'peak(med)':>9s} {'peak(p10)':>9s} | detection rate at cutoff " + " ".join(f"{c:>5.2f}" for c in CUTS))
    by = collections.defaultdict(list)
    for r in res:
        if r["kind"] == "pos": by[(r["cond"], r["name"].split("__")[2])].append(r)
    for (cond, ph), rs in by.items():
        pk = np.array([r["peak"] for r in rs])
        print(f"{cond:26s} {ph:3s} {np.mean([r['level'] for r in rs]):5.0f} {len(rs):3d} {np.median(pk):9.3f} {np.percentile(pk,10):9.3f} | {'':25s}" +
              " ".join(f"{100*np.mean([r['det'][str(c)]>0 for r in rs]):5.0f}" for c in CUTS))
    print("\nFalse accepts on negative TTS speech (detections per hour of audio incl. padding)")
    nb = collections.defaultdict(list)
    for r in res:
        if r["kind"] == "neg": nb[r["cond"]].append(r)
    for cond, rs in nb.items():
        hrs = sum(r["dur"] for r in rs) / 3600
        print(f"{cond:26s} {hrs*60:5.1f} min | " + " ".join(f"{sum(r['det'][str(c)] for r in rs)/hrs:5.1f}" for c in CUTS))

if __name__ == "__main__": main()
