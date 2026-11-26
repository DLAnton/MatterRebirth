"""Проверка связности нервной системы клона (Антон 21.11: «несоединённых нервных окончаний не должно быть»).
Все нервы (пиксели оболочек clone_nerves в 3D-положении на коробках, воксели внутри туловища и головы) соединяются,
если их центры ближе TOL пикселя клона; заливка идёт от мозга. Всё, куда заливка не дошла, — обрывок.
Запуск: python3 check12.py  (печатает число обрывков и где они)."""
import math, sys
from collections import defaultdict
import gen_layers12 as G

TOL = 0.40
BOX = {'head': (-G.SHELL['head'].w / 2, G.SHELL['head'].ytop - G.SHELL['head'].h, -G.SHELL['head'].d / 2,
                G.SHELL['head'].w, G.SHELL['head'].h, G.SHELL['head'].d),
       'body': (-G.SHELL['body'].w / 2, G.SHELL['body'].ytop - G.SHELL['body'].h, -G.SHELL['body'].d / 2,
                G.SHELL['body'].w, G.SHELL['body'].h, G.SHELL['body'].d),
       'arm_r': (-6.25, 12, -1.25, 2.5, 12, 2.5), 'arm_l': (3.75, 12, -1.25, 2.5, 12, 2.5),
       'leg_r': (-3.25, 0, -1.25, 2.5, 12, 2.5), 'leg_l': (.75, 0, -1.25, 2.5, 12, 2.5)}

def shell_point(part, a, y):
    """a вокруг коробки: 0 = середина переда, плюс к +x (раскладка коробки Minecraft: запад, перёд, восток, зад)"""
    x0, y0, z0, w, h, d = BOX[part]
    cx, cz = x0 + w / 2, z0 + d / 2
    s = 1 if a >= 0 else -1
    a = abs(a)
    if a <= w / 2:
        return (cx + s * a, y, cz + d / 2)
    if a <= w / 2 + d:
        return (cx + s * w / 2, y, cz + d / 2 - (a - w / 2))
    return (cx + s * (w / 2 - (a - w / 2 - d)), y, cz - d / 2)

def points():
    pts, tag = [], []
    N = G.nerves()
    for (part, i, j) in N.px:
        p = G.SHELL[part]
        pts.append(shell_point(part, p.a_of(i), p.y_of(j))); tag.append(('shell', part, round(p.a_of(i), 2), round(p.y_of(j), 2)))
    TV, TN = G.inner()
    for k in TN.v:
        pts.append(tuple((c + .5) / G.VX for c in k)); tag.append(('body', None, None, None))
    BT = G.brain_vol()
    seeds = set()
    for k in BT.shape:                      # поверхность мозга (воксели или коробки) — корень дерева
        if any((k[0] + d[0], k[1] + d[1], k[2] + d[2]) not in BT.shape for d in G.DIRS):
            seeds.add(len(pts)); pts.append(tuple((c + .5) / G.VX for c in k)); tag.append(('brain', None, None, None))
    for k in BT.v:
        if k not in BT.shape:
            pts.append(tuple((c + .5) / G.VX for c in k)); tag.append(('head', None, None, None))
    return pts, tag, seeds

def components(pts):
    cell = defaultdict(list)
    for n, p in enumerate(pts):
        cell[tuple(math.floor(c / TOL) for c in p)].append(n)
    par = list(range(len(pts)))
    def f(a):
        while par[a] != a:
            par[a] = par[par[a]]; a = par[a]
        return a
    for key, ids in cell.items():
        near = [m for dx in (-1, 0, 1) for dy in (-1, 0, 1) for dz in (-1, 0, 1) for m in cell.get((key[0] + dx, key[1] + dy, key[2] + dz), ())]
        for n in ids:
            for m in near:
                if m > n and math.dist(pts[n], pts[m]) <= TOL:
                    ra, rb = f(n), f(m)
                    if ra != rb:
                        par[ra] = rb
    return f

def report():
    pts, tag, seeds = points()
    f = components(pts)
    root = {f(s) for s in seeds}
    groups = defaultdict(list)
    for n in range(len(pts)):
        if f(n) not in root:
            groups[f(n)].append(n)
    out = []
    for g, ids in sorted(groups.items(), key=lambda kv: -len(kv[1])):
        P = [pts[i] for i in ids]; T = [tag[i] for i in ids]
        bb = [(round(min(p[c] for p in P), 2), round(max(p[c] for p in P), 2)) for c in range(3)]
        parts = sorted({t[1] or t[0] for t in T})
        ay = [(t[2], t[3]) for t in T if t[0] == 'shell']
        out.append((len(ids), parts, bb, (min(ay), max(ay)) if ay else None))
    return out, len(pts)

if __name__ == '__main__':
    out, n = report()
    print('нервных точек', n, '| обрывков', len(out))
    for o in out:
        print(o)
