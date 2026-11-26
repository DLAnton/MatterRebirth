# Логотип мода — ядро в спокойном переливе (Антон 16.11, 22.11).
# logo.png 128x128 (кадр 0, пиксель ядра = 8x8) -> src/main/resources/assets/matterrebirth/logo.png (logoFile в mcmod.info);
# в меню «Моды» его оживляет client/ModListLogo теми же кадрами, что у предмета. out/logo_curseforge.gif 512x512 — превью для CurseForge.
import os, sys
from PIL import Image
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import gen_core as C

RES = os.path.join(HERE, '..', '..', 'src', 'main', 'resources', 'assets', 'matterrebirth')


def logo(path, scale=8):
    C.frame(0).resize((16 * scale, 16 * scale), Image.NEAREST).save(path)


def curseforge_gif(path, scale=32):
    fr = []
    for i in range(C.N):
        f = C.frame(i).resize((16 * scale, 16 * scale), Image.NEAREST)
        fr.append(f)
    # прозрачный фон: палитра с прозрачным индексом
    pal = [im.convert('RGBA') for im in fr]
    pal[0].save(path, save_all=True, append_images=pal[1:], duration=50, loop=0, disposal=2)


if __name__ == '__main__':
    out = sys.argv[1] if len(sys.argv) > 1 else RES
    os.makedirs(C.OUT, exist_ok=True)
    logo(os.path.join(out, 'logo.png'))
    curseforge_gif(os.path.join(C.OUT, 'logo_curseforge.gif'))
    print('ok')
