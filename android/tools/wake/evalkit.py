"""Evaluation helpers on top of ref.py: audio conditions (gain / noise / reverb), fast model probabilities and a
bit-exact port of the ESPHome detector so the same probabilities can be scored against many cutoffs."""
import glob, os
import numpy as np
from scipy.signal import lfilter, fftconvolve, butter, sosfilt
from ref import *

def model(name):
    """A NEW interpreter every time == zeroed streaming state, exactly what the app does on every engine start."""
    man = json.load(open(f"{M}/{name}.json"))["micro"]
    it = Interpreter(model_path=f"{M}/{name}.tflite"); it.allocate_tensors()
    return it, it.get_input_details()[0], it.get_output_details()[0], man

def model_probs(name, i8):
    """uint8 probabilities, one per model invoke (stride slices each); fresh state every call (new interpreter state)."""
    it, inp, out, man = model(name)
    stride = inp["shape"][1]; n = len(i8) // stride
    ps = np.zeros(n, np.int32); buf = np.zeros((1, stride, 40), np.int8)
    for k in range(n):
        buf[0] = i8[k * stride:(k + 1) * stride]
        it.set_tensor(inp["index"], buf); it.invoke()
        ps[k] = it.get_tensor(out["index"])[0][0]
    return ps, stride, man["sliding_window_size"]

def detect(probs, stride, window, cutoff, warm=100):
    """ESPHome detector (same as MicroWakeDetector.kt). Returns detection slice indices."""
    cut = int(cutoff * 255); ring = [0] * window; last = 0; ignore = -warm; unproc = False; dets = []
    nsl = len(probs) * stride
    for si in range(nsl):
        if (si + 1) % stride == 0:
            last = (last + 1) % window; ring[last] = int(probs[si // stride]); unproc = True
        if ring[last] < cut: ignore = min(ignore + 1, 0)
        if unproc and ignore >= 0:
            unproc = False
            if sum(ring) > cut * window:
                dets.append(si); ring = [0] * window; ignore = -warm
    return dets

def peak_avg(probs, window):
    if len(probs) < window: return 0.0
    c = np.convolve(probs, np.ones(window) / window, "valid"); return float(c.max()) / 255.0

# ---------------- audio conditions ----------------
def rms_db(x):
    x = x.astype(np.float64); return 10 * np.log10((x ** 2).mean() + 1e-9) - 20 * np.log10(32768)

def speech_rms_db(x):
    b = x[: len(x) // 160 * 160].astype(np.float64).reshape(-1, 160); r = np.sqrt((b ** 2).mean(1) + 1e-9)
    act = r > r.max() * 10 ** (-45 / 20)
    return 20 * np.log10(np.sqrt((b[act] ** 2).mean()) / 32768 + 1e-12)

def pink(n, rng):
    w = rng.standard_normal(n + 1000)
    b = [0.049922035, -0.095993537, 0.050612699, -0.004408786]; a = [1, -2.494956002, 2.017265875, -0.522189400]
    return lfilter(b, a, w)[1000:]

def noise(kind, n, dbfs, rng, babble_pool=None):
    if kind == "pink": x = pink(n, rng)
    elif kind == "white": x = rng.standard_normal(n)
    elif kind == "babble":
        x = np.zeros(n)
        for _ in range(5):
            s = babble_pool[rng.integers(len(babble_pool))].astype(np.float64)
            s = np.tile(s, n // len(s) + 1)[:n]; x += np.roll(s, int(rng.integers(n)))
    x = x / (np.sqrt((x ** 2).mean()) + 1e-9) * 32768 * 10 ** (dbfs / 20); return x

def reverb(x, rt60, drr_db, rng):
    n = int(rt60 * 16000 * 1.0); t = np.arange(n) / 16000
    tail = rng.standard_normal(n) * 10 ** (-3 * t / rt60)   # -60 dB at rt60
    tail[: int(0.004 * 16000)] = 0
    tail *= np.sqrt(10 ** (-drr_db / 10) / (tail ** 2).sum())
    h = np.concatenate([[1.0], tail[1:]])
    return fftconvolve(x.astype(np.float64), h)[: len(x)]

_SOS_MIC = butter(2, [150, 6500], "band", fs=16000, output="sos")
def tabmic(x): return sosfilt(_SOS_MIC, x.astype(np.float64))

def to_i16(x): return np.clip(np.round(x), -32768, 32767).astype(np.int16)

def condition(x, gain_db=0.0, noise_kind=None, noise_db=-50, rev=None, mic=False, rng=None, pool=None):
    """Order: reverb -> distance attenuation -> mic colouring -> additive noise (room noise is NOT attenuated)."""
    y = x.astype(np.float64)
    if rev: y = reverb(y, rev[0], rev[1], rng)
    y = y * 10 ** (gain_db / 20)
    if mic: y = tabmic(y)
    if noise_kind: y = y + noise(noise_kind, len(y), noise_db, rng, pool)
    return to_i16(y)

def load_dir(sub):
    out = []
    for p in sorted(glob.glob(f"{S}/corpus/{sub}/*.wav")):
        out.append((os.path.basename(p)[:-4], read_wav(p)))
    return out
