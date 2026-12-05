from ref import *
import glob
tot=0;bad=0
for p in sorted(glob.glob(f"{S}/tts/*1.0.wav"))[:6]:
    pcm=read_wav(p)
    i8,raw=native_features(pcm)
    py=pymicro_features(pcm)
    n=min(len(raw),len(py))
    pyraw=np.rint(py[:n]/0.0390625).astype(np.int64)
    d=np.abs(raw[:n].astype(np.int64)-pyraw)
    # quantization formula cross-check vs python-side formula
    q=np.clip(((raw.astype(np.int64)*256+333)//666)-128,-128,127)
    print(os.path.basename(p), "slices native/pymicro", len(raw), len(py), "max|raw diff|", d.max(), "raw min/max", raw.min(), raw.max(), "i8==py-formula", bool((q==i8).all()))
# model-input equivalence: ESPHome formula vs training-style float quantization x*0.0390625/scale + zp
raw=np.arange(0,700); a=np.clip(((raw*256+333)//666)-128,-128,127); b=np.clip(np.trunc(raw*0.0390625/0.10196078568696976-128),-128,127)
print("esphome vs scale/zp quantization: max diff", np.abs(a-b).max(), "mean", np.abs(a-b).mean())
