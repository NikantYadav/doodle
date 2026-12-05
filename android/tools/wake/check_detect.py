from ref import *
import glob, collections
models=["hey_jarvis","okay_nabu","alexa","hey_mycroft"]
res=collections.defaultdict(list)
for p in sorted(glob.glob(f"{S}/tts/*.wav")):
    pcm=read_wav(p); i8,_=native_features(pcm); base=os.path.basename(p)[:-4]; phrase=base.split("__")[0].rstrip("2")
    row=[]
    for m in models:
        probs,dets,info=run_model(m,i8)
        row.append(f"{m}:{len(dets)}(max{max(probs)})")
    print(f"{base:42s}", " ".join(row))
