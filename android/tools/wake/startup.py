"""Does the 1 s start-up block (ESPHome ignore_windows = -100 slices) drop a phrase said right after the listener (re)starts?

The app rebuilds the engine after every session, so a user who talks straight after the end chime hits a fresh frontend
(noise estimate = 0), a zeroed model state and the 1 s detector block.  Here the word starts `t0` seconds after a fresh start.
  python tools/wake/startup.py
"""
from evalkit import *
rng = np.random.default_rng(5)
pos = [p for n, p in load_dir("pos") if "__HJ__" in n and not n.startswith("hindi")][::3]
negs = [p for _, p in load_dir("neg")][:40]
print("word starts t0 s after a fresh start (room noise -55 dBFS); detection rate with detector warm-up of N slices (10 ms each)")
print("t0     " + "  ".join(f"warm{w:>3d}" for w in (100, 50, 20, 0)) + "   mean peak avg5")
for t0 in (0.0, 0.2, 0.4, 0.6, 0.8, 1.0, 1.5):
    det = {w: [] for w in (100, 50, 20, 0)}; pk = []
    for c in pos:
        w = c[int(1.4 * 16000):].astype(np.float64)                    # trim the file's lead-in silence
        x = np.zeros(int((t0 + 0.0) * 16000) + len(w) + 16000); x[int(t0 * 16000):int(t0 * 16000) + len(w)] += w * 10 ** (-10 / 20)
        x += noise("pink", len(x), -55, rng)
        i8, _ = native_features(to_i16(x)); probs, stride, window = model_probs("hey_jarvis", i8); pk.append(peak_avg(probs, window))
        for ww in det: det[ww].append(len(detect(probs, stride, window, 0.97, warm=ww)) > 0)
    print(f"{t0:4.1f}   " + "  ".join(f"{100*np.mean(det[w]):6.0f}%" for w in det) + f"   {np.mean(pk):.3f}")
print("\nspurious detections in the first 1.5 s after a fresh start on noise/speech-only audio (per 1000 starts), cutoff 0.85")
for name, mk in (("room noise", lambda n: noise("pink", n, -52, rng)), ("loud noise", lambda n: noise("pink", n, -35, rng)),
                 ("speech (no wake)", lambda n: np.pad(negs[rng.integers(40)].astype(np.float64)[16000:], (0, 24000))[:n])):
    for ww in (100, 0):
        hits = 0
        for k in range(300):
            x = mk(24000); i8, _ = native_features(to_i16(x)); probs, stride, window = model_probs("hey_jarvis", i8)
            hits += len(detect(probs, stride, window, 0.85, warm=ww)) > 0
        print(f"{name:18s} warm={ww:3d}: {1000*hits/300:6.1f}")
