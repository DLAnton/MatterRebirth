"""Клон для стадии «Органы» (Антон 21.11): всё внутреннее для мода одним запуском.
  python tools/clone/gen_clone14.py           -> прямо в ресурсы мода (textures/entity, models/entity)
  python tools/clone/gen_clone14.py OUT_DIR   -> все файлы в OUT_DIR (для сверки)
Пишет textures/entity/clone_{nerves,vessels,inner_palette,brain,heart,organs_palette}.png,
models/entity/clone_brain_boxes.json, clone_heart_boxes.json и clone_inner.json:
  vessels, nerves         объём сосудов и нервов (туловище + голова), пока органов нет или они растут;
  vesselsOut, nervesOut   те же сети без граней, которые закрыты выращенными органами (рисуются после стадии органов);
  organs                  органы объёмом, палитра clone_organs_palette.png 64x1 (по 4 тона на орган);
  nervesVox, vesselsVox, organsVox  сами воксели этих объёмов для печати по вокселям (Антон 22.11): подряд четвёрки
                          [x, y, z0, n] — n вокселей от z0 вдоль z.
Грани [dir, p, a0, b0, la, lb, цвет] на сетке vox (1/4 пикселя клона). Сердце и трубки груди и живота
подняты на 1.5 пикселя (heart12.CENTER, gen_layers12.warp). Мышцы не менялись: clone_muscle.png рисует gen_layers11.py.
22.11 «вены под мышцы»: оболочки головы и туловища меньше (gen_layers12.SHELL, shell_map), стволы у оболочек подогнаны
(fit_head, fit_torso), позвоночник, спинной мозг и аорта на 0.25 вперёд, межрёберные сходятся на оболочке спины.
Мозг не менялся; органы поджаты к рёбрам (organvol14.squeeze).
Проверка связности (0 обрывков): check12.py, checkv12.py (с MR_BRAIN_SHAPE=box). Части: gen_layers12.py (слои и объём),
brain12.py, heart12.py, brainbox12.py, heartbox12.py (мозг и сердце коробками), organvol14.py (органы)."""
import os, sys, json, shutil, tempfile, itertools
os.environ['MR_BRAIN_SHAPE'] = 'box'
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import gen_layers12 as G, brainbox12, heartbox12, organvol14 as O

def vox_runs(keys):
    """воксели -> плоский список четвёрок [x, y, z0, n] (подряд по z)"""
    out = []
    for x, y, z in sorted(keys):
        if out and out[-4] == x and out[-3] == y and out[-2] + out[-1] == z:
            out[-1] += 1
        else:
            out += [x, y, z, 1]
    return out

def palette(path):
    from PIL import Image
    pal = Image.new('RGBA', (64, 1), (0, 0, 0, 0))
    for i, p in enumerate(O.PAL):
        for t in range(4):
            pal.putpixel((i * 4 + t, 0), tuple(int(p[1 + t][m:m + 2], 16) for m in (0, 2, 4)) + (255,))
    pal.save(path)

def drop_touching(lists):
    """Грани, которые вплотную касаются встречной грани другого куска объёма, рисуемого вместе (вена и нерв, тело и голова
    на шее), — внутри, но на одной плоскости с соседкой и мерцают, пока клон парит (Антон 22.11). Из пары убирается одна
    грань: у списка, что растёт позже (lists — по порядку появления), внутри одного списка — грань «минус»-стороны;
    оставшаяся закрывает место касания на любой стадии, дыр нет. Остаток грани собирается полосами заново.
    lists — списки граней [dir, p, a0, b0, la, lb, цвет]; меняются на месте. Возвращает число убранных клеток."""
    def cells_of(L):
        cov = {}
        for d, p, a0, b0, la, lb, c in (q[:7] for q in L):
            S = cov.setdefault((d, p), set())
            for a in range(a0, a0 + la):
                for b in range(b0, b0 + lb):
                    S.add((a, b))
        return cov
    own = [cells_of(L) for L in lists]
    dropped = 0
    for i, L in enumerate(lists):
        out = []
        for q in L:
            d, p, a0, b0, la, lb, c = q[:7]
            opp = set()
            for j in range(i + (0 if d % 2 else -1) + 1):  # раньше выросшие списки; свой — только для «минус»-грани
                if j < i or d % 2:
                    opp |= own[j].get((d ^ 1, p), set())
            cells = None if opp is None else {(a, b) for a in range(a0, a0 + la) for b in range(b0, b0 + lb) if (a, b) in opp}
            if not cells:
                out.append(q)
                continue
            dropped += len(cells)
            rows = {}
            for b in range(b0, b0 + lb):              # полосы по a в каждом ряду b, одинаковые соседние ряды — вместе
                runs, a = [], a0
                while a < a0 + la:
                    if (a, b) in cells:
                        a += 1
                        continue
                    e = a
                    while e < a0 + la and (e, b) not in cells:
                        e += 1
                    runs.append((a, e - a))
                    a = e
                rows[b] = runs
            b = b0
            while b < b0 + lb:
                for ra, rl in rows[b]:
                    if rl == 0:
                        continue
                    e = b + 1
                    while e < b0 + lb and (ra, rl) in rows[e]:
                        rows[e].remove((ra, rl))
                        e += 1
                    out.append([d, p, ra, b, rl, e - b, c] + list(q[7:]))
                b += 1
        L[:] = out
    return dropped

HEART_DZ = 0.0625
SEAL = 0.125  # с BRAIN_GROW (1/16) в CloneRenderer грани мозга не ближе 1/16 к сетке объёма (1/4)
FACE_NAME = {(0, 0): 'west', (0, 1): 'east', (1, 0): 'bottom', (1, 1): 'top', (2, 0): 'north', (2, 1): 'south'}

def box_pairs(boxes):
    """Пары нескрытых граней коробок органа на одной плоскости с общей площадью: (i, j, ось, плоскость, встречные ли)."""
    F = []
    for i, b in enumerate(boxes):
        for ax in range(3):
            o = [k for k in range(3) if k != ax]
            for s in (0, 1):
                if FACE_NAME[(ax, s)] not in b[8]:
                    F.append((i, ax, s, b[ax + 3 * s], (b[o[0]], b[o[0] + 3]), (b[o[1]], b[o[1] + 3])))
    out = []
    for f, g in itertools.combinations(F, 2):
        if f[0] != g[0] and f[1] == g[1] and abs(f[3] - g[3]) < 0.01 \
                and min(f[4][1], g[4][1]) - max(f[4][0], g[4][0]) > 1e-4 and min(f[5][1], g[5][1]) - max(f[5][0], g[5][0]) > 1e-4:
            out.append((f[0], g[0], f[1], f[3], f[2] != g[2]))
    return out

def seal_boxes(boxes):
    """Коробки мозга и сердца, стоящие вплотную (Антон 22.11 — мерцание на стыках): у пары встречных граней меньшая
    коробка заходит в соседку на SEAL, у граней одной стороны вровень меньшая отступает на SEAL. Повтор, пока пар нет.
    У изменённой коробки десятым элементом — исходные размеры развёртки в текселях (картинка не съезжает).
    Возвращает число правок."""
    n = 0
    dims = [[round((b[k + 3] - b[k]) * 4, 5) for k in range(3)] for b in boxes]  # развёртка — по исходным размерам
    for _ in range(50):
        pairs = box_pairs(boxes)
        if not pairs:
            for b, d in zip(boxes, dims):
                if [round((b[k + 3] - b[k]) * 4, 5) for k in range(3)] != d:
                    if len(b) < 9:
                        b.append([])
                    b[9:] = [d]
            return n
        i, j, ax, p, back = pairs[0]
        o = [k for k in range(3) if k != ax]
        area = lambda k: (boxes[k][o[0] + 3] - boxes[k][o[0]]) * (boxes[k][o[1] + 3] - boxes[k][o[1]])
        k = i if area(i) <= area(j) else j
        hi = abs(boxes[k][ax + 3] - p) < 0.01
        step = SEAL if back == hi else -SEAL                  # встречные — наружу, вровень — внутрь
        boxes[k][ax + 3 if hi else ax] = round(boxes[k][ax + 3 if hi else ax] + step, 5)
        n += 1
    raise RuntimeError('коробки органа не расходятся: %s' % box_pairs(boxes))

def main(out_tex, out_json):
    tmp = tempfile.mkdtemp()
    try:
        G.OUT = brainbox12.OUT = heartbox12.OUT = tmp
        G.main(); brainbox12.main(); heartbox12.main()
        src = json.load(open(os.path.join(tmp, 'clone_inner.json')))
        assert all(q[6] < 12 for q in src['brain'])
        TV, TN = G.inner()                                   # те же сети туловища, что в G.main (без случайности)
        assert TV.quads() == src['vessels'] and TN.quads() == src['nerves']
        BT, HV = G.brain_vol(), G.head_vessels()             # те же объёмы головы, что в G.main
        assert BT.quads() == src['brain'] and HV.quads() == src['vesselsHead']
        vox, blocked, _ = O.build(TV, TN)
        organs = O.OrganVol(vox, blocked).quads()
        TV.hid = TN.hid = lambda k: k in vox                 # грани к органам после их роста не видны
        vo, no = TV.quads(), TN.quads()
        inner = {'vox': src['vox'],
                 'vessels': src['vessels'] + src['vesselsHead'], 'nerves': src['nerves'] + src['brain'],
                 'vesselsOut': vo + src['vesselsHead'], 'nervesOut': no + src['brain'], 'organs': organs,
                 'nervesVox': vox_runs(set(TN.v) | set(BT.v)), 'vesselsVox': vox_runs(set(TV.v) | set(HV.v)),
                 'organsVox': vox_runs(set(vox))}
        n0 = sum(len(inner[k]) for k in ('vessels', 'nerves', 'vesselsOut', 'nervesOut', 'organs'))
        cells = drop_touching([inner['nerves'], inner['vessels']])          # рисуются вместе до органов (нервы растут раньше)
        cells += drop_touching([inner['nervesOut'], inner['vesselsOut'], inner['organs']])  # и после
        print('касания убраны: клеток %d, граней всего %d -> %d' % (
            cells, n0, sum(len(inner[k]) for k in ('vessels', 'nerves', 'vesselsOut', 'nervesOut', 'organs'))))
        os.makedirs(out_tex, exist_ok=True); os.makedirs(out_json, exist_ok=True)
        json.dump(inner, open(os.path.join(out_json, 'clone_inner.json'), 'w'), separators=(',', ':'))
        for f in ('clone_brain_boxes.json', 'clone_heart_boxes.json'):
            j = json.load(open(os.path.join(tmp, f)))
            moved = seal_boxes(j['boxes'] if isinstance(j, dict) else j)
            if isinstance(j, dict):
                # сердце наклонено только вокруг z: его грани ±z стояли на сетке объёма (z = 0 и −1) и мерцали с сосудами;
                # на 1/16 назад — все не ближе 1/16 к сетке 1/4 (Антон 22.11)
                j['center'][2] = round(j['center'][2] - HEART_DZ, 5)
            print('%s: коробок вплотную разведено %d' % (f, moved))
            src_text = open(os.path.join(tmp, f)).read()
            json.dump(j, open(os.path.join(out_json, f), 'w'), separators=(',', ':') if '\n' not in src_text.strip() else None,
                      indent=None if '\n' not in src_text.strip() else 1)
        for f in ('clone_nerves', 'clone_vessels', 'clone_inner_palette', 'clone_brain', 'clone_heart'):
            shutil.copy(os.path.join(tmp, f + '.png'), out_tex)
        palette(os.path.join(out_tex, 'clone_organs_palette.png'))
        print('объём, граней: сосуды %d -> %d после органов, нервы %d -> %d, органы %d' % (
            len(inner['vessels']), len(inner['vesselsOut']), len(inner['nerves']), len(inner['nervesOut']), len(organs)))
    finally:
        shutil.rmtree(tmp, ignore_errors=True)

if __name__ == '__main__':
    if len(sys.argv) > 1:
        main(sys.argv[1], sys.argv[1])
    else:
        A = os.path.join(HERE, '..', '..', 'src', 'main', 'resources', 'assets', 'matterrebirth')
        main(os.path.join(A, 'textures', 'entity'), os.path.join(A, 'models', 'entity'))
