import sherpa_onnx, glob, wave, numpy as np, collections
d='sherpa-onnx-kws-zipformer-gigaspeech-3.3M-2024-01-01'; s='epoch-12-avg-2-chunk-16-left-64'
spot=sherpa_onnx.KeywordSpotter(tokens=f'{d}/tokens.txt',encoder=f'{d}/encoder-{s}.onnx',decoder=f'{d}/decoder-{s}.onnx',joiner=f'{d}/joiner-{s}.onnx',keywords_file='kw.txt',num_threads=2,keywords_threshold=0.3,keywords_score=1.0,provider='cpu')
tp=collections.Counter(); miss=[]; fp=[]
for f in sorted(glob.glob('wav/*.wav')):
    text=open(f+'.txt').read(); w=wave.open(f); a=np.frombuffer(w.readframes(w.getnframes()),dtype=np.int16).astype(np.float32)/32768
    st=spot.create_stream(); st.accept_waveform(16000,a); st.accept_waveform(16000,np.zeros(8000,dtype=np.float32)); st.input_finished()
    hits=[]
    while spot.is_ready(st):
        spot.decode_stream(st); r=spot.get_result(st)
        if r: hits.append(r); spot.reset_stream(st)
    if text.startswith('hey '):
        (tp.update(['ok']) if any(h.replace('_',' ')==text for h in hits) else miss.append((text,hits)))
    elif hits: fp.append((text,hits))
print('wake phrases heard',tp['ok'],'missed',len(miss),'false on normal talk',len(fp),'of',len([f for f in glob.glob('wav/*.wav') if not open(f+'.txt').read().startswith('hey ')]))
print('MISSED',sorted(set(m[0] for m in miss)))
print('FALSE',fp)
