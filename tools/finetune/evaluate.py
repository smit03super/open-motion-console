"""python evaluate.py MODEL.tflite... : accuracy on COCO val people, sharp and with two kinds of blur."""
import sys
import numpy as np
from common import *
from ai_edge_litert.interpreter import Interpreter
def arc(im,k,rng):
    """Forearm and hand swung 25-60 degrees around the elbow while the shutter is open."""
    out=im.copy(); yy,xx=np.mgrid[0:N,0:N]
    for w,e in((9,7),(10,8)):
        if k[w,2]==0 or k[e,2]==0: continue
        E,W=k[e,:2],k[w,:2]; R=np.hypot(*(W-E)); a0=np.arctan2(*(W-E)[::-1]); sp=np.radians(rng.uniform(25,60)); acc=np.zeros_like(im); P=Image.fromarray(im.astype(np.uint8))
        for t in np.linspace(-sp/2,sp/2,11):
            c,s=np.cos(-t),np.sin(-t); acc+=np.asarray(P.transform((N,N),Image.AFFINE,(c,-s,E[0]-c*E[0]+s*E[1],s,c,E[1]-s*E[0]-c*E[1]),Image.BILINEAR),np.float32)
        d=np.hypot(xx-E[0],yy-E[1]); a=np.abs((np.arctan2(yy-E[1],xx-E[0])-a0+np.pi)%(2*np.pi)-np.pi); wd=sp/2+.3
        m=(np.clip((R*1.5-d)/4+1,0,1)*np.clip((wd-a)*8,0,1)*np.clip(d/(R*.25+1),0,1))[...,None]; out=out*(1-m)+acc/11*m
    return out
if __name__=='__main__':
    X=np.load('data/val.x.npy',mmap_mode='r'); L=np.load('data/val.npz'); cl=[];sm=[];K=[]
    for i in range(len(L['k'])):
        r=np.random.default_rng(i); im,k,_=warp(np.asarray(X[i]),L['k'][i],L['o'][i],r,False); K.append(k); cl.append(im.round().astype(np.uint8)); sm.append(smear(im,k,r).round().clip(0,255).astype(np.uint8))
    K=np.stack(K)
    A=np.stack([arc(cl[i].astype(np.float32),K[i],np.random.default_rng(i+9)).round().clip(0,255).astype(np.uint8) for i in range(len(cl))])
    for p in sys.argv[1:]:
        it=Interpreter(p,num_threads=1); it.allocate_tensors(); a,b=it.get_input_details()[0]['index'],it.get_output_details()[0]['index']; print(p)
        for q,Z in(('clean',cl),('smear',sm),('swing',A),('dim',[np.clip(x*.3+np.random.default_rng(j).normal(0,8,x.shape),0,255).round().astype(np.uint8) for j,x in enumerate(cl)])):
            R=[]
            for x in Z: it.set_tensor(a,x[None]); it.invoke(); R.append(it.get_tensor(b)[0,0].copy())
            show('  '+q,score(np.stack(R),K))
