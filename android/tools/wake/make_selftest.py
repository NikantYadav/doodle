"""Builds the on-device self-test: short clips + expected.json (what THIS host reference pipeline produces).

  python tools/wake/make_selftest.py     (writes app/src/debug/assets/selftest/*.wav and expected.json)
The app runs the same clips through its real engine and compares (WakeSelfTest.kt): a mismatch on the tablet means the
ARM build / TFLite runtime differs from the host, a match means the engine is fine and only acoustics/tuning remain.
"""
import wave
from evalkit import *
OUT = os.environ.get("SELFTEST_OUT", "app/src/debug/assets/selftest")
rng = np.random.default_rng(11)
def save(name, x):
    with wave.open(f"{OUT}/{name}.wav", "wb") as w: w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000); w.writeframes(x.tobytes())
def clip(n): return read_wav(f"{S}/corpus/pos/{n}.wav")
def neg(n): return read_wav(f"{S}/corpus/neg/{n}.wav")
def trim(x, lead=1.3):   # keep ~1.3 s lead-in (the detector start-up block is 1 s) and the word + 0.7 s tail
    nz = np.nonzero(np.abs(x) > 300)[0]; a = max(0, nz[0] - int(lead * 16000)); b = min(len(x), nz[-1] + int(0.7 * 16000)); return x[a:b]
clips = []   # (file, label, pcm)
src = glob.glob(f"{OUT}/*.wav")
for p in src:   # existing hand-made TTS clips stay
    clips.append((os.path.basename(p)[:-4], None, read_wav(p)))
def add(file, label, x): clips.append((file, label, to_i16(x)))
labels = {"hey_jarvis__lessac_en_US_1.0": "Hey Jarvis, clean US voice", "hey_jarvis__alan_en_GB_0.85": "Hey Jarvis, British voice, fast",
          "neg_travis__lessac_en_US_1.0": "\"Hey Travis\" (must NOT wake)", "neg_weather__ryan_en_US_1.0": "Ordinary sentence (must NOT wake)",
          "alexa__lessac_en_US_1.0": "\"Alexa\" (other word, must NOT wake)", "okay_nabu__ryan_en_US_1.0": "\"Okay Nabu\" (other word, must NOT wake)"}
clips = [(f, labels.get(f, l), x) for f, l, x in clips if not f.startswith(("hj_", "bad_"))]
rng2 = np.random.default_rng(3)
add("hj_indian_aup", "Hey Jarvis, Indian-accented voice", trim(clip("indian__arctic-aup__HJ__1.1")))
add("hj_indian_ksp_noise", "Hey Jarvis, Indian-accented, room noise", condition(trim(clip("indian__arctic-ksp__HJ__0.9")), gain_db=-10, noise_kind="pink", noise_db=-50, rng=rng2))
add("hj_quiet_m30", "Hey Jarvis, 30 dB quieter (-53 dBFS)", condition(trim(clip("us__arctic-slt__HJ__1.1")), gain_db=-30, rng=rng2))
add("hj_reverb_noise", "Hey Jarvis, reverberant room + noise", condition(trim(clip("gb__vctk-p225__HJ__1.1")), gain_db=-15, rev=(0.6, 1), noise_kind="pink", noise_db=-52, rng=rng2))
os.makedirs(OUT, exist_ok=True)
man = json.load(open(f"{M}/hey_jarvis.json"))["micro"]; cut = int(man["probability_cutoff"] * 255)
rows = []
for f, l, x in clips:
    x = np.asarray(x, np.int16); save(f, x)
    i8, _ = native_features(x, chunk=640)            # the app feeds 640-sample frames
    probs, stride, window = model_probs("hey_jarvis", i8)
    rows.append(dict(file=f + ".wav", label=l or f, maxProb=int(probs.max()), peakAvg=int(round(peak_avg(probs, window) * 255)),
                     detections=len(detect(probs, stride, window, man["probability_cutoff"])), cutoffU8=cut))
    print(rows[-1])
json.dump(dict(model="hey_jarvis", note="expected values from tools/wake host reference (ai-edge-litert + the same C frontend)", clips=rows), open(f"{OUT}/expected.json", "w"), indent=1)
