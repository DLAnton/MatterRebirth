"""Сердце клона коробками с текстурой (21.11.2026), в стиле мозга-коробок. Коробки и наклон — heart12.py.
Текстура 4 текселя на пиксель клона; свет не запекается (тень граней даёт рендер). На желудочках: венечная борозда
под предсердиями (узкий жир), передняя борозда с артерией к верхушке и задняя с веной, одна ветвь; без лент и полос.
  out/v12box/clone_heart.png         атлас 128x32
  out/v12box/clone_heart_boxes.json  {center, tilt, boxes: [[x0, y0, z0, x1, y1, z1, u, v, [скрытые грани]], ...]}
Запуск: python3 heartbox12.py"""
import json, os
from PIL import Image
import heart12 as H
from brainbox12 import covered

K = 4
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'out', 'v12box')
MUS = [(0xb0, 0x3c, 0x3e), (0x9a, 0x2c, 0x30), (0x7e, 0x20, 0x28)]     # мышца: фаска, основа, низ
ATR = [(0xa4, 0x38, 0x48), (0x8a, 0x26, 0x36)]                         # предсердия: фаска, основа
FAT = [(0xe4, 0xcc, 0x98), (0xcc, 0xae, 0x7c)]                         # жир в бороздах
ART = (0xe0, 0x48, 0x44)                                               # венечные артерии
VEIN = (0x58, 0x46, 0x8c)                                              # вены сердца

def groove_x(y):
    """передняя межжелудочковая борозда: сверху у середины, вниз к верхушке (влево, +x)"""
    return -0.1 + 0.32 * (1.0 - y)

def texel(kind, face, p, j):
    x, y, z = p
    if kind in ('ra', 'la'):
        return ATR[0] if j == 0 and face not in ('top', 'bottom') else ATR[1]
    if face == 'bottom':
        return MUS[2]
    if face == 'top':
        return FAT[1]                                                   # основание сосудов в жире
    side = face not in ('top', 'bottom')
    if kind == 'v' and side and j == 0:
        return FAT[1]                                                   # венечная борозда: узкий жир под предсердиями
    if face == 'south':
        d = abs(x - groove_x(y))
        if d < .13:
            return ART
        if d < .38 and x < groove_x(y):
            return FAT[1]                                               # жир вдоль артерии с одной стороны
        t = x - groove_x(.2)                                            # диагональная ветвь
        if 0 < t < 1.0 and abs(y - (.2 - .8 * t)) < .13 and kind == 'v':
            return ART
    if face == 'north' and kind == 'v':
        d = abs(x + .3)
        if d < .13:
            return VEIN
    return MUS[0] if j == 0 and kind == 'ap' else MUS[1]

def main():
    os.makedirs(OUT, exist_ok=True)
    im = Image.new('RGBA', (128, 32), (0, 0, 0, 0)); px = im.load()
    all_ = H.BOXES; res = []; u = v = rowh = 0; faces_n = 0
    for bx in all_:
        kind, a, b = bx
        w, h, d = (round((b[i] - a[i]) * K) for i in range(3))
        W, Hh = 2 * (d + w), d + h
        if u + W > 128:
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
                    px[fu + i, fv + j] = texel(kind, f, Pf(i, j), j if f not in ('top', 'bottom') else -1) + (255,)
        res.append([x0, y0, z0, x1, y1, z1, u, v, hide])
        u += W; rowh = max(rowh, Hh)
    assert v + rowh <= 32, v + rowh
    im.save(os.path.join(OUT, 'clone_heart.png'))
    json.dump({'center': H.CENTER, 'tilt': H.TILT, 'boxes': res}, open(os.path.join(OUT, 'clone_heart_boxes.json'), 'w'))
    print('коробок', len(res), 'граней', faces_n, 'атлас занят до v', v + rowh, 'скрыто', [r[8] for r in res])

if __name__ == '__main__':
    main()
