"""Synthesise the wake word evaluation corpus with Piper (many voices incl. Indian-accented ones).

  WAKE_WORK=/tmp/wake-work VOICES=/tmp/wake-work/voices python tools/wake/gen_corpus.py

Writes $WAKE_WORK/corpus/{pos,neg}/<group>__<voice>__<phrase>__<ls>.wav, 16 kHz mono PCM16, speech normalised to
-23 dBFS RMS (loud close-talk), 1.5 s lead-in and 1.2 s tail of digital silence (the sweep adds noise/gain later).
Indian-accented sources: CMU ARCTIC speakers aup/ksp/gka/slp/axb (en_US-arctic), VCTK p248/p251/p376 (en_GB-vctk) and
the two Hindi Piper voices reading Devanagari (a proxy only). Piper has no en_IN voice.
"""
import warnings; warnings.filterwarnings("ignore")
import json, os, sys, wave, zlib
import numpy as np
from scipy.signal import resample_poly
from piper import PiperVoice, SynthesisConfig

W = os.environ.get("WAKE_WORK", "/tmp/wake-work"); V = os.environ.get("VOICES", f"{W}/voices")
OUT = f"{W}/corpus"
for d in ("pos", "neg"): os.makedirs(f"{OUT}/{d}", exist_ok=True)

POS = {"HJ": "Hey Jarvis.", "J": "Jarvis."}
POS_HI = {"HJ": "हे जार्विस", "J": "जार्विस"}
NEG = [
    "The weather is quite nice today, let's go for a walk.", "Hey Travis.", "Jarvis service is on the third floor.",
    "Okay computer, turn on the lights.", "Hey Harvey, did you see the game last night?", "What time does the train leave?",
    "Could you please pass me the salt.", "I think we should order pizza tonight.", "Hey Marvin, come here for a second.",
    "The service was great and the staff were friendly.", "My brother Jarvis lives in Chicago.",  # contains the name: a TRUE positive in spirit, kept separate
    "Hey Charlie, what's for dinner?", "Turn the volume down a little bit.", "I need to buy some groceries and fix the car.",
    "Hey Davis, the harvest festival starts at noon.", "Please remind me to call the doctor tomorrow morning.",
    "That is a very interesting question, let me think about it.", "Hey Alexa, play some music.", "Okay Google, what's the news?",
    "There is a service station near the garden.", "Hey Jenny, are you coming to the party?", "Hey Mercedes, open the window.",
    "She sells sea shells by the sea shore.", "Can you hear the television in the next room?", "Hey guys, let's get started with the meeting.",
    "Harvard is a university in Massachusetts.", "I was just saying that the nervous service is awful.", "Travis, are you ready to leave?",
    "Good morning everyone, thank you for coming today.", "The quick brown fox jumps over the lazy dog.",
]
NEG_PURE = [n for n in NEG if "Jarvis" not in n]

def voice(name):
    return PiperVoice.load(f"{V}/{name}.onnx"), json.load(open(f"{V}/{name}.onnx.json"))

# (group, voice file, speaker name or None)
SPK = []
for n in ("en_US-lessac-medium", "en_US-ryan-medium", "en_US-amy-medium"): SPK.append(("us", n, None))
for s in ("slt", "bdl", "clb", "rms", "jmk", "awb"): SPK.append(("us" if s not in ("jmk", "awb") else "other", "en_US-arctic-medium", s))
for n in ("en_GB-alan-medium", "en_GB-jenny_dioco-medium"): SPK.append(("gb", n, None))
for s in ("p225", "p226", "p239", "p261"): SPK.append(("gb", "en_GB-vctk-medium", s))
for s in ("aup", "ksp", "gka", "slp", "axb"): SPK.append(("indian", "en_US-arctic-medium", s))
for s in ("p248", "p251", "p376"): SPK.append(("indian", "en_GB-vctk-medium", s))
for i in (5, 77, 190, 333, 480, 700): SPK.append(("libri", "en_US-libritts_r-medium", str(i)))
for n in ("hi_IN-pratham-medium", "hi_IN-priyamvada-medium"): SPK.append(("hindi", n, None))

def synth(v, cfgj, text, spk, ls):
    sid = None
    if spk is not None:
        m = cfgj.get("speaker_id_map", {})
        sid = m[spk] if spk in m else int(spk)
    ch = [c.audio_int16_array for c in v.synthesize(text, SynthesisConfig(speaker_id=sid, length_scale=ls))]
    a = np.concatenate(ch).astype(np.float32)
    return resample_poly(a, 16000, cfgj["audio"]["sample_rate"]).astype(np.float32)

def norm_pad(a, lead=1.5, tail=1.2, target_dbfs=-23.0):
    # RMS over "active" 10 ms blocks (>= -45 dB re peak) so pauses don't skew the level
    b = a[: len(a) // 160 * 160].reshape(-1, 160); r = np.sqrt((b ** 2).mean(1) + 1e-9)
    act = r > r.max() * 10 ** (-45 / 20)
    rms = np.sqrt((b[act] ** 2).mean()) if act.any() else 1.0
    a = a * (32768 * 10 ** (target_dbfs / 20) / rms)
    a = np.clip(a, -32768, 32767)
    return np.concatenate([np.zeros(int(lead * 16000), np.float32), a, np.zeros(int(tail * 16000), np.float32)]).astype(np.int16)

def save(p, x):
    with wave.open(p, "wb") as w: w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000); w.writeframes(x.tobytes())

cache = {}
for grp, vn, spk in SPK:
    if vn not in cache: cache = {vn: voice(vn)}
    v, cj = cache[vn]
    tag = f"{vn.split('-')[1]}" + (f"-{spk}" if spk else "")
    pos = POS_HI if grp == "hindi" else POS
    for k, t in pos.items():
        for ls in (0.9, 1.1):
            save(f"{OUT}/pos/{grp}__{tag}__{k}__{ls}.wav", norm_pad(synth(v, cj, t, spk, ls)))
    # negatives: a rotating subset so every voice reads ~10 sentences
    if grp != "hindi":
        idx = [(zlib.crc32(tag.encode()) + j * 3) % len(NEG_PURE) for j in range(10)]
        for j in sorted(set(idx)):
            save(f"{OUT}/neg/{grp}__{tag}__n{j:02d}__1.0.wav", norm_pad(synth(v, cj, NEG_PURE[j], spk, 1.0)))
    print(grp, tag, flush=True)
