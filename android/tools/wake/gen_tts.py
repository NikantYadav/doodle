import warnings; warnings.filterwarnings("ignore")
import numpy as np, wave, io, sys
from scipy.signal import resample_poly
from piper import PiperVoice, SynthesisConfig
phrases = {
 "hey_jarvis": "Hey Jarvis.", "hey_jarvis2": "Hey, Jarvis, what time is it?",
 "okay_nabu": "Okay Nabu.", "alexa": "Alexa.", "hey_mycroft": "Hey Mycroft.",
 "neg_travis": "Hey Travis.", "neg_weather": "The weather is quite nice today, let's go for a walk.",
 "neg_service": "Jarvis service is on the third floor.", "neg_computer": "Okay computer, turn on the lights.",
}
out={}
for vn in ["en_US-lessac-medium","en_US-ryan-medium","en_GB-alan-medium"]:
    v = PiperVoice.load(f"voices/{vn}.onnx")
    for k,t in phrases.items():
        for ls in (1.0, 0.85):
            chunks=[]
            for ch in v.synthesize(t, SynthesisConfig(length_scale=ls)):
                chunks.append(ch.audio_int16_array)
            a=np.concatenate(chunks); sr=v.config.sample_rate
            a16=resample_poly(a.astype(np.float32),16000,sr)
            pad=np.zeros(16000*1+8000,np.float32); tail=np.zeros(24000,np.float32)
            clip=np.concatenate([pad,a16,tail])
            clip=np.clip(clip,-32768,32767).astype(np.int16)
            name=f"{k}__{vn.split('-')[1]}_{vn.split('-')[0]}_{ls}"
            with wave.open(f"tts/{name}.wav","wb") as w:
                w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000); w.writeframes(clip.tobytes())
            print(name, len(clip)/16000)
