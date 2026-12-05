import warnings; warnings.filterwarnings("ignore")
import ctypes, json, glob, os, sys, wave
import numpy as np
from ai_edge_litert.interpreter import Interpreter
S=os.environ.get("WAKE_WORK", "/tmp/wake-work")   # work dir, see README.md next to this file
M=os.environ.get("WAKE_MODELS", "app/src/main/assets/wakewords")  # bundled models (run from android/)
lib=ctypes.CDLL(os.environ.get("WAKE_FRONTEND_LIB", f"{S}/hostbuild/libmwwfrontend.so"))
lib.mww_frontend_create.restype=ctypes.c_void_p; lib.mww_frontend_create.argtypes=[ctypes.c_int]
lib.mww_frontend_free.argtypes=[ctypes.c_void_p]
lib.mww_frontend_process.restype=ctypes.c_size_t
lib.mww_frontend_process.argtypes=[ctypes.c_void_p,ctypes.c_void_p,ctypes.c_size_t,ctypes.c_void_p,ctypes.c_void_p]
lib.mww_quantize_feature.argtypes=[ctypes.c_uint16]; lib.mww_quantize_feature.restype=ctypes.c_int8

def read_wav(p):
    with wave.open(p) as w:
        assert w.getframerate()==16000 and w.getsampwidth()==2 and w.getnchannels()==1
        return np.frombuffer(w.readframes(w.getnframes()),dtype=np.int16)

def native_features(pcm, chunk=160*3+17):
    """feed in odd-sized chunks like a real mic would; return (i8, raw)"""
    h=lib.mww_frontend_create(10); i8=[];raw=[]
    for i in range(0,len(pcm),chunk):
        c=np.ascontiguousarray(pcm[i:i+chunk]); n=len(c)
        cap=n//160+2
        o8=np.zeros((cap,40),np.int8); oraw=np.zeros((cap,40),np.uint16)
        k=lib.mww_frontend_process(h,c.ctypes.data,n,o8.ctypes.data,oraw.ctypes.data)
        i8.append(o8[:k]); raw.append(oraw[:k])
    lib.mww_frontend_free(h)
    return np.concatenate(i8), np.concatenate(raw)

def pymicro_features(pcm):
    from pymicro_features import MicroFrontend
    fe=MicroFrontend(); b=pcm.tobytes(); idx=0; out=[]
    while idx+320 < len(b):
        r=fe.process_samples(b[idx:idx+320]); idx+=r.samples_read*2
        if r.features: out.append(r.features)
    return np.array(out)  # float = raw*0.0390625

def cutoff_u8(c): return int(c*255)

def run_model(name, feats_i8, cutoff=None, trace=False):
    man=json.load(open(f"{M}/{name}.json"))["micro"]
    window=man["sliding_window_size"]; cut=cutoff_u8(cutoff if cutoff is not None else man["probability_cutoff"])
    it=Interpreter(model_path=f"{M}/{name}.tflite"); it.allocate_tensors()
    inp=it.get_input_details()[0]; out=it.get_output_details()[0]
    stride=inp["shape"][1]
    ring=[0]*window; last=0; ignore=-100; step=0; buf=np.zeros((1,stride,40),np.int8)
    probs=[]; dets=[]; unproc=False
    for si,f in enumerate(feats_i8):
        buf[0,step]=f; step+=1
        if step>=stride:
            step=0
            it.set_tensor(inp["index"],buf); it.invoke()
            p=int(it.get_tensor(out["index"])[0][0])
            last=(last+1)%window; ring[last]=p; unproc=True; probs.append(p)
        if ring[last]<cut: ignore=min(ignore+1,0)
        if unproc:
            if ignore>=0:
                unproc=False
                if sum(ring)>cut*window:
                    dets.append(si); ring=[0]*window; ignore=-100
    return probs,dets,dict(window=window,cut=cut,stride=stride)
