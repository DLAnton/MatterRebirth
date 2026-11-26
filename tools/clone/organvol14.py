"""Органы клона объёмом, пропорции по референсам Антона (21.11.2026, третья попытка; organvol13 — вторая).
От ключицы до таза: лёгкие до середины груди, печень и желудок под ними, поперечная ободочная чуть ниже рёбер,
тонкая кишка от неё до таза. Сердце и трубки груди и живота подняты на 1.5 пикселя (heart12.CENTER, gen_layers12.warp).
Воксели 1/4 пикселя, как сосуды: лёгкие конусом вокруг сердца от верхушек до купола диафрагмы, трахея с бронхами,
пищевод, печень клином под правым куполом, жёлчный пузырь, желудок буквой J с двенадцатиперстной кишкой,
селезёнка, поджелудочная, почки с надпочечниками и мочеточниками, тонкая кишка клубком петель,
толстая трубкой со вздутиями (слепая с червеобразным отростком, восходящая, поперечная, нисходящая, сигма, прямая),
мочевой пузырь.
Координаты клона: x (плюс = левая сторона клона), y (высота), z (плюс = перёд); туловище x -4..4, y 12..24, z -2..2.
Сосуды, нервы и сердце важнее органов: их воксели в органы не входят, грани органов к ним не рисуются.
  out/v12box/clone_organs_vol.json      {vox, organs: [[dir, p, a0, b0, la, lb, цвет]]} грани (для мода их пишет gen_clone14.py)
  out/v12box/clone_organs_palette.png   64x1, по 4 тона на орган
Запуск: MR_BRAIN_SHAPE=box python3 organvol14.py"""
import json, math, os, random
os.environ.setdefault('MR_BRAIN_SHAPE', 'box')
from PIL import Image
import gen_layers12 as G
import heart12

VX = G.VX
OUT = os.path.join(os.path.dirname(os.path.abspath(__file__)), 'out', 'v12box')
# тона: блик, основа, пятно, линия
PAL = [('lung',      'e49a9a', 'd07c80', 'c47078', '944a56'),
       ('liver',     'a8503e', '8c3a2e', '7e3228', '5e2220'),
       ('gall',      '8aa850', '6c8c3c', '5e7c34', '4a6228'),
       ('stomach',   'eab4a4', 'd89a8c', 'cc8e82', 'a8605a'),
       ('spleen',    '9a4a62', '7e3450', '72304a', '54203a'),
       ('pancreas',  'f0d098', 'dcb47c', 'd0a870', 'a88050'),
       ('kidney',    'c46a5a', '9c4238', '903a32', '6c2a24'),
       ('adrenal',   'e8b860', 'd09c48', 'c48e40', '9c6c2c'),
       ('bladder',   'f2d4c4', 'e2bca8', 'd8b09c', 'b48a78'),
       ('colon',     'eaa88c', 'd48a72', 'c87e68', '9a5848'),
       ('small',     'f2b4a6', 'e09888', 'd48c7e', 'a45e56'),
       ('trachea',   'f2e6d6', 'd8c4b0', 'ccb6a2', 'a08870'),
       ('esophagus', 'e2a49a', 'cc8a82', 'c07e78', '9a5c58'),
       ('ureter',    'f2e6d8', 'e0d0bc', 'd6c6b0', 'b4a088')]
ID = {p[0]: i for i, p in enumerate(PAL)}
GX, GY, GZ = range(-4 * VX + 1, 4 * VX - 1), range(12 * VX, 24 * VX), range(-2 * VX + 1, 2 * VX - 1)   # на 1/4 пикселя от стенки: не спорить с мышцами

def c(k):
    return tuple((k[i] + .5) / VX for i in range(3))

def mottle(p):
    x, y, z = p                                                   # крупные мягкие пятна, не рябь
    return math.sin(x * 1.9 + y * 2.3 + z * 1.3) + math.sin(x * 2.7 - y * 1.6 + z * 2.2) + math.sin(x * 0.9 + y * 3.7 - z * 1.7)

# ---------- диафрагма: купола, правый выше (под ним печень), под сердцем ниже ----------
def dome(x, z):
    def side(sg, base, h):
        b = max(0.0, 1 - ((x - sg * 2.2) / 1.9) ** 2 - (z / 2.1) ** 2)
        return base + h * b - 0.45 * max(0.0, -z) / 2
    r, l = side(-1, 17.9, 1.45), side(1, 17.7, 1.2)
    t = min(1.0, max(0.0, (x + 0.6) / 1.2))
    return r * (1 - t) + l * t

# ---------- формы (функции точки) ----------
def lung(sg):
    def f(x, y, z):
        X = sg * x
        if X < 0.45 or X > 3.75 or abs(z) > 1.75:
            return 0
        ya = 23.25
        if y > ya or y < dome(x, z) + 0.2 + 0.7 * max(0.0, (2.0 - X) / 1.55):   # нижний край косо: у середины выше
            return 0
        k = 1.0 if y < 21.0 else max(0.0, 1 - ((y - 21.0) / (ya - 21.0 + .05)) ** 2)
        w = 0.88 + 0.12 * min(1.0, max(0.0, (21.0 - y) / 3.0))        # книзу шире, как конус
        rx, rz = 1.68 * w * math.sqrt(k), 1.85 * math.sqrt(k)
        if rx < .05 or (abs(X - 2.1) / rx) ** 2.6 + (abs(z) / rz) ** 2.2 > 1:   # округлый перёд: ступени идут дугами
            return 0
        med = 0.62 if z > 0.9 else 1.0                            # средостение: спереди края лёгких сходятся за грудиной
        if abs(x - 0.15) < med:
            return 0
        if z < -0.85 and abs(x - 0.1) < 1.3:                      # позвоночник, аорта, непарная вена
            return 0
        if heart12.inside((x, y, z), -0.2):                       # сердце с зазором (перикард)
            return 0
        if sg > 0 and X < 2.55 and z > 0.35 and y < 20.8:         # сердечная вырезка левого лёгкого
            return 0
        return 1
    return f

def liver(x, y, z):
    if x < -3.9 or x > 1.75 or abs(z) > 1.9:
        return 0
    if y > dome(x, z) - 0.15:
        return 0
    bot = 16.65 + 0.15 * (x + 3.9) + 0.35 * max(0.0, -z) / 1.9  # нижний край поднимается влево и назад
    if y < bot:
        return 0
    if x > -0.7:                                                  # левая доля: тонкая, спереди над желудком
        if z < -0.3 + 0.5 * (x + 0.7) / 2.4 or y < dome(x, z) - 0.15 - (0.9 - 0.35 * (x + 0.7)):
            return 0
    if ((x + 1.2) / 2.8) ** 4 + (z / 1.95) ** 4 > 1:
        return 0
    if z < -0.6 and abs(x + 0.62) < 0.5:                          # борозда нижней полой вены
        return 0
    if RKID(x, y, z) or RADR(x, y, z):                            # вдавления правой почки и надпочечника
        return 0
    return 1

def ell(cen, r, rotz=0.0):
    cs, sn = math.cos(rotz), math.sin(rotz)
    def f(x, y, z):
        dx, dy = x - cen[0], y - cen[1]
        u, v = dx * cs + dy * sn, -dx * sn + dy * cs
        return 1 if (u / r[0]) ** 2 + (v / r[1]) ** 2 + ((z - cen[2]) / r[2]) ** 2 <= 1 else 0
    return f

KY = 16.75                                                         # середина почек (правая ниже на 0.3)
RKID = ell((-2.7, KY - 0.3, -1.2), (.62, 1.07, .6), -0.22)
RADR = ell((-2.45, KY + 0.7, -1.15), (.5, .35, .42), 0.4)

class Sweep:
    """труба переменной толщины вдоль кривой: воксель -> (длина вдоль оси s, доля радиуса)"""
    def __init__(s, pts, rad, haustra=0.0):
        s.v = {}; s.pb = None
        tot = 0.0; prev = None
        for x, y, z, t, tg in G.catmull3(pts, 0.03):
            if prev:
                tot += math.dist(prev, (x, y, z))
            prev = (x, y, z)
            r = rad(t)
            if haustra:
                r *= 0.72 + 0.28 * abs(math.sin(math.pi * tot / haustra))
            R = int(math.ceil(r * VX)) + 1
            cx, cy, cz = (int(math.floor(q * VX)) for q in (x, y, z))
            b = (cx, cy, cz); seq = [b]
            if s.pb is not None and sum(b[i] != s.pb[i] for i in range(3)) > 1:
                qq = list(s.pb)
                for i in range(3):
                    if qq[i] != b[i] and sum(qq[m] != b[m] for m in range(3)) > 1:
                        qq[i] = b[i]; seq.insert(-1, tuple(qq))
            s.pb = b
            for bb in seq:
                if bb not in s.v or s.v[bb][1] > .99:
                    s.v[bb] = (tot, .99)
            for i in range(cx - R, cx + R + 1):
                for j in range(cy - R, cy + R + 1):
                    for k in range(cz - R, cz + R + 1):
                        p = c((i, j, k))
                        d = math.dist(p, (x, y, z)) / r
                        if d <= 1:
                            old = s.v.get((i, j, k))
                            if old is None or d < old[1]:
                                s.v[(i, j, k)] = (tot, d)
        s.length = tot

def lerp(*rs):
    def f(t):
        u = t * (len(rs) - 1); i = min(int(u), len(rs) - 2)
        return rs[i] + (rs[i + 1] - rs[i]) * (u - i)
    return f

# ---------- трубчатые органы ----------
def tubes():
    T = {}
    T['trachea'] = [Sweep([(-0.05, 24.0, 0.35), (-0.05, 23.3, 0.05), (-0.05, 22.6, -0.3)], lerp(.36, .36)),
                    Sweep([(-0.05, 22.6, -0.3), (-0.8, 22.2, -0.35), (-1.6, 21.6, -0.3)], lerp(.3, .26)),
                    Sweep([(-0.05, 22.6, -0.3), (0.8, 22.45, -0.5), (1.6, 22.25, -0.55), (2.5, 21.7, -0.5)], lerp(.28, .24))]
    T['esophagus'] = [Sweep([(-0.3, 24.0, -0.95), (-0.3, 22.4, -0.95), (-0.15, 20.5, -1.0), (0.1, 19.3, -1.0),
                             (0.7, 18.6, -0.7), (1.5, 18.3, -0.45), (2.2, 18.2, -0.35)], lerp(.24, .24, .24, .26))]
    T['stomach'] = [Sweep([(2.95, 18.05, -0.3), (2.85, 17.5, 0.3), (2.4, 17.0, 0.8), (1.55, 16.75, 1.1), (0.65, 16.95, 1.15),
                           (0.0, 17.3, 0.95), (-0.55, 17.4, 0.55), (-0.95, 17.0, 0.05), (-0.85, 16.55, -0.3),
                           (0.0, 16.45, -0.4), (0.7, 16.6, -0.45)],
                          lerp(.72, .74, .7, .58, .46, .32, .3, .3, .3, .3, .3))]
    T['pancreas'] = [Sweep([(-0.5, 16.85, -0.15), (0.4, 17.3, -0.55), (1.6, 17.6, -0.8), (2.8, 17.95, -0.9)], lerp(.4, .3, .26, .2))]
    co = [(-2.95, 12.95, 0.5), (-3.2, 14.0, 0.3), (-3.2, 15.4, 0.3), (-2.8, 16.05, 0.8), (-1.6, 15.8, 1.3), (0.0, 15.45, 1.4),
          (1.6, 15.85, 1.3), (3.0, 16.2, 0.35), (3.35, 16.8, -0.45), (3.3, 15.6, -0.3), (3.2, 14.0, -0.2), (3.0, 13.0, -0.1),
          (2.2, 12.55, 0.15), (1.0, 12.75, -0.35), (0.25, 12.4, -0.95), (0.2, 12.0, -1.15)]
    T['colon'] = [Sweep(co, lerp(.5, .5, .48, .46, .46, .46, .44, .44, .42, .42, .4, .4, .38, .36, .38, .4), haustra=0.62),
                  Sweep([(-2.8, 12.75, 0.2), (-2.6, 12.35, 0.05), (-2.3, 12.15, 0.1)], lerp(.14, .12))]   # червеобразный отросток
    # тонкая кишка (как на референсах: много узких петель от поперечной ободочной до таза): от изгиба за желудком
    # тремя рядами сзади, затем спереди двумя ярусами петель вверх-вниз, в конце в слепую кишку справа внизу
    rnd = random.Random(5)
    pts = [(0.7, 16.6, -0.45)]
    for z, y, xa, xb in ((-0.4, 15.15, 0.5, -1.95), (-0.4, 14.25, -1.95, 1.95), (-0.4, 13.35, 1.95, -1.95)):
        steps = max(2, int(abs(xb - xa) / 0.55))
        for i in range(steps + 1):
            x = xa + (xb - xa) * i / steps
            pts.append((x, y + 0.18 * math.sin(x * 2.6 + y) + rnd.uniform(-.04, .04), z + 0.12 * math.cos(x * 3.1 + y) + rnd.uniform(-.04, .04)))
    legs = [-1.95, -1.17, -0.39, 0.39, 1.17, 1.95]
    for tier, (lo, hi, order) in enumerate(((13.95, 15.0, legs), (12.6, 13.6, legs[::-1]))):
        for n, x in enumerate(order):                              # петли: колена вверх-вниз, повороты дугой
            ya, yb = (lo, hi) if n % 2 == 0 else (hi, lo)
            if tier == 1:
                ya, yb = yb, ya
            z = 0.75 + (0.15 if (n + tier) % 2 else -0.1) + rnd.uniform(-.05, .05)
            pts += [(x + rnd.uniform(-.06, .06), ya, z), (x + rnd.uniform(-.08, .08), (ya + yb) / 2, z + 0.1), (x, yb, z)]
            if n + 1 < len(order):
                pts.append(((x + order[n + 1]) / 2, yb + (0.3 if yb == hi else -0.3), z + 0.05))
    pts += [(-2.35, 13.75, 0.6), (-2.6, 13.3, 0.45)]
    T['small'] = [Sweep(pts, lerp(.36, .38, .38, .38, .36))]
    for sg in (1, -1):
        yc = KY - (0.3 if sg < 0 else 0)
        T.setdefault('ureter', []).append(Sweep([(sg * 2.25, yc - 0.1, -1.05), (sg * 1.8, 15.0, -1.05), (sg * 1.45, 13.4, -0.4), (sg * 0.45, 12.5, 0.55)], lerp(.14, .14)))
    return T

# Антон 22.11 (рёбра на 0.3 уже, вариант «поджать органы внутрь»): органы строятся в прежних границах (x ±3.75,
# z ±1.75) и поджимаются к рёбрам (x ±3.5, z ±1.5): у каждой стенки убирается предпоследний слой вокселей, крайний
# (внешний контур органа) встаёт на его место; середина (сердце, стволы, тонкие трубки) остаётся как была. Стволы при постройке ставятся туда, где они окажутся
# после поджатия (sq_back), поэтому вырезы под них совпадают.
def _sq(i, hi, lo):
    """номер слоя после поджатия; hi/lo — убираемые слои у плюс- и минус-стенки; None — слой убран"""
    if i == hi or i == lo:
        return None
    return i - 1 if i > hi else i + 1 if i < lo else i

def squeeze(k):
    x, z = _sq(k[0], 13, -14), _sq(k[2], 5, -6)
    return None if x is None or z is None else (x, k[1], z)

def sq_back(k):
    return (k[0] + 1 if k[0] >= 13 else k[0] - 1 if k[0] <= -14 else k[0], k[1],
            k[2] + 1 if k[2] >= 5 else k[2] - 1 if k[2] <= -6 else k[2])

def build(TV, TN):
    real = set(TV.v) | set(TN.v)
    blocked = {sq_back(k) for k in real}
    shapes = [('lung', lung(-1)), ('lung', lung(1)), ('liver', liver), ('gall', ell((-1.7, 16.75, 1.4), (.32, .55, .32), 0.35)),
              ('spleen', ell((3.35, 17.75, -1.2), (.5, .85, .68), -0.3))]
    for sg in (1, -1):
        yc = KY - (0.3 if sg < 0 else 0)
        kid = ell((sg * 2.7, yc, -1.2), (.5, .95, .48), sg * 0.22)
        shapes.append(('kidney', (lambda f, sg, yc: lambda x, y, z: f(x, y, z) and not (sg * x < 2.35 and abs(y - yc) < .3 and z > -1.45))(kid, sg, yc)))
        shapes.append(('adrenal', ell((sg * 2.45, yc + 1.0, -1.15), (.4, .25, .32), -sg * 0.4)))
    shapes.append(('bladder', ell((0.0, 12.45, 0.95), (.7, .6, .6))))
    T = tubes()
    prio = ['lung', 'liver', 'gall', 'spleen', 'kidney', 'adrenal', 'bladder', 'stomach', 'pancreas', 'colon', 'small', 'trachea', 'esophagus', 'ureter']
    vox = {}                                     # воксель -> (орган, s, d)
    lost = {}                                    # орган -> {воксель: причина}
    for name in prio:
        cand = {}
        for nm, f in shapes:
            if nm != name:
                continue
            for i in GX:
                for j in GY:
                    for k in GZ:
                        if f(*c((i, j, k))):
                            cand[(i, j, k)] = (0.0, 0.5)
        for sw in T.get(name, []):
            for k, val in sw.v.items():
                if k not in cand or val[1] < cand[k][1]:
                    cand[k] = val
        for k, val in cand.items():
            if not (GX[0] <= k[0] <= GX[-1] and GY[0] <= k[1] <= GY[-1] and GZ[0] <= k[2] <= GZ[-1]):
                continue
            p = c(k)
            why = None
            if k in blocked:
                why = 'сосуд/нерв'
            elif k in vox:
                why = vox[k][0]
            elif heart12.inside(p, 0 if name == 'lung' else -0.2):
                why = 'сердце'
            elif name not in ('lung', 'trachea', 'esophagus') and p[1] > dome(p[0], p[2]) - 0.15:
                why = 'диафрагма'
            if why:
                lost.setdefault(name, {})[k] = why
                continue
            vox[k] = (name, val[0], val[1])
    # обломки (отрезанные сердцем или сосудами краешки) убрать: у каждого органа столько кусков, сколько органов
    for name, keep in [(p[0], 2 if p[0] in ('lung', 'kidney', 'adrenal', 'ureter') else 1) for p in PAL]:
        ks = {k for k, v in vox.items() if v[0] == name}
        br = {k for k, w in lost.get(name, {}).items() if w != 'диафрагма'}
        parts = []
        left = ks | br
        while left:
            st = [left.pop()]; seen = {st[0]}
            while st:
                a = st.pop()
                for d in G.DIRS:
                    b = (a[0] + d[0], a[1] + d[1], a[2] + d[2])
                    if b in left:
                        left.remove(b); st.append(b); seen.add(b)
            own = seen & ks
            if own:
                parts.append(own)
        parts.sort(key=len, reverse=True)
        for p in parts[keep:]:
            for k in p:
                del vox[k]
    out = {}
    for k, v in vox.items():
        q = squeeze(k)
        if q is not None and q not in real:
            out[q] = v
    return out, real, lost

def tone(k, val, vox):
    name, s, d = val
    x, y, z = c(k)
    t = 2 if name in ('liver', 'spleen', 'kidney', 'stomach') and mottle((x, y, z)) > 1.5 else 1
    if name == 'lung':
        if abs((y - 20.3) + 1.0 * z - 0.45 * (abs(x) - 2.1)) < .14:
            t = 3                                                  # косая щель: сзади высоко, спереди низко
        elif x < 0 and (y - 20.3) + 1.0 * z - 0.45 * (abs(x) - 2.1) > 0 and abs(y - 21.1) < .14 and z > -0.3:
            t = 3                                                  # горизонтальная щель правого лёгкого
    elif name == 'liver':
        if abs(x + 0.6) < .14 and z > 0.9:
            t = 0                                                  # серповидная связка
    elif name == 'trachea':
        t = 0 if int(s * VX * 1.0) % 2 == 0 else 1                 # хрящевые кольца
    elif name == 'colon':
        ph = abs(math.sin(math.pi * s / 0.62))
        t = 3 if ph < .38 else (0 if ph > .92 and d > .75 else 1)  # складки между вздутиями
    elif name == 'small':
        for n in G.DIRS:
            o = vox.get((k[0] + n[0], k[1] + n[1], k[2] + n[2]))
            if o and o[0] == 'small' and abs(o[1] - s) > 1.2:
                t = 2                                              # стык соседних петель: чуть темнее, без резких полос
                break
    elif name == 'kidney':
        if abs(x) < 2.45:
            t = 0
    return ID[name] * 4 + t

class OrganVol(G.Tubes):
    def __init__(s, vox, blocked):
        G.Tubes.__init__(s)
        s.vox = vox; s.blocked = blocked
        s.v = {k: tone(k, val, vox) for k, val in vox.items()}
    def hid(s, k):
        return k in s.blocked or heart12.inside(c(k))
    def tone(s, k, val, n):
        return val

def comps(keys, need=None):
    """куски по граням; need: считать только куски, где есть воксели из need (мостики через занятые воксели)"""
    keys = set(keys); n = 0
    while keys:
        st = [keys.pop()]; seen = [st[0]]
        while st:
            a = st.pop()
            for d in G.DIRS:
                b = (a[0] + d[0], a[1] + d[1], a[2] + d[2])
                if b in keys:
                    keys.remove(b); st.append(b); seen.append(b)
        if need is None or any(q in need for q in seen):
            n += 1
    return n

def main():
    TV, TN = G.inner()
    vox, blocked, lost = build(TV, TN)
    O = OrganVol(vox, blocked)
    q = O.quads()
    os.makedirs(OUT, exist_ok=True)
    pal = Image.new('RGBA', (64, 1), (0, 0, 0, 0))
    for i, p in enumerate(PAL):
        for t in range(4):
            pal.putpixel((i * 4 + t, 0), tuple(int(p[1 + t][m:m + 2], 16) for m in (0, 2, 4)) + (255,))
    pal.save(os.path.join(OUT, 'clone_organs_palette.png'))
    json.dump({'vox': VX, 'organs': q}, open(os.path.join(OUT, 'clone_organs_vol.json'), 'w'), separators=(',', ':'))
    by = {}
    for k, val in vox.items():
        by.setdefault(val[0], []).append(k)
    for name in [p[0] for p in PAL]:
        ks = by.get(name, [])
        br = [k for k, w in lost.get(name, {}).items() if w != 'диафрагма']   # занято другим: вид сплошной
        why = {}
        for w in lost.get(name, {}).values():
            why[w] = why.get(w, 0) + 1
        print('%-10s воксели %5d кусков %d (на вид %d) потери %s' % (name, len(ks), comps(ks) if ks else 0, comps(ks + br, set(ks)) if ks else 0, why))
    print('всего вокселей', len(vox), 'граней', len(q))

if __name__ == '__main__':
    main()
