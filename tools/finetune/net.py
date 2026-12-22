import numpy as np,torch,torch.nn as nn,torch.nn.functional as F,tflite
from tflite import *
class Net(nn.Module):
    """The .tflite graph up to its four heads, as a trainable torch module."""
    def __init__(s,path):
        super().__init__(); s.m=m=tflite.Model.GetRootAsModel(bytearray(open(path,'rb').read()),0); g=m.Subgraphs(0); s.P=nn.ParameterDict(); s.ops=[]; s.src={}
        names={v:k for k,v in vars(tflite.BuiltinOperator).items() if isinstance(v,int)}; ty={0:np.float32,1:np.float16,2:np.int32}
        def const(i):
            t=g.Tensors(i); b=m.Buffers(t.Buffer())
            return b.DataAsNumpy().tobytes() and np.frombuffer(b.DataAsNumpy().tobytes(),ty[t.Type()]).reshape(t.ShapeAsNumpy() if t.ShapeLength() else ()) if b.DataLength() else None
        C={}
        for i in range(g.OperatorsLength()):
            o=g.Operators(i); c=m.OperatorCodes(o.OpcodeIndex()); n=names[max(c.BuiltinCode(),c.DeprecatedBuiltinCode())]; I=[int(v) for v in o.InputsAsNumpy()]; O=int(o.Outputs(0))
            if n=='DEQUANTIZE': C[O]=const(I[0]).astype(np.float32); s.src[O]=I[0]; continue
            if n in('LOGISTIC','ARG_MAX') or 255<=O<=266: continue
            def par(j,perm=None):
                k=str(j)
                if k not in s.P: s.P[k]=nn.Parameter(torch.tensor(C[j].copy() if perm is None else C[j].transpose(perm).copy()))
                return k
            if n in('CONV_2D','DEPTHWISE_CONV_2D'):
                q=(Conv2DOptions if n=='CONV_2D' else DepthwiseConv2DOptions)(); q.Init(o.BuiltinOptions().Bytes,o.BuiltinOptions().Pos)
                pass
                assert q.DilationHFactor()==1
                w=par(I[1],(0,3,1,2) if n=='CONV_2D' else (3,0,1,2)); b=par(I[2]); s.ops.append((n,I[0],O,w,b,q.StrideH(),q.FusedActivationFunction(),q.Padding()))
            elif n=='RESIZE_BILINEAR':
                q=ResizeBilinearOptions(); q.Init(o.BuiltinOptions().Bytes,o.BuiltinOptions().Pos); s.ops.append((n,I[0],O,q.AlignCorners(),q.HalfPixelCenters()))
            elif n in('ADD','SUB','MUL','DIV','CAST'): s.ops.append((n,I,O,[torch.tensor(C[j].copy()) if j in C else (torch.tensor(const(j).astype(np.float32)) if const(j) is not None else None) for j in I]))
            elif n=='CAST_': pass
            else: raise ValueError(n)
            if O==276: break
    def forward(s,x):                # NHWC 0..255 -> center, heat logits, offsets, regression (NCHW)
        V={}; first=True
        for op in s.ops:
            n=op[0]
            if n in('CONV_2D','DEPTHWISE_CONV_2D'):
                _,a,O,w,b,st,act,valid=op; v=V[a]; W=s.P[w]; k=W.shape[-1]; h=v.shape[-1]; p=max((-(-h//st)-1)*st+k-h,0) if not valid else 0
                if p: v=F.pad(v,(p//2,p-p//2,p//2,p-p//2))
                v=F.conv2d(v,W,s.P[b],stride=st,groups=1 if n=='CONV_2D' else W.shape[0]); V[O]=v.clamp(0,6) if act==3 else v.relu() if act==1 else v; assert act in(0,1,3)
            elif n=='RESIZE_BILINEAR':
                _,a,O,al,hp=op; v=V[a]; N=v.shape[-1]*2
                if hp: V[O]=F.interpolate(v,scale_factor=2,mode='bilinear',align_corners=False)
                elif al: V[O]=F.interpolate(v,scale_factor=2,mode='bilinear',align_corners=True)
                else:                # legacy: out i samples i/2
                    e=torch.cat([v,v[...,-1:]],-1); r=torch.stack([v,(v+e[...,1:])/2],-1).flatten(-2); e=torch.cat([r,r[...,-1:,:]],-2); V[O]=torch.stack([r,(r+e[...,1:,:])/2],-2).flatten(-3,-2)
            elif n=='CAST': V[op[2]]=x.permute(0,3,1,2)
            else:
                _,I,O,K=op; q=[]
                for j,c in zip(I,K):
                    if c is None: q.append(V[j] if j in V else x.permute(0,3,1,2))
                    else: q.append(c.reshape(1,-1,1,1) if c.numel()>1 else c)
                V[O]={'ADD':lambda a,b:a+b,'SUB':lambda a,b:a-b,'MUL':lambda a,b:a*b,'DIV':lambda a,b:a/b}[n](*q)
        return V[254],V[269],V[273],V[276]
