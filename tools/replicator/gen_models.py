"""Шаг 5з: пазы-рейки и гнёзда лазерных проекторов в моделях репликатора (replicator_lower/upper.json).

По 2 проектора на каждый из 4 углов камеры (раскадровка «Рождение клона», утверждено Антоном 18–20.11):
передние — во внутренних углах передних стоек (гнездо врезано в угол, выход по диагонали), задние — в нишах задней
стенки у углов (выход вдоль глубины). Гнёзда: нижнее на высоте 6,6 нижнего блока, верхнее на 11,4 верхнего;
между ними по высоте — узкий паз-рейка 0,34 x 0,34 (у задних 0,3 x 0,34).

Скрипт перестраивает стойки и заднюю стенку: элемент оставляет только наружные грани, внутренние поверхности
собираются из плоских граней с вырезами под паз и гнездо (стенки паза и гнезда — свои грани), поэтому граней
ровно столько, сколько видно. Повторный запуск даёт тот же результат.

Запуск: python tools/replicator/gen_models.py   (переписывает модели мода)
"""
import json
import os

HERE = os.path.dirname(os.path.abspath(__file__))
MODELS = os.path.join(HERE, '..', '..', 'src', 'main', 'resources', 'assets', 'matterrebirth', 'models', 'block')

DOCK_LO, DOCK_HI = 6.6, 11.4          # центр гнезда: нижний блок / верхний блок
CAV_H = 1.1                           # высота гнезда
CAV_F = 0.9                           # глубина гнезда в угол передней стойки (по x и по z): от 0,6 — за стеклом (Антон 29.11)
CAV_BW, CAV_BD = 1.1, 1.2             # ширина и глубина ниши в задней стенке
SLOT_F, SLOT_BW, SLOT_BD = 0.34, 0.3, 0.34
TAG = '5з'
R = lambda v: round(v, 4)


def rects_minus(u0, u1, v0, v1, holes):
    """Прямоугольник минус отверстия → набор прямоугольников (сетка по границам, затем слияние по строкам и столбцам)."""
    us = sorted({u0, u1} | {h[i] for h in holes for i in (0, 1) if u0 < h[i] < u1})
    vs = sorted({v0, v1} | {h[i] for h in holes for i in (2, 3) if v0 < h[i] < v1})
    inside = lambda a, b, c, d: any(h[0] <= a and b <= h[1] and h[2] <= c and d <= h[3] for h in holes)
    cells = {(i, j) for i in range(len(us) - 1) for j in range(len(vs) - 1)
             if not inside(us[i], us[i + 1], vs[j], vs[j + 1])}
    out = []
    while cells:
        i, j = min(cells, key=lambda c: (c[1], c[0]))
        i2 = i
        while (i2 + 1, j) in cells:
            i2 += 1
        j2 = j
        while all((k, j2 + 1) in cells for k in range(i, i2 + 1)):
            j2 += 1
        for k in range(i, i2 + 1):
            for m in range(j, j2 + 1):
                cells.discard((k, m))
        out.append((us[i], us[i2 + 1], vs[j], vs[j2 + 1]))
    return out


def plane(comment, axis, at, facing, rects, tex):
    """Плоские грани: axis 'x' (u = z, v = y), 'z' (u = x, v = y), 'y' (u = x, v = z); uv по умолчанию (как у соседних)."""
    els = []
    for (a0, a1, b0, b1) in rects:
        if axis == 'x':
            f, t = [at, b0, a0], [at, b1, a1]
        elif axis == 'z':
            f, t = [a0, b0, at], [a1, b1, at]
        else:
            f, t = [a0, at, b0], [a1, at, b1]
        els.append({'__comment': '%s (%s)' % (comment, TAG), 'from': [R(v) for v in f], 'to': [R(v) for v in t],
                    'faces': {facing: {'texture': tex}}})
    return els


def corner_front(x_side, y0, y1, dock, groove_up):
    """Передняя стойка (x_side 'r' — x 0..1.5, 'l' — x 14.5..16): внутренние поверхности, паз и гнездо."""
    m = 1 if x_side == 'r' else -1                       # к центру камеры по x
    cx = 1.5 if x_side == 'r' else 14.5
    fx = lambda a: a if m == 1 else 16 - a               # зеркало для левой стойки
    xr = lambda a, b: (min(fx(a), fx(b)), max(fx(a), fx(b)))
    c0, c1 = dock - CAV_H / 2, dock + CAV_H / 2
    g0, g1 = (c1, y1) if groove_up else (y0, c0)
    cav_x = xr(1.5 - CAV_F, 1.5)
    slot_x = xr(1.5 - SLOT_F, 1.5)
    name = 'стойка спереди ' + ('справа' if m == 1 else 'слева')
    side_face = 'east' if m == 1 else 'west'
    els = []
    # грань стойки к центру по x (плоскость x = cx), u = z
    els += plane(name + ': грань к камере', 'x', cx, side_face,
                 rects_minus(0, 1.5, y0, y1, [(1.5 - CAV_F, 1.5, c0, c1), (1.5 - SLOT_F, 1.5, g0, g1)]), '#panel')
    # грань стойки к центру по z (плоскость z = 1.5), u = x
    els += plane(name + ': грань к камере', 'z', 1.5, 'south',
                 rects_minus(xr(0, 1.5)[0], xr(0, 1.5)[1], y0, y1, [(cav_x[0], cav_x[1], c0, c1), (slot_x[0], slot_x[1], g0, g1)]), '#panel')
    # паз: две стенки
    els += plane(name + ': паз', 'x', fx(1.5 - SLOT_F), side_face, [(1.5 - SLOT_F, 1.5, g0, g1)], '#rail')
    els += plane(name + ': паз', 'z', 1.5 - SLOT_F, 'south', [(slot_x[0], slot_x[1], g0, g1)], '#rail')
    # гнездо: задняя по x, задняя по z, потолок и дно (у той, куда выходит паз, — с вырезом)
    els += plane(name + ': гнездо', 'x', fx(1.5 - CAV_F), side_face, [(1.5 - CAV_F, 1.5, c0, c1)], '#socket')
    els += plane(name + ': гнездо', 'z', 1.5 - CAV_F, 'south', [(cav_x[0], cav_x[1], c0, c1)], '#socket')
    slot_hole = [(slot_x[0], slot_x[1], 1.5 - SLOT_F, 1.5)]
    els += plane(name + ': гнездо', 'y', c1, 'down', rects_minus(cav_x[0], cav_x[1], 1.5 - CAV_F, 1.5, slot_hole if groove_up else []), '#socket')
    els += plane(name + ': гнездо', 'y', c0, 'up', rects_minus(cav_x[0], cav_x[1], 1.5 - CAV_F, 1.5, [] if groove_up else slot_hole), '#socket')
    return els


def back_wall(y0, y1, dock, groove_up):
    c0, c1 = dock - CAV_H / 2, dock + CAV_H / 2
    g0, g1 = (c1, y1) if groove_up else (y0, c0)
    holes, els = [], []
    for cx in (1.5, 14.5):
        holes += [(cx - CAV_BW / 2, cx + CAV_BW / 2, c0, c1), (cx - SLOT_BW / 2, cx + SLOT_BW / 2, g0, g1)]
    els += plane('задняя стенка: грань к камере', 'z', 14.5, 'north', rects_minus(0, 16, y0, y1, holes), '#wall')
    for cx in (1.5, 14.5):
        s0, s1 = cx - SLOT_BW / 2, cx + SLOT_BW / 2
        a0, a1 = cx - CAV_BW / 2, cx + CAV_BW / 2
        n = 'задняя стенка: паз у %s' % ('правого угла' if cx < 8 else 'левого угла')
        els += plane(n, 'x', s0, 'east', [(14.5, 14.5 + SLOT_BD, g0, g1)], '#rail')
        els += plane(n, 'x', s1, 'west', [(14.5, 14.5 + SLOT_BD, g0, g1)], '#rail')
        els += plane(n, 'z', 14.5 + SLOT_BD, 'north', [(s0, s1, g0, g1)], '#rail')
        n = 'задняя стенка: гнездо у %s' % ('правого угла' if cx < 8 else 'левого угла')
        els += plane(n, 'z', 14.5 + CAV_BD, 'north', [(a0, a1, c0, c1)], '#socket')
        els += plane(n, 'x', a0, 'east', [(14.5, 14.5 + CAV_BD, c0, c1)], '#socket')
        els += plane(n, 'x', a1, 'west', [(14.5, 14.5 + CAV_BD, c0, c1)], '#socket')
        slot_hole = [(s0, s1, 14.5, 14.5 + SLOT_BD)]
        els += plane(n, 'y', c1, 'down', rects_minus(a0, a1, 14.5, 14.5 + CAV_BD, slot_hole if groove_up else []), '#socket')
        els += plane(n, 'y', c0, 'up', rects_minus(a0, a1, 14.5, 14.5 + CAV_BD, [] if groove_up else slot_hole), '#socket')
    return els


def build(fname, y0, y1, dock, groove_up):
    p = os.path.join(MODELS, fname)
    m = json.load(open(p, encoding='utf-8'))
    m['textures']['rail'] = 'matterrebirth:blocks/replicator_rail'
    m['textures']['socket'] = 'matterrebirth:blocks/replicator_socket'
    keep, outer = [], {}
    for e in m['elements']:
        c = e.get('__comment', '')
        if TAG in c:
            continue                                     # прежний вывод скрипта
        if c.startswith('стойка спереди') or c == 'задняя стенка':
            # элемент остаётся, но только с наружными гранями (на границе блока, с cullface)
            e['faces'] = {k: v for k, v in e['faces'].items() if 'cullface' in v}
        keep.append(e)
    first_uu = next(i for i, e in enumerate(keep) if e.get('__comment', '').startswith('UU'))
    new = corner_front('r', y0, y1, dock, groove_up) + corner_front('l', y0, y1, dock, groove_up) + back_wall(y0, y1, dock, groove_up)
    m['elements'] = keep[:first_uu] + new + keep[first_uu:]
    open(p, 'w', encoding='utf-8', newline='').write(json.dumps(m, ensure_ascii=False, indent=2))
    faces = sum(len(e['faces']) for e in m['elements'])
    print('%s: %d elements, %d faces' % (fname, len(m['elements']), faces))


if __name__ == '__main__':
    build('replicator_lower.json', 5, 16, DOCK_LO, True)     # паз от нижнего гнезда вверх до стыка блоков
    build('replicator_upper.json', 0, 12.5, DOCK_HI, False)  # паз от стыка вверх до верхнего гнезда
