"""Корпус лазерного проектора, облик «Скошенная оправа» (вариант А, Антон 22.11): replicator_projector.png 32x32.
Четверти: верх-лево — бок (рамка шва 1 тексель), верх-право — верх с тремя щелями радиатора, низ-лево — скос с рамкой
линзы, низ-право — лицо линзы (белое с серым ободком, цвет линзы — вершинами). Палитра корпуса: cdd7d8 и шов c0c8c9,
щели радиатора — тень паза IC2 b4b9b9. Запуск: python3 gen_projector.py OUT_DIR"""
import os, sys
from PIL import Image
P, L, R3 = (205, 215, 216), (192, 200, 201), (180, 185, 185)
im = Image.new('RGB', (32, 32), P); px = im.load()
def border(ox, oy, c=L, a=0, b=15):
    for i in range(a, b + 1):
        px[ox + i, oy + a] = px[ox + i, oy + b] = px[ox + a, oy + i] = px[ox + b, oy + i] = c
border(0, 0); border(16, 0); border(0, 16)
for y in (5, 8, 11):                      # радиатор на верхе
    for x in range(4, 12): px[16 + x, y] = R3
border(0, 16, a=3, b=12)                  # рамка линзы на скосе
for x in range(16):                       # лицо линзы
    for y in range(16):
        px[16 + x, 16 + y] = (154, 154, 154) if min(x, y, 15 - x, 15 - y) < 2 else (255, 255, 255)
out = sys.argv[1] if len(sys.argv) > 1 else '.'
im.save(os.path.join(out, 'replicator_projector.png'))
