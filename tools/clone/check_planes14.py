"""Проверка мерцания клона (Антон 22.11): нет ли граней на одной плоскости у того, что рисуется одновременно, —
кости, оболочки нервов и сосудов, мозг, объём (сосуды, нервы, органы, в том числе друг с другом) и изнанки при росте. Повторяет геометрию
CloneRenderer: BONES (BONE_GAP, BONE_IN, HEAD_IN, RIB_IN, RIB_SIDE_IN), оболочки (shell, NERVE_SHELL, VESSEL_SHELL), мозг (BRAIN_GROW),
изнанку на INSET. Полная проверка по настоящему коду отрисовки — ClaudeDevEnv MatterRebirth/tools/geocheck. Печатает пары ближе 0,03 пикселя клона и итог: пар на одной плоскости (зазор < 0,01) должно быть 0.
  python tools/clone/check_planes14.py [clone_inner.json]"""
import json, sys, os
from collections import defaultdict
HERE = os.path.dirname(os.path.abspath(__file__))
SRC = sys.argv[1] if len(sys.argv) > 1 else os.path.join(HERE, '..', '..', 'src', 'main', 'resources', 'assets', 'matterrebirth', 'models', 'entity', 'clone_inner.json')
EPS = 0.06  # всё ближе 1/16 — в отчёт
def boxfaces(name, x0,y0,z0,x1,y1,z1, skip=()):
    out=[]
    for ax,(lo,hi) in enumerate(((x0,x1),(y0,y1),(z0,z1))):
        o=[a for a in range(3) if a!=ax]
        r=((x0,x1),(y0,y1),(z0,z1))
        for s,p in ((-1,lo),(1,hi)):
            out.append((name,ax,s,p,r[o[0]],r[o[1]]))
    return out
G=0.125; E=0.0625; NS=0.0625; VS=0.1875; HS=0; BG=0.0625; INSET=0.03125
HI=0.375; RI=0.3125; RS=0.375   # череп и рёбра внутри оболочек (22.11 «вены под мышцы»)
SK=[(-4+HI,24-G,-4+HI,4-HI,32-HI,4-HI),(-4+RS,12+G,-2+RI,4-RS,24-G,2-RI),(-6+E,12+G,-1+E,-4+RS,24-G,1-E),(4-RS,12+G,-1+E,6-E,24-G,1-E),
    (-3+E,G,-1+E,-1-E,12+G,1-E),(1+E,G,-1+E,3-E,12+G,1-E)]
SKIP={1:[(1,1)],2:[(0,1)],3:[(0,-1)],4:[(1,1)],5:[(1,1)]}
SH=[(-3.75,24.5,-3.75,7.5,7.25,7.5),(-3.75,11.75,-1.75,7.5,11.75,3.5),(-6.25,12,-1.25,2.5,12,2.5),(3.75,12,-1.25,2.5,12,2.5),(-3.25,0,-1.25,2.5,12,2.5),(0.75,0,-1.25,2.5,12,2.5)]
PN=['head','body','armR','armL','legR','legL']
sets=defaultdict(list)
for i,b in enumerate(SK):
    for f in boxfaces('skel.'+PN[i],*b):
        if (f[1],f[2]) in SKIP.get(i,[]): continue
        sets['skel'].append(f)
        sets['skelIn'].append((f[0]+'.in',f[1],f[2],f[3]-f[2]*INSET,f[4],f[5]))
for inf0,nm in ((NS,'nshell'),(VS,'vshell')):
    for i,(x,y,z,w,h,d) in enumerate(SH):
        inf=inf0+(HS if i==0 else 0)
        sets[nm]+=boxfaces(nm+'.'+PN[i],x-inf,y-inf,z-inf,x+w+inf,y+h+inf,z+d+inf)
for b in json.load(open(SRC.replace('clone_inner','clone_brain_boxes'))):
    sets['brain']+=boxfaces('brain',*[c-BG for c in b[:3]],*[c+BG for c in b[3:6]])
J=json.load(open(SRC)); v=J['vox']
for key in ('vessels','nerves','vesselsOut','nervesOut','organs'):
    for e in J[key]:
        d,p,a0,b0,la,lb,c=e[:7]; ax=0 if d<2 else 1 if d<4 else 2; s=1 if d%2==0 else -1
        ra=(a0/v,(a0+la)/v); rb=(b0/v,(b0+lb)/v); pp=p/v
        sets[key].append((key,ax,s,pp,ra,rb))
        sets[key+'In'].append((key+'.in',ax,s,pp-s*INSET,ra,rb))
def ov(a,b): return min(a[1],b[1])-max(a[0],b[0])
def pairs(A,B,same=False):
    res=defaultdict(float)
    idx=defaultdict(list)
    for f in sets[B]: idx[(f[1],round(f[3]*8))].append(f)
    for i,f in enumerate(sets[A]):
        for dp in (-1,0,1):
            for g in idx.get((f[1],round(f[3]*8)+dp),[]):
                if same and g is f: continue
                if abs(g[3]-f[3])>EPS: continue
                if same and (f[0]==g[0]): continue
                o1=ov(f[4],g[4]); o2=ov(f[5],g[5])
                if o1>1e-6 and o2>1e-6:
                    res[(f[0],g[0],'xyz'[f[1]],round(f[3],3),round(g[3],3),f[2],g[2])]+=o1*o2
    return res
# stages: which sets coexist
combos=[('skel','skel'),('skel','nshell'),('skel','vshell'),('nshell','nshell'),('vshell','vshell'),('nshell','vshell'),
        ('brain','skel'),('brain','nshell'),('brain','vshell')]
for k in ('vessels','nerves','vesselsOut','nervesOut','organs'):
    combos += [(k,'skel'),(k,'nshell'),(k,'vshell'),(k,'brain'),(k+'In','nshell'),(k+'In','vshell'),(k+'In','brain')]
    if k in ('vesselsOut','nervesOut','organs'): combos.append((k,'skelIn'))
combos += [('skelIn','nshell'),('skelIn','vshell'),('skelIn','brain'),]
# объём с объёмом, что рисуется вместе: до органов и после (Антон 22.11 — вена касалась нерва)
combos += [('vessels','nerves'),('vesselsOut','nervesOut'),('organs','vesselsOut'),('organs','nervesOut')]
ZERO = 0; GAP = 9
for A,B in combos:
    r=pairs(A,B,A==B)
    for (fa,fb,ax,pa,pb,sa,sb) in r:
        GAP=min(GAP,abs(pa-pb)); ZERO+=abs(pa-pb)<0.01
    if not r: continue
    tot=sum(r.values()); print('== %s x %s : %d групп, площадь %.2f'%(A,B,len(r),tot))
    agg=defaultdict(float)
    for (fa,fb,ax,pa,pb,sa,sb),area in r.items():
        agg[(fa if A!=B or True else fa,fb,ax,pa,pb)]+=area
    for k2,area in sorted(agg.items(),key=lambda t:-t[1])[:12]: print('   ',k2,'%.2f'%area)
print('пар на одной плоскости: %d; самый малый зазор среди близких: %s' % (ZERO, '%.4f' % GAP if GAP < 9 else 'нет'))
