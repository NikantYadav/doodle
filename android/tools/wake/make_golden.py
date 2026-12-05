from ref import *
OUT=os.environ.get("WAKE_GOLDEN_OUT","app/src/test/resources/golden")
os.makedirs(OUT,exist_ok=True)
cases=[("hey_jarvis","hey_jarvis__lessac_en_US_1.0",None),("hey_jarvis","hey_jarvis__alan_en_GB_0.85",None),
       ("hey_jarvis","neg_weather__ryan_en_US_1.0",None),("hey_jarvis","neg_travis__lessac_en_US_1.0",None),
       ("hey_jarvis","neg_travis__lessac_en_US_1.0",0.60),("okay_nabu","okay_nabu__ryan_en_US_1.0",None),("alexa","alexa__lessac_en_US_1.0",None)]
for m,c,cut in cases:
    pcm=read_wav(f"{S}/tts/{c}.wav"); i8,_=native_features(pcm)
    probs,dets,info=run_model(m,i8,cutoff=cut)
    name=f"{m}__{c}"+(f"__cut{int(cut*100)}" if cut else "")
    open(f"{OUT}/{name}.txt","w").write(f"window={info['window']} cutoff={info['cut']} stride={info['stride']}\nprobs={','.join(map(str,probs))}\ndetections={','.join(map(str,dets))}\n")
    print(name, info, "dets", dets, "nprobs", len(probs))
# state persistence proof: streaming vs a fresh interpreter every invoke (no state carried)
pcm=read_wav(f"{S}/tts/hey_jarvis__lessac_en_US_1.0.wav"); i8,_=native_features(pcm)
man=json.load(open(f"{M}/hey_jarvis.json"))["micro"]
it=Interpreter(model_path=f"{M}/hey_jarvis.tflite"); it.allocate_tensors(); inp=it.get_input_details()[0]; out=it.get_output_details()[0]
stream=[];
for k in range(0,len(i8)-2,3):
    it.set_tensor(inp["index"],i8[k:k+3].reshape(1,3,40)); it.invoke(); stream.append(int(it.get_tensor(out["index"])[0][0]))
stateless=[]
for k in range(0,len(i8)-2,3):
    it2=Interpreter(model_path=f"{M}/hey_jarvis.tflite"); it2.allocate_tensors()
    it2.set_tensor(inp["index"],i8[k:k+3].reshape(1,3,40)); it2.invoke(); stateless.append(int(it2.get_tensor(out["index"])[0][0]))
print("streaming max prob", max(stream), "| fresh-interpreter-per-invoke max prob", max(stateless))
# reset: second pass with a fresh interpreter reproduces the first pass exactly; continuing without reset does not necessarily
it3=Interpreter(model_path=f"{M}/hey_jarvis.tflite"); it3.allocate_tensors()
again=[]
for k in range(0,len(i8)-2,3):
    it3.set_tensor(inp["index"],i8[k:k+3].reshape(1,3,40)); it3.invoke(); again.append(int(it3.get_tensor(out["index"])[0][0]))
print("fresh interpreter reproduces stream exactly:", again==stream)
