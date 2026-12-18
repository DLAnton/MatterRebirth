"""Излучатели капсулы (Антон 18.12, набросок «A · купол»): пол колодца и потолок ниши — ОДНА и та же плита.
Плита и перфорация — прежний пол (replicator_floor_*), выемка под линзу — внутренность прежнего кольца, цветное кольцо
состояния — 1 тексель по краю выемки. Внутри выемки в текстуре лежит неподвижная картинка линзы (вид строго сверху):
её видно издалека (дальше detailDistance), с выключенной настройкой emitterLens и если своя отрисовка линзы не
собралась; вблизи поверх неё отрисовщик машины кладёт живую линзу (client/EmitterLens, шейдер shaders/emitter_lens.fsh).
Картинку линзы рисует тот же шейдер (lens/lens_preview.js, режим atlas), поэтому она совпадает с живой.

Исходные плиты берутся из истории git (SRC), а не из рабочей папки: повторный запуск даёт тот же результат.
Запуск из корня репозитория: python3 tools/replicator/gen_emitter.py [папка для промежуточных картинок]
Таблица HW (половина ширины выемки по строкам текселей) сверяется с EmitterLens.HW и lens_preview.js.
"""
import io
import os
import subprocess
import sys
from PIL import Image

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
TEX = 'src/main/resources/assets/matterrebirth/textures/blocks/'
SRC = '5bdf9d2'  # последний коммит с прежними плитами
HW = [15, 15, 15, 15, 15, 14, 13, 13, 13, 12, 11, 10, 9, 6, 5, 0]
# цвет состояния для линзы — как RenderReplicator.glowColor; рост — свои цвета ядра; откат — цвет кольца кадра
IDLE = 'f4f8fa'  # белое кольцо: пустая машина
STATE = {'off': 'off', 'idle': IDLE, 'grow': 'grow', 'wait': 'ffd84a', 'alert': 'ff0000', 'ok': '5adc6e'}
N = 64
K = 8  # точек картинки шейдера на тексель плиты
T = 3  # момент перелива для неподвижной картинки


def old(name):
    data = subprocess.check_output(['git', 'show', SRC + ':' + TEX + name], cwd=ROOT)
    return Image.open(io.BytesIO(data)).convert('RGBA')


def masks(img):
    """Кольцо прежней плиты и всё внутри него; выемка — без внешнего слоя в 1 тексель; новое кольцо — этот слой."""
    px = img.load()
    plate, seam = px[0, 0], px[N // 2, N // 2]
    ring = {(x, y) for x in range(N) for y in range(N) if px[x, y] not in (plate, seam)}
    inside, todo = set(), [(N // 2, N // 2)]
    while todo:
        p = todo.pop()
        if p in inside or p in ring or not (0 <= p[0] < N and 0 <= p[1] < N):
            continue
        inside.add(p)
        todo += [(p[0] + 1, p[1]), (p[0] - 1, p[1]), (p[0], p[1] + 1), (p[0], p[1] - 1)]
    assert len(inside) < N * N / 2, 'кольцо прежней плиты не замкнуто'
    region = ring | inside
    hole = {p for p in region if all(q in region for q in ((p[0] + 1, p[1]), (p[0] - 1, p[1]), (p[0], p[1] + 1), (p[0], p[1] - 1)))}
    return hole, region - hole


def lens(state, tmp):
    """Картинка линзы 32x32 (тексели плиты, строка 0 — z = 4 px от центра к северу): освещаемое плюс свечение."""
    out = os.path.join(tmp, 'lens_%s.png' % state)
    # у пустой машины (белое кольцо) поля удержания нет — без кольца поля в линзе; у остальных состояний поле есть
    env = dict(os.environ, FIELD='0' if state == IDLE else '1')
    subprocess.check_call(['node', os.path.join(ROOT, 'tools/replicator/lens/lens_preview.js'), 'atlas', out, state, str(T), str(32 * K)],
                          cwd=os.path.join(ROOT, 'tools/replicator/lens'), env=env)
    at = Image.open(out).convert('RGB')
    assert at.size == (64 * K, 32 * K)
    # в картинке шейдера ось z идёт снизу вверх, в текстуре плиты — сверху вниз
    base = at.crop((0, 0, 32 * K, 32 * K)).transpose(Image.FLIP_TOP_BOTTOM).resize((32, 32), Image.BOX)
    glow = at.crop((32 * K, 0, 64 * K, 32 * K)).transpose(Image.FLIP_TOP_BOTTOM).resize((32, 32), Image.BOX)
    b, g = base.load(), glow.load()
    res = Image.new('RGBA', (32, 32))
    r = res.load()
    for y in range(32):
        for x in range(32):
            r[x, y] = tuple(min(255, b[x, y][i] + g[x, y][i]) for i in range(3)) + (255,)
    return res


def frame(src, hole, ring, art, flip):
    """Плита одного кадра: прежняя плита, кольцо в 1 тексель её же цветом, в выемке — картинка линзы."""
    out = src.copy()
    px, a = out.load(), art.load()
    for (x, y) in hole:
        ay = y - 16
        px[x, y] = a[x - 16, 31 - ay if flip else ay]
    return out


def main():
    tmp = sys.argv[1] if len(sys.argv) > 1 else '/tmp'
    os.makedirs(tmp, exist_ok=True)
    hole, ring = masks(old('replicator_floor_off.png'))
    for j in range(16):
        row = sorted(x for (x, y) in hole if y == 32 + j)
        half = (row[-1] - row[0] + 1) // 2 if row else 0
        assert half == HW[j] and (not row or (row[0] == 32 - half and len(row) == 2 * half)), (j, half, HW[j])
        assert sorted(x for (x, y) in hole if y == 31 - j) == row and sorted(y for (y2, y) in ((p[1], p[0]) for p in hole) if y2 == 32 + j) == row
    arts = {}

    def art(state):
        if state not in arts:
            arts[state] = lens(state, tmp)
        return arts[state]

    ring_at = min(ring)  # любой тексель кольца: по нему читается цвет кольца кадра
    for name, state in STATE.items():
        src = old('replicator_floor_%s.png' % name)
        for kind, flip in (('floor', False), ('ceiling', True)):
            frame(src, hole, ring, art(state), flip).save(os.path.join(ROOT, TEX, 'replicator_%s_%s.png' % (kind, name)))
    src = old('replicator_floor_rollback.png')
    frames = src.size[1] // N
    outs = {'floor': Image.new('RGBA', src.size), 'ceiling': Image.new('RGBA', src.size)}
    for f in range(frames):
        one = src.crop((0, f * N, N, f * N + N))
        c = one.getpixel(ring_at)
        state = '%02x%02x%02x' % c[:3]
        for kind, flip in (('floor', False), ('ceiling', True)):
            outs[kind].paste(frame(one, hole, ring, art(state), flip), (0, f * N))
    for kind in outs:
        outs[kind].save(os.path.join(ROOT, TEX, 'replicator_%s_rollback.png' % kind))
    print('плиты записаны: 7 состояний, пол и потолок; кадров отката %d, разных картинок линзы %d; выемка %d текселей, кольцо %d' % (frames, len(arts), len(hole), len(ring)))


if __name__ == '__main__':
    main()
