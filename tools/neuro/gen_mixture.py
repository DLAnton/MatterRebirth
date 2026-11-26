# Резонирующая смесь в языке ядра (Антон 22.11: рядом с ядром прежняя смесь «выглядит блекло»; выбран вариант F
# листа mixture_v2: однородная горка, бирюзовая вершина и фиолетовое подножие, как переход в ядре, контур ядра,
# блик сверху-слева, лёгкое зерно порошка и семь одиночных крупинок ингредиентов; по ней вразнобой вспыхивают
# пять искр — лист mixture_v3, Антон: «Давай его!»). Полоса 64 кадра + .mcmeta, как у ядра.
# -> src/main/resources/assets/matterrebirth/textures/items/resonant_mixture.png (или в папку из аргумента)
import math, os, random, sys
from PIL import Image
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import gen_core as C

RES = os.path.join(HERE, '..', '..', 'src', 'main', 'resources', 'assets', 'matterrebirth', 'textures', 'items')
SHAPE = '''
................
................
................
.......##.......
......####......
.....######.....
....########....
...##########...
..############..
..############..
..############..
...##########...
....########....
......####......
................
................'''.split()
M = {(x, y) for y in range(16) for x in range(16) if SHAPE[y][x] == '#'}
EDGE = {(x, y) for (x, y) in M if any((x + a, y + b) not in M for a, b in ((1, 0), (-1, 0), (0, 1), (0, -1)))}
xs = [x for x, _ in M]; ys = [y for _, y in M]
CX, CY = (min(xs) + max(xs) + 1) / 2, (min(ys) + max(ys) + 1) / 2
TOP = {x: min(y for (xx, y) in M if xx == x) for x in set(xs)}
RAMP = [(56, 16, 96), (88, 28, 140), (60, 90, 170), (0, 168, 178), (70, 240, 228), (215, 255, 250)]
SPECK = [(176, 52, 72), (226, 86, 100)]
SPARKS = [(6, 7, 0.0), (9, 9, 0.37), (5, 11, 0.71), (10, 12, 0.18), (8, 11, 0.55)]  # x, y, фаза


def tex():
    rnd = random.Random(22112026)
    noise = {q: rnd.random() for q in sorted(M)}
    specks = set(rnd.sample(sorted(M - EDGE), 7))
    im = Image.new('RGBA', (16, 16), (0, 0, 0, 0))
    p = im.load()
    for (x, y) in M:
        dx, dy = x + 0.5 - CX, y + 0.5 - CY
        if (x, y) in EDGE:  # контур как у ядра: тёмно-фиолетовый, светлее со стороны света
            c = (92, 50, 150) if dx + dy < -2 else (62, 26, 108) if dx + dy < 3 else (44, 16, 78)
        else:
            depth = (y - TOP[x]) / 6.0
            lit = 0.62 - 0.55 * depth + (-dx - dy) * 0.05 + 0.10 * (C.field(x * 0.6 + 3, y * 0.6 + 9) - 0.5) + 0.24 * (noise[(x, y)] - 0.5)
            lit += 0.45 * math.exp(-((dx + 1.6) ** 2 + (dy + 1.2) ** 2) / 3.0)  # блик
            k = 0 if lit < 0.12 else 1 if lit < 0.32 else 2 if lit < 0.52 else 3 if lit < 0.72 else 4 if lit < 0.92 else 5
            c = RAMP[k]
            if k < 5 and (x, y) in specks:
                c = SPECK[(x * 7 + y * 3) % len(SPECK)]
        p[x, y] = c + (255,)
    return im


def frame(i, base):
    t = i / C.N * 2 * math.pi
    im = base.copy()
    p = im.load()
    for (sx, sy, ph) in SPARKS:
        a = (0.5 + 0.5 * math.cos(t - ph * 2 * math.pi)) ** 4
        for (x, y) in ((sx, sy), (sx + 1, sy), (sx - 1, sy), (sx, sy + 1), (sx, sy - 1)):
            if (x, y) not in M or (x, y) in EDGE:
                continue
            c = p[x, y][:3]
            p[x, y] = (C.lerp(c, (255, 255, 255), a) if (x, y) == (sx, sy) else C.lerp(c, C.INNER[5], a * 0.8)) + (255,)
    return im


if __name__ == '__main__':
    out = sys.argv[1] if len(sys.argv) > 1 else RES
    base = tex()
    s = Image.new('RGBA', (16, 16 * C.N), (0, 0, 0, 0))
    for i in range(C.N):
        s.alpha_composite(frame(i, base), (0, 16 * i))
    s.save(os.path.join(out, 'resonant_mixture.png'))
    open(os.path.join(out, 'resonant_mixture.png.mcmeta'), 'w').write('{\n  "animation": {\n    "frametime": 1,\n    "interpolate": true\n  }\n}\n')
    print('ok')
