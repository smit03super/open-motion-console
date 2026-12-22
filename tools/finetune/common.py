"""Cropping, blur, decoding and scoring shared by training and evaluation."""
import numpy as np,torch
from PIL import Image
SZ=320;MARGIN=1.45;N=192
FL=[0,2,1,4,3,6,5,8,7,10,9,12,11,14,13,16,15]
def warp(x,k,o,rng,train):
    """Stored crop -> 192 input. Eval: the app's exact crop, slightly off as after one frame of movement."""
    if train: sc=np.exp(rng.uniform(-.22,.25)); rot=np.radians(rng.normal(0,8)); sh=rng.normal(0,.05,2)
    else: sc=1.;rot=0.;sh=rng.normal(0,.03,2)
    half=SZ/2/MARGIN*sc; c=SZ/2+sh*2*half; a=2*half/N; co,si=np.cos(rot)*a,np.sin(rot)*a
    A=np.array([[co,-si,c[0]-co*N/2+si*N/2],[si,co,c[1]-si*N/2-co*N/2]])
    im=np.asarray(Image.fromarray(x).transform((N,N),Image.AFFINE,A.flatten(),Image.BILINEAR),np.float32)
    B=np.linalg.inv(np.vstack([A,[0,0,1]]))
    def t(q):
        q=q.copy(); s=q.shape; p=q.reshape(-1,3); p[:,:2]=p[:,:2]@B[:2,:2].T+B[:2,2]; return p.reshape(s)
    k,o=t(k),t(o)
    if train and rng.random()<.5:
        im=im[:,::-1]
        for q in(k,o): q[...,0]=N-q[...,0]
        k=k[FL]; o=o[:,FL]
    return np.ascontiguousarray(im),k,o
def smear(im,k,rng,lo=8,hi=26):
    """Fast swing: each forearm and hand smeared along a random direction, sharp body and room."""
    out=im.copy(); yy,xx=np.mgrid[0:N,0:N]
    for w,e in((9,7),(10,8)):
        if k[w,2]==0: continue
        L=rng.uniform(lo,hi); th=rng.uniform(0,np.pi); n=9; acc=np.zeros_like(im)
        for t in np.linspace(-.5,.5,n):
            acc+=np.roll(im,(int(round(t*L*np.sin(th))),int(round(t*L*np.cos(th)))),(0,1))
        W=k[w,:2]; E=k[e,:2] if k[e,2]>0 else W; h=W+(W-E)*.3; r=max(np.hypot(*(W-E))*.45,L*.5,9)
        d=np.minimum((xx-W[0])**2+(yy-W[1])**2,(xx-h[0])**2+(yy-h[1])**2); m=np.exp(-np.maximum(np.sqrt(d)-r,0)**2/(2*(r*.35)**2))[...,None]
        out=out*(1-m)+acc/n*m
    return out
def degrade(im,rng):
    if rng.random()<.3: q=int(rng.integers(80,160)); im=np.asarray(Image.fromarray(im.clip(0,255).astype(np.uint8)).resize((q,q),Image.BILINEAR).resize((N,N),Image.BILINEAR),np.float32)
    im=im*rng.uniform(.3,1.25)+rng.uniform(-10,12); im=im*rng.uniform(.93,1.07,3)
    if rng.random()<.5: im=im+rng.normal(0,rng.uniform(2,14),im.shape)
    return im.clip(0,255)
G=torch.arange(48).float()
def decode(c,h,o,r):
    B=c.shape[0]; w=decode.w
    i=(c.sigmoid()[:,0]*w).flatten(1).argmax(1); cy,cx=i//48,i%48; b=torch.arange(B)
    reg=r[b,:,cy,cx].reshape(B,17,2); py=reg[...,0]+cy[:,None]; px=reg[...,1]+cx[:,None]
    d=((G.view(1,1,48,1)-py[...,None,None])**2+(G.view(1,1,1,48)-px[...,None,None])**2).sqrt()
    H=h.sigmoid(); j=(H/(d+decode.eps)).flatten(2).argmax(2); y,x=j//48,j%48
    of=o.reshape(B,17,2,48,48); J=torch.arange(17)
    oy=of[b[:,None],J,0,y,x]; ox=of[b[:,None],J,1,y,x]
    return torch.stack([(y+oy)/48,(x+ox)/48,H[b[:,None],J,y,x]],-1)
def set_decoder(path):
    """The stock graph's fixed centre weighting and distance constant."""
    import tflite
    m=tflite.Model.GetRootAsModel(open(path,'rb').read(),0); g=m.Subgraphs(0)
    def half(op): return np.frombuffer(m.Buffers(g.Tensors(int(g.Operators(op).Inputs(0))).Buffer()).DataAsNumpy().tobytes(),np.float16).astype(np.float32)
    decode.w=torch.tensor(half(218)).reshape(48,48); decode.eps=float(half(268)[0])
def score(P,K):
    """P: n,17,(y,x,s) 0..1; K pixels in 192. Error as a share of torso length."""
    t=np.hypot(*((K[:,5,:2]+K[:,6,:2]-K[:,11,:2]-K[:,12,:2])/2).T).clip(20); e=np.hypot(P[...,1]*N-K[...,0],P[...,0]*N-K[...,1])/t[:,None]; v=K[...,2]==2
    v&=(K[...,0]>0)&(K[...,0]<N)&(K[...,1]>0)&(K[...,1]<N); r={}
    for n,J in(('wrist',[9,10]),('elbow',[7,8]),('body',[5,6,11,12]),('legs',[13,14,15,16]),('all',range(17))):
        J=list(J); q=e[:,J][v[:,J]]; r[n]=((q<.2).mean()*100,(q<.1).mean()*100,np.median(q)*100)
    s=P[...,2][:,[9,10]][v[:,[9,10]]]; r['wrist seen%']=(s>=.2).mean()*100
    return r
def show(n,r): print(f"{n:22s}",' '.join(f"{k} {v[0]:.1f}/{v[1]:.1f}/{v[2]:.1f}" for k,v in r.items() if isinstance(v,tuple)),f"seen {r['wrist seen%']:.1f}",flush=True)
