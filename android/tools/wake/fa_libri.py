"""False accepts per hour on REAL read speech (LibriSpeech dev-clean, 5.4 h, ~40 speakers, no wake word in it).

  python tools/wake/fa_libri.py DIR_WITH_FLACS [--gain-db -20] [--floor -60] [--hours 5.4] [--model hey_jarvis]
Concatenates utterances (0.5 s gaps), one streaming run, reports detections/hour for several cutoffs and the
distribution of the peak 5-window average (how close real speech gets to the threshold).
"""
import argparse, glob, sys
import soundfile as sf
from evalkit import *
from sweep import CUTS

ap = argparse.ArgumentParser(); ap.add_argument("dir"); ap.add_argument("--gain-db", type=float, default=0.0)
ap.add_argument("--floor", type=float, default=None); ap.add_argument("--hours", type=float, default=99)
ap.add_argument("--model", default="hey_jarvis"); ap.add_argument("--preproc", default="none"); a = ap.parse_args()
rng = np.random.default_rng(3)
files = sorted(glob.glob(a.dir + "/**/*.flac", recursive=True)); parts = []; tot = 0
gap = np.zeros(8000, np.float32)
for f in files:
    x, sr = sf.read(f, dtype="float32"); assert sr == 16000
    parts += [x, gap]; tot += len(x) + len(gap)
    if tot > a.hours * 3600 * 16000: break
x = np.concatenate(parts) * 32768 * 10 ** (a.gain_db / 20)
if a.floor is not None: x = x + noise("pink", len(x), a.floor, rng)
pcm = to_i16(x)
import sweep
if a.preproc != "none": pcm = sweep.PREPROC[a.preproc](pcm)
i8, _ = native_features(pcm, chunk=640)
probs, stride, window = model_probs(a.model, i8)
hrs = len(pcm) / 16000 / 3600
c = np.convolve(probs, np.ones(window) / window, "valid") / 255
print(f"{hrs:.2f} h real speech, gain {a.gain_db} dB, floor {a.floor}, model {a.model}, preproc {a.preproc}")
print("peak avg5 percentiles of 10 s blocks: ", {q: round(float(np.percentile([c[i:i+333*1].max() for i in range(0, len(c)-333, 333)], q)), 3) for q in (50, 90, 99, 99.9)})
print("cutoff   FA/hour")
for cut in CUTS + [0.40, 0.30]:
    print(f"{cut:6.2f}   {len(detect(probs, stride, window, cut)) / hrs:6.2f}")
