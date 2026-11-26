"""Проверка связности сосудов клона от сердца (21.11, по правилу Антона для нервов: без обрывков).
Артерии и вены проверяются отдельно: каждая сеть заливкой от сердца по пикселям оболочек clone_vessels (в 3D на коробках)
и вокселям объёма; соседство — ближе TOL пикселя. Сердце — две коробки, как в моде (CloneRenderer.heart).
Запуск: python3 checkv12.py"""
import math
from collections import defaultdict
import gen_layers12 as G
from check12 import shell_point, BOX

import heart12 as H
TOL = 0.40

def heart_points(step=.25):
    """поверхность коробок сердца (heart12)"""
    out = []
    for _, a, b in H.BOXES:
        n = [max(2, int((b[i] - a[i]) / step) + 1) for i in range(3)]
        for i in range(n[0]):
            for j in range(n[1]):
                for k in range(n[2]):
                    if 0 < i < n[0] - 1 and 0 < j < n[1] - 1 and 0 < k < n[2] - 1:
                        continue
                    q = [a[c] + (b[c] - a[c]) * (i, j, k)[c] / (n[c] - 1) for c in range(3)]
                    out.append(H.to_world(q))
    return out

def run(tol=TOL):
    A, V = G.vessels()
    TV, TN = G.inner()
    HV = G.head_vessels()
    vol = dict(TV.v); vol.update(HV.v)
    res = {}
    for name, L, cls in (('артерии', A, G.ART_C), ('вены', V, G.VEIN_C)):
        pts, tag = [], []
        for (part, i, j) in L.px:
            p = G.SHELL[part]
            pts.append(shell_point(part, p.a_of(i), p.y_of(j))); tag.append((part, round(p.a_of(i), 2), round(p.y_of(j), 2)))
        for k, val in vol.items():
            if val[2] == cls:
                pts.append(tuple((c + .5) / G.VX for c in k)); tag.append(('объём', None, None))
        n0 = len(pts)
        for p in heart_points():
            pts.append(p); tag.append(('сердце', None, None))
        cell = defaultdict(list)
        for n, p in enumerate(pts):
            cell[tuple(math.floor(c / tol) for c in p)].append(n)
        par = list(range(len(pts)))
        def f(a):
            while par[a] != a:
                par[a] = par[par[a]]; a = par[a]
            return a
        for key, ids in cell.items():
            near = [m for dx in (-1, 0, 1) for dy in (-1, 0, 1) for dz in (-1, 0, 1) for m in cell.get((key[0] + dx, key[1] + dy, key[2] + dz), ())]
            for n in ids:
                for m in near:
                    if m > n and math.dist(pts[n], pts[m]) <= tol:
                        ra, rb = f(n), f(m)
                        if ra != rb:
                            par[ra] = rb
        root = f(n0)
        groups = defaultdict(list)
        for n in range(n0):
            if f(n) != root:
                groups[f(n)].append(n)
        out = []
        for g, ids in sorted(groups.items(), key=lambda kv: -len(kv[1])):
            T = [tag[i] for i in ids]; P = [pts[i] for i in ids]
            sh = [(t[1], t[2]) for t in T if t[1] is not None]
            out.append((len(ids), sorted({t[0] for t in T}), [(round(min(p[c] for p in P), 2), round(max(p[c] for p in P), 2)) for c in range(3)], (min(sh), max(sh)) if sh else None))
        res[name] = (n0, out)
    return res

if __name__ == '__main__':
    for name, (n, out) in run().items():
        print(name, 'точек', n, '| обрывков', len(out))
        for o in out:
            print('  ', o)
