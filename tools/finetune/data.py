"""python data.py train|val IMAGES OUT [SKIP] : downloads COCO people and crops them the way the app does."""
import json,random,sys,io,os,time,urllib.request,numpy as np
from concurrent.futures import ThreadPoolExecutor
from PIL import Image
SZ=320; MARGIN=1.45
def half_of(k):                      # the app's MoveNetCrop.next, in pixels
    c=(k[11,:2]+k[12,:2])/2; v=k[:,2]>0; d=np.abs(k[:,:2]-c)
    t=d[[5,6,11,12]].max(0); b=d[v].max(0)
    return c,max(t[0]*1.9,t[1]*1.9,b[0]*1.2,b[1]*1.2)
def pick(split):
    J=json.load(open(f'data/annotations/person_keypoints_{split}2017.json')); by={}
    im={i['id']:i for i in J['images']}
    for a in J['annotations']: by.setdefault(a['image_id'],[]).append(a)
    out=[]
    for i,A in by.items():
        for n,a in enumerate(A):
            if a['iscrowd'] or a['num_keypoints']<9: continue
            k=np.array(a['keypoints'],float).reshape(17,3)
            if not (k[[5,6,11,12],2]>0).all() or not (k[[9,10],2]==2).any(): continue
            c,h=half_of(k)
            if h<70: continue
            out.append((i,im[i]['file_name'],n,c,h))
    return J,by,out
def get(url):
    for t in range(4):
        try: return urllib.request.urlopen(url,timeout=30).read()
        except Exception: time.sleep(1+t)
def build(split,nimg,out,skip=0):
    J,by,P=pick(split); print(split,'people',len(P),flush=True)
    imgs=sorted({p[0] for p in P}); random.Random(1).shuffle(imgs); keep=set(imgs[skip:skip+nimg]); g={}
    for p in P:
        if p[0] in keep: g.setdefault(p[0],[]).append(p)
    def one(item):
        i,ps=item; b=get(f'http://images.cocodataset.org/{split}2017/{ps[0][1]}')
        if b is None: return []
        try: im=Image.open(io.BytesIO(b)).convert('RGB')
        except Exception: return []
        r=[]
        for _,_,n,c,h in ps[:3]:
            L=h*MARGIN; s=SZ/(2*L)
            o=im.transform((SZ,SZ),Image.AFFINE,(1/s,0,c[0]-L,0,1/s,c[1]-L),Image.BILINEAR) if s>.7 else im.crop([int(round(v)) for v in(c[0]-L,c[1]-L,c[0]+L,c[1]+L)]).resize((SZ,SZ),Image.BILINEAR)
            def tr(a):
                k=np.array(a['keypoints'],np.float32).reshape(17,3); k[:,:2]=(k[:,:2]-[c[0]-L,c[1]-L])*s; return k
            A=by[i]; oth=[tr(a) for m,a in enumerate(A) if m!=n and a['num_keypoints']>0][:6]
            O=np.zeros((6,17,3),np.float32)
            if oth: O[:len(oth)]=oth
            r.append((np.asarray(o,np.uint8),tr(A[n]),O))
        return r
    n=0; cap=int(nimg*1.7); X=np.lib.format.open_memmap(out+'.x.npy','w+',np.uint8,(cap,SZ,SZ,3)); K=[];O=[]
    items=list(g.items())
    with ThreadPoolExecutor(32) as ex:
        for q in range(0,len(items),256):
            for r in ex.map(one,items[q:q+256]):
                for x,k,o in r:
                    if n<cap: X[n]=x; K.append(k); O.append(o); n+=1
            print(q,n,flush=True)
    X.flush(); np.savez(out+'.npz',k=np.stack(K),o=np.stack(O)); print('done',n,flush=True)
build(sys.argv[1],int(sys.argv[2]),sys.argv[3],int(sys.argv[4]) if len(sys.argv)>4 else 0)
