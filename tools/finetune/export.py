"""Write trained weights into the stock .tflite files: same graph, same size, new numbers."""
import sys
import numpy as np,torch,tflite
from net import Net
A='stock/'
def loc(vec,buf):   # byte offset of a numpy view into the file
    return vec.__array_interface__['data'][0]-buf.__array_interface__['data'][0]
def export(state,srcf,src8,outf,out8):
    n=Net(srcf); 
    if state is not None: n.load_state_dict(state)
    convs=[(o[0],o[3],o[4]) for o in n.ops if o[0].endswith('CONV_2D')]
    def tfl(kind,w): w=n.P[w].detach().numpy(); return w.transpose(0,2,3,1) if kind=='CONV_2D' else w.transpose(1,2,3,0)
    raw=np.frombuffer(open(srcf,'rb').read(),np.uint8).copy(); m=tflite.Model.GetRootAsModel(raw,0); g=m.Subgraphs(0); done=set()
    for k,w,b in convs:
        for key,v in((w,tfl(k,w)),(b,n.P[b].detach().numpy())):
            if key in done: continue
            done.add(key); d=m.Buffers(g.Tensors(n.src[int(key)]).Buffer()).DataAsNumpy(); o=loc(d,raw); nb=v.astype(np.float16).tobytes(); assert len(nb)==len(d); raw[o:o+len(nb)]=np.frombuffer(nb,np.uint8)
    open(outf,'wb').write(raw.tobytes())
    raw=np.frombuffer(open(src8,'rb').read(),np.uint8).copy(); m=tflite.Model.GetRootAsModel(raw,0); g=m.Subgraphs(0); ops=[]
    for i in range(g.OperatorsLength()):
        o=g.Operators(i); c=m.OperatorCodes(o.OpcodeIndex()); q=max(c.BuiltinCode(),c.DeprecatedBuiltinCode())
        if q in(3,4): ops.append(('CONV_2D' if q==3 else 'DEPTHWISE_CONV_2D',[int(v) for v in o.InputsAsNumpy()]))
    assert [o[0] for o in ops]==[c[0] for c in convs]
    def put(arr,v): o=loc(arr,raw); v=np.asarray(v,arr.dtype).tobytes(); assert len(v)==arr.nbytes; raw[o:o+len(v)]=np.frombuffer(v,np.uint8)
    stats=[]; seen={}
    for (k,w,b),(_,I) in zip(convs,ops):
        W=tfl(k,w); ax=0 if k=='CONV_2D' else 3; t=g.Tensors(I[1]); B=g.Tensors(I[2]); sw=t.Quantization().ScaleAsNumpy(); sb=B.Quantization().ScaleAsNumpy(); sin=float(g.Tensors(I[0]).Quantization().ScaleAsNumpy()[0]); assert list(W.shape)==list(t.ShapeAsNumpy())
        old=m.Buffers(t.Buffer()).DataAsNumpy().view(np.int8).reshape(W.shape); sh=[1]*4; sh[ax]=-1; stats.append(np.corrcoef((old*sw.reshape(sh)).ravel(),W.ravel())[0,1])
        bias=n.P[b].detach().numpy(); peak=np.abs(W).max(tuple(a for a in range(4) if a!=ax))
        ns=np.where(peak<1e-6,sw,peak/127)                       # dead channels keep their scale
        ns=np.maximum(ns,np.abs(bias)/(sin*2**30)).astype(np.float32)  # and the bias must fit 32 bits
        if I[2] in seen: assert False,'shared bias'
        q=np.round(W/ns.reshape(sh)).clip(-127,127); qb=np.round(bias/(ns.astype(np.float64)*sin)).astype(np.int32)
        put(m.Buffers(t.Buffer()).DataAsNumpy(),q.astype(np.int8).view(np.uint8).ravel()); put(m.Buffers(B.Buffer()).DataAsNumpy(),np.frombuffer(qb.tobytes(),np.uint8)); put(sw,ns); put(sb,ns*sin)
    open(out8,'wb').write(raw.tobytes()); print('int8 weight match to float, min/mean corr',min(stats),np.mean(stats))
if __name__=='__main__':
    st=None if sys.argv[1]=='stock' else torch.load(sys.argv[1]); export(st,A+'movenet_lightning.tflite',A+'movenet_lightning_int8.tflite',sys.argv[2]+'.tflite',sys.argv[2]+'_int8.tflite')
