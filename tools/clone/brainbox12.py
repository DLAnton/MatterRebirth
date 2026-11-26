"""Мозг клона коробками с текстурой (вариант, выбранный 21.11: «простые кубические формы»).
Коробки — brain12.BOXES (левая сторона и середина), правые получают свои участки атласа (без зеркала: узор извилин
у полушарий разный, иначе спереди проступает «лицо»). Текстура 4 текселя на пиксель клона, как оболочки.
Свет на текстуру не запекается: тень граней даёт рендер, как у всех моделей Minecraft; светлая фаска по верхнему ряду боков.
  out/v12box/clone_brain.png         атлас 256x128
  out/v12box/clone_brain_boxes.json  [[x0, y0, z0, x1, y1, z1, u, v, [скрытые грани]], ...] в пикселях клона
Скрытые грани (закрыты соседней коробкой целиком) в модели не рисуются: 'top','bottom','west','east','north','south'.
Запуск: python3 brainbox12.py"""
import json, math, os
from PIL import Image
import brain12 as B

K = 4
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'out', 'v12box')
NERVE_HI, NERVE_MAIN = (0xf6, 0xee, 0xe6), (0xe2, 0xd2, 0xbe)
P = B.PALETTE

def boxes():
    out = []
    for kind, a, b, mir in B.BOXES:
        out.append((kind, a, b))
        if mir:
            out.append((kind, (-b[0], a[1], a[2]), (-a[0], b[1], b[2])))
    return out

def covered(bx, face, all_):
    """грань целиком закрыта другой коробкой вплотную"""
    kind, a, b = bx
    ax = {'west': 0, 'east': 0, 'bottom': 1, 'top': 1, 'north': 2, 'south': 2}[face]
    pos = a[ax] if face in ('west', 'bottom', 'north') else b[ax]
    o = [i for i in range(3) if i != ax]
    for k2, a2, b2 in all_:
        if (k2, a2, b2) == bx:
            continue
        if (a2[ax] < pos <= b2[ax] if face in ('west', 'bottom', 'north') else a2[ax] <= pos < b2[ax]) and \
                all(a2[i] <= a[i] and b[i] <= b2[i] for i in o):
            return True
    return False

def line(p):
    S, HW, e = 1.5, .13, .05          # реже и тоньше, чем на объёмном: длинные извилистые линии в тексель
    ax, y, z = abs(p[0]) + (5.3 if p[0] < 0 else 0), p[1], p[2]
    g = B.gyri(ax, y, z)
    gr = math.sqrt(sum(((B.gyri(*(q + e * (i == c) for i, q in enumerate((ax, y, z)))) - g) / e) ** 2 for c in range(3)))
    return abs(g / S - round(g / S)) * S / max(gr, 1e-3) < HW

def texel(kind, face, p, j_top):
    if kind == 'st':
        return NERVE_HI if j_top else NERVE_MAIN
    if kind == 'cb':
        if face in ('top', 'bottom'):
            return P[2]
        return P[1] if round((p[1] - 25.75) * K) % 3 == 1 else P[2]           # листки мозжечка
    if face == 'bottom':
        return P[1] if line(p) else P[2]
    if abs(p[0]) < .25 and face in ('top', 'south', 'north'):
        return P[2]                                                         # щель между полушариями
    if j_top and face not in ('top',):
        return P[0]                                                         # фаска по верхнему ряду боков
    return P[0] if line(p) else P[1]

def main():
    os.makedirs(OUT, exist_ok=True)
    im = Image.new('RGBA', (256, 128), (0, 0, 0, 0)); px = im.load()
    all_ = boxes(); res = []; u = v = rowh = 0; faces_n = 0
    for bx in all_:
        kind, a, b = bx
        w, h, d = (round((b[i] - a[i]) * K) for i in range(3))
        W, H = 2 * (d + w), d + h
        if u + W > 256:
            u = 0; v += rowh; rowh = 0
        x0, y0, z0 = a; x1, y1, z1 = b
        F = [('top', (u + d, v, w, d), lambda i, j: (x0 + (i + .5) / K, y1, z0 + (j + .5) / K)),
             ('bottom', (u + d + w, v, w, d), lambda i, j: (x0 + (i + .5) / K, y0, z0 + (j + .5) / K)),
             ('west', (u, v + d, d, h), lambda i, j: (x0, y1 - (j + .5) / K, z0 + (i + .5) / K)),
             ('south', (u + d, v + d, w, h), lambda i, j: (x0 + (i + .5) / K, y1 - (j + .5) / K, z1)),
             ('east', (u + d + w, v + d, d, h), lambda i, j: (x1, y1 - (j + .5) / K, z1 - (i + .5) / K)),
             ('north', (u + 2 * d + w, v + d, w, h), lambda i, j: (x1 - (i + .5) / K, y1 - (j + .5) / K, z0))]
        hide = [f for f, _, _ in F if covered(bx, f, all_)]
        for f, (fu, fv, fw, fh), Pf in F:
            if f in hide:
                continue
            faces_n += 1
            for j in range(fh):
                for i in range(fw):
                    px[fu + i, fv + j] = texel(kind, f, Pf(i, j), j == 0 and f not in ('top', 'bottom')) + (255,)
        res.append([x0, y0, z0, x1, y1, z1, u, v, hide])
        u += W; rowh = max(rowh, H)
    assert v + rowh <= 128, v + rowh
    im.save(os.path.join(OUT, 'clone_brain.png'))
    json.dump(res, open(os.path.join(OUT, 'clone_brain_boxes.json'), 'w'))
    print('коробок', len(res), 'граней', faces_n, 'атлас занят до v', v + rowh)

if __name__ == '__main__':
    main()
