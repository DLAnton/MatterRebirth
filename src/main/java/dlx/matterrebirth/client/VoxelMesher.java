package dlx.matterrebirth.client;

import java.util.ArrayList;
import java.util.List;

/**
 * Оптимизация модели синхронизатора (21.11): коробки вокселей → только видимые грани, слитые в прямоугольники.
 * Коробки раскладываются в сетку вокселей с цветом (при пересечении цвет у более поздней в списке — так она и рисовалась
 * последней). Грань вокселя нужна, только если соседняя клетка пустая. Грани, прижатые к голове, остаются: у стойки
 * для брони головы-куба нет (палка), у невидимого игрока голова не рисуется, а синхронизатор виден (Антон 21.11: без них
 * на стойке детали были видны насквозь). Затем по каждому направлению и плоскости соседние грани одного цвета
 * сливаются жадно: сначала вдоль первой оси плоскости, потом полосы расширяются по второй. Без зависимостей от игры —
 * результат проверяется отдельной программой на тех же коробках.
 */
final class VoxelMesher {

    private VoxelMesher() {
    }

    /**
     * Прямоугольник граней: axis — ось нормали (0 x, 1 y, 2 z), sign — её знак (+1 / −1), plane — координата плоскости
     * грани, [u0, u1) × [v0, v1) — по осям плоскости u = (axis + 1) % 3, v = (axis + 2) % 3; rgb — цвет.
     */
    static final class Quad {
        final int axis, sign, plane, u0, u1, v0, v1, rgb;

        Quad(int axis, int sign, int plane, int u0, int u1, int v0, int v1, int rgb) {
            this.axis = axis;
            this.sign = sign;
            this.plane = plane;
            this.u0 = u0;
            this.u1 = u1;
            this.v0 = v0;
            this.v1 = v1;
            this.rgb = rgb;
        }
    }

    /** boxes — по строке на коробку: x, y, z, dx, dy, dz, rgb (воксели). */
    static List<Quad> mesh(List<int[]> boxes) {
        List<Quad> out = new ArrayList<>();
        if (boxes.isEmpty()) {
            return out;
        }
        int[] min = {Integer.MAX_VALUE, Integer.MAX_VALUE, Integer.MAX_VALUE};
        int[] max = {Integer.MIN_VALUE, Integer.MIN_VALUE, Integer.MIN_VALUE};
        for (int[] b : boxes) {
            for (int a = 0; a < 3; a++) {
                min[a] = Math.min(min[a], b[a]);
                max[a] = Math.max(max[a], b[a] + b[a + 3]);
            }
        }
        int sx = max[0] - min[0], sy = max[1] - min[1], sz = max[2] - min[2];
        int[] grid = new int[sx * sy * sz]; // 0 — пусто, иначе rgb | 0x1000000
        for (int[] b : boxes) {
            for (int x = b[0]; x < b[0] + b[3]; x++) {
                for (int y = b[1]; y < b[1] + b[4]; y++) {
                    for (int z = b[2]; z < b[2] + b[5]; z++) {
                        grid[((x - min[0]) * sy + (y - min[1])) * sz + (z - min[2])] = b[6] | 0x1000000;
                    }
                }
            }
        }
        int[] c = new int[3], n = new int[3];
        for (int axis = 0; axis < 3; axis++) {
            int ua = (axis + 1) % 3, va = (axis + 2) % 3;
            int nu = max[ua] - min[ua], nv = max[va] - min[va];
            int[] mask = new int[nu * nv];
            for (int sign = -1; sign <= 1; sign += 2) {
                for (int p = min[axis]; p < max[axis]; p++) {
                    // маска видимых граней вокселей слоя p, смотрящих в сторону sign
                    for (int iu = 0; iu < nu; iu++) {
                        for (int iv = 0; iv < nv; iv++) {
                            c[axis] = p;
                            c[ua] = min[ua] + iu;
                            c[va] = min[va] + iv;
                            int cell = cell(grid, min, max, sy, sz, c);
                            int m = 0;
                            if (cell != 0) {
                                n[0] = c[0];
                                n[1] = c[1];
                                n[2] = c[2];
                                n[axis] += sign;
                                if (cell(grid, min, max, sy, sz, n) == 0) {
                                    m = cell;
                                }
                            }
                            mask[iu * nv + iv] = m;
                        }
                    }
                    int plane = sign > 0 ? p + 1 : p;
                    // жадное слияние: полоса вдоль u, затем расширение по v
                    for (int iv = 0; iv < nv; iv++) {
                        for (int iu = 0; iu < nu; ) {
                            int m = mask[iu * nv + iv];
                            if (m == 0) {
                                iu++;
                                continue;
                            }
                            int w = 1;
                            while (iu + w < nu && mask[(iu + w) * nv + iv] == m) {
                                w++;
                            }
                            int h = 1;
                            grow:
                            while (iv + h < nv) {
                                for (int k = 0; k < w; k++) {
                                    if (mask[(iu + k) * nv + iv + h] != m) {
                                        break grow;
                                    }
                                }
                                h++;
                            }
                            for (int k = 0; k < w; k++) {
                                for (int l = 0; l < h; l++) {
                                    mask[(iu + k) * nv + iv + l] = 0;
                                }
                            }
                            out.add(new Quad(axis, sign, plane, min[ua] + iu, min[ua] + iu + w, min[va] + iv, min[va] + iv + h,
                                    m & 0xFFFFFF));
                            iu += w;
                        }
                    }
                }
            }
        }
        return out;
    }

    private static int cell(int[] grid, int[] min, int[] max, int sy, int sz, int[] c) {
        for (int a = 0; a < 3; a++) {
            if (c[a] < min[a] || c[a] >= max[a]) {
                return 0;
            }
        }
        return grid[((c[0] - min[0]) * sy + (c[1] - min[1])) * sz + (c[2] - min[2])];
    }
}
