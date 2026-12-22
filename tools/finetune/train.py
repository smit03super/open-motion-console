"""python train.py MINUTES LEARNING_RATE NAME [START.pt] -> data/NAME.pt.
With START, that model is also the teacher. Uses data/more too, if downloaded. See README.md."""
import sys
import numpy as np,torch,time,os,torch.nn.functional as F,copy
from common import *; from net import Net
MIN=float(sys.argv[1]); LR=float(sys.argv[2]); NAME=sys.argv[3]; BS=24
torch.set_num_threads(4); torch.manual_seed(0)
M='stock/movenet_lightning.tflite'
set_decoder(M)
parts=[q for q in('data/train','data/more') if os.path.exists(q+'.npz')]; Ls=[np.load(q+'.npz') for q in parts]; Xs=[np.load(q+'.x.npy',mmap_mode='r') for q in parts]
K,O=(np.concatenate([l[q] for l in Ls]) for q in('k','o')); n=len(K); NV=600; first=len(Ls[0]['k'])
class Photos:
    def __getitem__(s,i): return Xs[0][i] if i<first else Xs[1][i-first]
X=Photos()
print('train people',n-NV,flush=True)
class DS(torch.utils.data.IterableDataset):
    def __iter__(s):
        w=torch.utils.data.get_worker_info(); rng=np.random.default_rng(int(time.time())+w.id)
        while True:
            i=int(rng.integers(NV,n)); im,k,o=warp(np.asarray(X[i]),K[i],O[i],rng,True); ref=im.astype(np.float32); im=degrade(im,rng)
            if rng.random()<.5: im=smear(im,k,rng,5,28)
            yield ref,im.astype(np.float32),k.astype(np.float32),o.astype(np.float32)
dl=iter(torch.utils.data.DataLoader(DS(),BS,num_workers=2,prefetch_factor=4))
net=Net(M); t0=Net(M).eval()
if len(sys.argv)>4: t0.load_state_dict(torch.load(sys.argv[4]))
for p in t0.parameters(): p.requires_grad_(False)
if len(sys.argv)>4: net.load_state_dict(torch.load(sys.argv[4]))
ema=copy.deepcopy(net.state_dict())
# held-out slice of the training photos picks the checkpoint; the test photos are never looked at here
V=[];VB=[];VK=[]
for i in range(NV):
    r=np.random.default_rng(i); im,k,_=warp(np.asarray(X[i]),K[i],O[i],r,False); V.append(im);VB.append(smear(im,k,r));VK.append(k)
V,VB,VK=[np.stack(a).astype(np.float32) for a in(V,VB,VK)]
def ev(m):
    with torch.no_grad(): return [score(torch.cat([decode(*m(torch.tensor(Z[i:i+50]))) for i in range(0,NV,50)]).numpy(),VK) for Z in(V,VB)]
def key(r): return sum(r[q]['wrist'][0]+r[q]['wrist'][1]+.5*(r[q]['elbow'][0]+r[q]['body'][1]+r[q]['legs'][0]) for q in(0,1))
a=ev(net); show('stock val clean',a[0]); show('stock val blur',a[1]); best=key(a); print('key',best,flush=True)
opt=torch.optim.AdamW(net.parameters(),lr=LR,weight_decay=1e-5)
W=torch.ones(17); W[[9,10]]=2.5; W[[7,8]]=1.5
yy,xx=torch.meshgrid(G,G,indexing='ij'); start=time.time(); it=0; lt=start; run=0
while (el:=time.time()-start)<MIN*60:
    f=el/(MIN*60); lr=LR*min(1,(it+1)/100)*(.5+.5*np.cos(np.pi*f))+LR*.02
    for g in opt.param_groups: g['lr']=lr
    ref,im,k,o=next(dl); B=len(im); k=k/4; o=o/4; k[...,2]*=4; o[...,2]*=4
    c,h,of,rg=net(im)
    with torch.no_grad(): tc,th,tof,trg=t0(ref); tp=decode(tc,th,tof,trg)
    A=torch.cat([k[:,None],o],1); vis=(A[...,2]>0)&(A[...,0]>=0)&(A[...,0]<48)&(A[...,1]>=0)&(A[...,1]<48)
    tor=((k[:,5,:2]+k[:,6,:2]-k[:,11,:2]-k[:,12,:2])/2).norm(dim=-1).clamp(5,30); sg=(tor*.07).clamp(.8,1.8).view(B,1,1,1,1)
    d2=(xx-A[...,0][...,None,None].floor())**2+(yy-A[...,1][...,None,None].floor())**2
    T=(torch.exp(-d2/(2*sg**2))*vis[...,None,None]).amax(1)
    lab=(k[...,2]>0)&vis[:,0]; p=h.sigmoid().clamp(1e-4,1-1e-4); pos=T>.99
    fl=-(torch.where(pos,(1-p)**2*p.log(),(1-T)**4*p**2*(1-p).log())).sum((2,3))
    # Where the stock model reads the sharp photo correctly (or nobody labelled it), copy its answer; elsewhere learn the label.
    err=((tp[...,1]*48-k[...,0])**2+(tp[...,0]*48-k[...,1])**2).sqrt()/tor[:,None]; good=~lab|(err<.15)
    q=th.sigmoid(); hp=h.sigmoid().clamp(1e-4,1-1e-4); qf=-((q*hp.log()+(1-q)*(1-hp).log())*(hp-q)**2).sum((2,3))
    l1=((fl*(.15*good+.6*~good))*W*lab).sum()/B/6; l2=(qf*good*W).sum()/B*2+F.mse_loss(c.sigmoid(),tc.sigmoid(),reduction='sum')/B*.5
    b=torch.arange(B)[:,None]; J=torch.arange(17)[None]; ofr=of.view(B,17,2,48,48); lo=0
    gx,gy=k[...,0].clamp(0,47.9),k[...,1].clamp(0,47.9)
    for dy in(-1,0,1):
        for dx in(-1,0,1):
            cy=(gy.floor()+dy).clamp(0,47); cx=(gx.floor()+dx).clamp(0,47)
            e=(ofr[b,J,0,cy.long(),cx.long()]-(gy-cy)).abs()+(ofr[b,J,1,cy.long(),cx.long()]-(gx-cx)).abs(); lo=lo+(e*W*lab).sum()/lab.sum()*(1. if dy==dx==0 else .25)
    ci=(tc.sigmoid()[:,0]*decode.w).flatten(1).argmax(1); cy,cx=ci//48,ci%48; R=rg[torch.arange(B),:,cy,cx].view(B,17,2)
    lr_=(F.smooth_l1_loss(torch.stack([R[...,0]+cy[:,None],R[...,1]+cx[:,None]],-1),torch.stack([gy,gx],-1),reduction='none').sum(-1)*W*lab).sum()/lab.sum()
    loss=l1+l2+.5*lo+.15*lr_+.02*((of-tof).abs()*q.repeat_interleave(2,1)).sum()/B
    opt.zero_grad(); loss.backward(); torch.nn.utils.clip_grad_norm_(net.parameters(),5.); opt.step(); it+=1; run+=.02*(loss.item()-run)
    dcy=min(.998,(1+it)/(10+it))
    with torch.no_grad():
        for q,v in net.state_dict().items(): ema[q].mul_(dcy).add_(v,alpha=1-dcy)
    if it==20: print('sec/iter',(time.time()-start)/20,flush=True)
    if time.time()-lt>300 or time.time()-start>=MIN*60:
        lt=time.time(); m=copy.deepcopy(net); m.load_state_dict(ema); r=ev(m); s=key(r); print(f'--- it {it} {el/60:.1f}min loss {run:.2f} key {s:.1f}'+(' *' if s>best else '')); show('clean',r[0]); show('blur',r[1])
        if s>best: best=s; torch.save(ema,f'data/{NAME}.pt')
