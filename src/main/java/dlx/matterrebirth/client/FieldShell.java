package dlx.matterrebirth.client;

import java.util.Arrays;

/**
 * 5н-5, поле удержания: оболочка вокруг тела и её цвет по вершинам (раскадровка v7, raspad.js: bodySdf, shellMesh,
 * shellMat). Без Minecraft и OpenGL — считается в фоне и проверяется вне игры (raspad-tests/fieldtest).
 *
 * Оболочка — ОДНА цельная поверхность (Антон 06.12): гладкое объединение коробок модели, у рёбер OFF от кожи, грани
 * «подушкой»; сетка — surface nets по полю расстояний с шагом H, нормали — градиент поля. Координаты — пиксели модели
 * машины от точки под ступнями клона (x, z — от оси клона, y — вверх от ступней).
 *
 * Цвет считается по вершинам на процессоре и складывается со светом (работает с шейдерпаком): в лоб оболочки почти не
 * видно, к краю — радужная кайма (Френель), кромки формирования и срыва светятся.
 */
final class FieldShell {

    /** У рёбер коробок — столько от кожи; сглаживание стыков; шаг сетки; выпуклость середины грани (px модели машины). */
    static final float OFF = 0.22F, K = 1.1F, H = 0.25F, BULGE = 0.3F;

    /** Вершины: место и нормаль (по 3), путь по оболочке от излучателей, порог срыва «рваный фронт» (5н-13). */
    final float[] pos, nor, em, tear;
    /** Четырёхугольники: по 4 номера вершин. */
    final int[] quads;
    final int nv;
    final float emMax;
    long cpuNs;

    private final float[][] box;
    /** Путь волны деструктора в вершинах: по высоте тела (см. build). */
    float[] wave;

    private FieldShell(float[][] box, float[] pos, float[] nor, float[] em, float[] tear, int[] quads, float emMax) {
        this.box = box;
        this.pos = pos;
        this.nor = nor;
        this.em = em;
        this.tear = tear;
        this.quads = quads;
        this.nv = em.length;
        this.emMax = emMax;
    }

    /** Расстояние до этой оболочки (минус — внутри) в её координатах (px модели от ступней, как вершины). */
    float dist(float x, float y, float z) {
        return sdf(box, x, y, z);
    }

    /** Расстояние до оболочки (минус — внутри) в точке модели; b — коробки {x0, y0, z0, x1, y1, z1} в px модели машины. */
    static float sdf(float[][] b, float x, float y, float z) {
        float d = 1e9F;
        for (float[] o : b) {
            float hx = (o[3] - o[0]) / 2, hy = (o[4] - o[1]) / 2, hz = (o[5] - o[2]) / 2;
            float lx = x, ly = y, lz = z;
            if (o.length > 6) { // часть в позе (погибший): точку — в свои координаты коробки (поворот обратно, сдвиг обратно)
                float dx = x - o[15], dy = y - o[16], dz = z - o[17];
                lx = o[6] * dx + o[7] * dy + o[8] * dz;
                ly = o[9] * dx + o[10] * dy + o[11] * dz;
                lz = o[12] * dx + o[13] * dy + o[14] * dz;
            }
            float cx = lx - (o[0] + o[3]) / 2, cy = ly - (o[1] + o[4]) / 2, cz = lz - (o[2] + o[5]) / 2;
            float qx = Math.abs(cx) - hx, qy = Math.abs(cy) - hy, qz = Math.abs(cz) - hz;
            float nx = cx / hx, ny = cy / hy, nz = cz / hz, ax = Math.abs(nx), ay = Math.abs(ny), az = Math.abs(nz);
            float pil = ax >= ay && ax >= az ? Math.max(0, 1 - ny * ny) * Math.max(0, 1 - nz * nz)
                    : ay >= az ? Math.max(0, 1 - nx * nx) * Math.max(0, 1 - nz * nz) : Math.max(0, 1 - nx * nx) * Math.max(0, 1 - ny * ny);
            float mx = Math.max(qx, 0), my = Math.max(qy, 0), mz = Math.max(qz, 0);
            float e = (float) Math.sqrt(mx * mx + my * my + mz * mz) + Math.min(Math.max(qx, Math.max(qy, qz)), 0) - BULGE * pil;
            float h = Math.max(K - Math.abs(d - e), 0) / K;
            d = Math.min(d, e) - h * h * K * 0.25F;
        }
        return d - OFF;
    }

    /** Оболочка для коробок скина в пикселях клона (MUSCLE_BOXES), scale — пиксель клона в пикселях модели машины. */
    /** Волны деструктора по высоте тела, пиксели клона: пояс, до макушки, до ступней (CloneRenderer.DW_Y, DW_UP, DW_DN). */
    private static final float WAVE_Y = 16, WAVE_UP = 16.5F, WAVE_DN = 16;

    static FieldShell build(float[][] clonePx, float scale) {
        return build(clonePx, scale, null, 0);
    }

    /**
     * То же для тела в позе (погибший обмяк): pose[i] — матрица части i по столбцам (поворот и сдвиг, пиксели клона),
     * shiftZ — сдвиг всей фигуры назад (CloneRenderer.DEAD_SHIFT). Оболочка обнимает части там, где они лежат.
     */
    static FieldShell build(float[][] clonePx, float scale, float[][] pose, float shiftZ) {
        long t0 = System.nanoTime();
        float[][] b = new float[clonePx.length][pose == null ? 6 : 18];
        float x0 = 1e9F, y0 = 1e9F, z0 = 1e9F, x1 = -1e9F, y1 = -1e9F, z1 = -1e9F;
        for (int i = 0; i < b.length; i++) {
            for (int k = 0; k < 6; k++) {
                b[i][k] = clonePx[i][k] * scale;
            }
            if (pose == null) {
                x0 = Math.min(x0, b[i][0]);
                y0 = Math.min(y0, b[i][1]);
                z0 = Math.min(z0, b[i][2]);
                x1 = Math.max(x1, b[i][3]);
                y1 = Math.max(y1, b[i][4]);
                z1 = Math.max(z1, b[i][5]);
                continue;
            }
            float[] a = pose[i], o = b[i];
            for (int r = 0; r < 3; r++) { // обратный поворот = транспонированный: строка r — столбец r матрицы позы
                o[6 + r * 3] = a[r * 4];
                o[7 + r * 3] = a[r * 4 + 1];
                o[8 + r * 3] = a[r * 4 + 2];
            }
            o[15] = a[12] * scale;
            o[16] = a[13] * scale;
            o[17] = (a[14] - shiftZ) * scale;
            for (int c = 0; c < 8; c++) {
                float x = (c & 1) == 0 ? o[0] : o[3], y = (c & 2) == 0 ? o[1] : o[4], z = (c & 4) == 0 ? o[2] : o[5];
                float tx = a[0] * x + a[4] * y + a[8] * z + o[15], ty = a[1] * x + a[5] * y + a[9] * z + o[16], tz = a[2] * x + a[6] * y + a[10] * z + o[17];
                x0 = Math.min(x0, tx);
                y0 = Math.min(y0, ty);
                z0 = Math.min(z0, tz);
                x1 = Math.max(x1, tx);
                y1 = Math.max(y1, ty);
                z1 = Math.max(z1, tz);
            }
        }
        x0 -= 2;
        y0 -= 2;
        z0 -= 2;
        int nx = (int) Math.ceil((x1 + 2 - x0) / H), ny = (int) Math.ceil((y1 + 2 - y0) / H), nz = (int) Math.ceil((z1 + 2 - z0) / H);
        float[] f = new float[(nx + 1) * (ny + 1) * (nz + 1)];
        for (int i = 0; i <= nx; i++) {
            for (int j = 0; j <= ny; j++) {
                for (int k = 0; k <= nz; k++) {
                    f[(i * (ny + 1) + j) * (nz + 1) + k] = sdf(b, x0 + i * H, y0 + j * H, z0 + k * H);
                }
            }
        }
        int[] vert = new int[nx * ny * nz];
        Arrays.fill(vert, -1);
        float[] pos = new float[1024], nor = new float[1024];
        int nv = 0;
        int[][] edges = {{0, 1}, {2, 3}, {4, 5}, {6, 7}, {0, 2}, {1, 3}, {4, 6}, {5, 7}, {0, 4}, {1, 5}, {2, 6}, {3, 7}};
        float[] c = new float[8];
        for (int i = 0; i < nx; i++) {
            for (int j = 0; j < ny; j++) {
                for (int k = 0; k < nz; k++) {
                    int m = 0;
                    for (int q = 0; q < 8; q++) {
                        c[q] = f[((i + (q >> 2 & 1)) * (ny + 1) + j + (q >> 1 & 1)) * (nz + 1) + k + (q & 1)];
                        if (c[q] < 0) {
                            m |= 1 << q;
                        }
                    }
                    if (m == 0 || m == 255) {
                        continue;
                    }
                    float sx = 0, sy = 0, sz = 0;
                    int n = 0;
                    for (int[] e : edges) {
                        int a = e[0], d = e[1];
                        if (c[a] < 0 == c[d] < 0) {
                            continue;
                        }
                        float t = c[a] / (c[a] - c[d]);
                        sx += (a >> 2 & 1) + ((d >> 2 & 1) - (a >> 2 & 1)) * t;
                        sy += (a >> 1 & 1) + ((d >> 1 & 1) - (a >> 1 & 1)) * t;
                        sz += (a & 1) + ((d & 1) - (a & 1)) * t;
                        n++;
                    }
                    float px = x0 + (i + sx / n) * H, py = y0 + (j + sy / n) * H, pz = z0 + (k + sz / n) * H, g = 0.05F;
                    float gx = sdf(b, px + g, py, pz) - sdf(b, px - g, py, pz), gy = sdf(b, px, py + g, pz) - sdf(b, px, py - g, pz),
                            gz = sdf(b, px, py, pz + g) - sdf(b, px, py, pz - g);
                    float gl = (float) Math.sqrt(gx * gx + gy * gy + gz * gz);
                    if (gl < 1e-9F) {
                        gl = 1;
                    }
                    if (nv * 3 + 3 > pos.length) {
                        pos = Arrays.copyOf(pos, pos.length * 2);
                        nor = Arrays.copyOf(nor, nor.length * 2);
                    }
                    vert[(i * ny + j) * nz + k] = nv;
                    pos[nv * 3] = px;
                    pos[nv * 3 + 1] = py;
                    pos[nv * 3 + 2] = pz;
                    nor[nv * 3] = gx / gl;
                    nor[nv * 3 + 1] = gy / gl;
                    nor[nv * 3 + 2] = gz / gl;
                    nv++;
                }
            }
        }
        int[] quads = new int[1024];
        int nq = 0;
        for (int i = 1; i < nx; i++) {
            for (int j = 1; j < ny; j++) {
                for (int k = 1; k < nz; k++) {
                    boolean in = f[(i * (ny + 1) + j) * (nz + 1) + k] < 0;
                    for (int a = 0; a < 3; a++) {
                        boolean other = f[((i + (a == 0 ? 1 : 0)) * (ny + 1) + j + (a == 1 ? 1 : 0)) * (nz + 1) + k + (a == 2 ? 1 : 0)] < 0;
                        if (in == other) {
                            continue;
                        }
                        int v0, v1, v2, v3;
                        if (a == 0) {
                            v0 = vert[(i * ny + j - 1) * nz + k - 1];
                            v1 = vert[(i * ny + j) * nz + k - 1];
                            v2 = vert[(i * ny + j) * nz + k];
                            v3 = vert[(i * ny + j - 1) * nz + k];
                        } else if (a == 1) {
                            v0 = vert[((i - 1) * ny + j) * nz + k - 1];
                            v1 = vert[((i - 1) * ny + j) * nz + k];
                            v2 = vert[(i * ny + j) * nz + k];
                            v3 = vert[(i * ny + j) * nz + k - 1];
                        } else {
                            v0 = vert[((i - 1) * ny + j - 1) * nz + k];
                            v1 = vert[(i * ny + j - 1) * nz + k];
                            v2 = vert[(i * ny + j) * nz + k];
                            v3 = vert[((i - 1) * ny + j) * nz + k];
                        }
                        if (v0 < 0 || v1 < 0 || v2 < 0 || v3 < 0) {
                            continue;
                        }
                        if (nq * 4 + 4 > quads.length) {
                            quads = Arrays.copyOf(quads, quads.length * 2);
                        }
                        quads[nq * 4] = v0;
                        quads[nq * 4 + 1] = in ? v1 : v3; // отбор граней выключен: порядок обхода не важен, но пусть наружу
                        quads[nq * 4 + 2] = v2;
                        quads[nq * 4 + 3] = in ? v3 : v1;
                        nq++;
                    }
                }
            }
        }
        pos = Arrays.copyOf(pos, nv * 3);
        nor = Arrays.copyOf(nor, nv * 3);
        quads = Arrays.copyOf(quads, nq * 4);
        // путь ПО ОБОЛОЧКЕ от излучателей (макушка — потолок, ступни — кольцо пола): кромка формирования обтекает фигуру
        int[] deg = new int[nv + 1];
        for (int q = 0; q < nq * 4; q++) {
            deg[quads[q] + 1] += 2;
        }
        for (int i = 0; i < nv; i++) {
            deg[i + 1] += deg[i];
        }
        int[] adj = new int[deg[nv]], fill = new int[nv];
        for (int q = 0; q < nq; q++) {
            for (int e = 0; e < 4; e++) {
                int a = quads[q * 4 + e], d = quads[q * 4 + (e + 1) % 4];
                adj[deg[a] + fill[a]++] = d;
                adj[deg[d] + fill[d]++] = a;
            }
        }
        float ytop = -1e9F, ybot = 1e9F;
        for (int i = 0; i < nv; i++) {
            ytop = Math.max(ytop, pos[i * 3 + 1]);
            ybot = Math.min(ybot, pos[i * 3 + 1]);
        }
        float[] em = new float[nv];
        Arrays.fill(em, 1e9F);
        java.util.PriorityQueue<long[]> heap = new java.util.PriorityQueue<>((p, q) -> Float.compare(Float.intBitsToFloat((int) p[0]), Float.intBitsToFloat((int) q[0])));
        for (int i = 0; i < nv; i++) {
            float d = Math.min(ytop - pos[i * 3 + 1], pos[i * 3 + 1] - ybot);
            if (d < 0.35F) {
                em[i] = d;
                heap.add(new long[]{Float.floatToIntBits(d), i});
            }
        }
        while (!heap.isEmpty()) {
            long[] top = heap.poll();
            int i = (int) top[1];
            float d = Float.intBitsToFloat((int) top[0]);
            if (d > em[i]) {
                continue;
            }
            for (int e = deg[i]; e < deg[i] + fill[i]; e++) {
                int j = adj[e];
                float dx = pos[i * 3] - pos[j * 3], dy = pos[i * 3 + 1] - pos[j * 3 + 1], dz = pos[i * 3 + 2] - pos[j * 3 + 2];
                float w = d + (float) Math.sqrt(dx * dx + dy * dy + dz * dz);
                if (w < em[j]) {
                    em[j] = w;
                    heap.add(new long[]{Float.floatToIntBits(w), j});
                }
            }
        }
        float emMax = 0;
        for (int i = 0; i < nv; i++) {
            if (em[i] > 1e8F) {
                em[i] = 0;
            }
            emMax = Math.max(emMax, em[i]);
        }
        // волны деструктора режут тело по высоте самого тела (у погибшего — до позы, срез наклонён вместе с частью):
        // фронт поля идёт там же во всех случаях — путь = доля высоты от макушки/ступней к поясу (как
        // CloneRenderer.destroyOrder), а не путь по оболочке (на плечах и руках они расходятся)
        float[] wave = new float[nv];
        {
            for (int i = 0; i < nv; i++) {
                float x = pos[i * 3], y = pos[i * 3 + 1], z = pos[i * 3 + 2], best = 1e9F, ly = y;
                for (float[] o : pose == null ? new float[0][] : b) {
                    float dx = x - o[15], dy = y - o[16], dz = z - o[17];
                    float px = o[6] * dx + o[7] * dy + o[8] * dz, py = o[9] * dx + o[10] * dy + o[11] * dz, pz = o[12] * dx + o[13] * dy + o[14] * dz;
                    float qx = Math.max(Math.max(o[0] - px, px - o[3]), 0), qy = Math.max(Math.max(o[1] - py, py - o[4]), 0),
                            qz = Math.max(Math.max(o[2] - pz, pz - o[5]), 0), d = qx * qx + qy * qy + qz * qz;
                    if (d < best) {
                        best = d;
                        ly = py;
                    }
                }
                ly /= scale;
                float u = ly >= WAVE_Y ? (ly - WAVE_Y) / WAVE_UP : (WAVE_Y - ly) / WAVE_DN;
                // ровный фронт у всех тел (выбор Антона 12.12: «ровный везде, как на трупе») — без волнения
                wave[i] = emMax * (1 - Math.max(0, Math.min(1, u)));
            }
        }
        // 5н-13, «рваный фронт»: порог срыва = 0,7·близость к поясу + 0,25·крупный шум + 0,05·мелкий шум
        float[] tear = new float[nv];
        for (int i = 0; i < nv; i++) {
            float x = pos[i * 3], y = pos[i * 3 + 1], z = pos[i * 3 + 2];
            tear[i] = emMax * (0.7F * (1 - em[i] / emMax) + 0.25F * noise(x * 0.45F, y * 0.45F, z * 0.45F) + 0.05F * noise(x * 2.1F, y * 2.1F, z * 2.1F));
        }
        FieldShell s = new FieldShell(b, pos, nor, em, tear, quads, emMax);
        s.wave = wave;
        s.cpuNs = System.nanoTime() - t0;
        return s;
    }

    private static float hash(int x, int y, int z) {
        int h = x * 374761393 + y * 668265263 + z * 1274126177;
        h = (h ^ (h >>> 13)) * 1274126177;
        return ((h ^ (h >>> 16)) & 0xFFFFFFFFL) / 4294967296F;
    }

    /** Объёмный шум 0..1. */
    static float noise(float x, float y, float z) {
        int ix = (int) Math.floor(x), iy = (int) Math.floor(y), iz = (int) Math.floor(z);
        float fx = x - ix, fy = y - iy, fz = z - iz;
        fx = fx * fx * (3 - 2 * fx);
        fy = fy * fy * (3 - 2 * fy);
        fz = fz * fz * (3 - 2 * fz);
        float a = lerp(lerp(hash(ix, iy, iz), hash(ix + 1, iy, iz), fx), lerp(hash(ix, iy + 1, iz), hash(ix + 1, iy + 1, iz), fx), fy);
        float d = lerp(lerp(hash(ix, iy, iz + 1), hash(ix + 1, iy, iz + 1), fx), lerp(hash(ix, iy + 1, iz + 1), hash(ix + 1, iy + 1, iz + 1), fx), fy);
        return lerp(a, d, fz);
    }

    private static float lerp(float a, float b, float t) {
        return a + (b - a) * t;
    }

    /** Расстояние до оболочки в точке (px модели машины от ступней): минус — внутри поля. */
    float sdf(float x, float y, float z) {
        return sdf(box, x, y, z);
    }

    /**
     * Внутри ли поля точка: ровно то же, что sdf(x, y, z) < 0. Расстояние по коробкам только убывает (плавный минимум:
     * d = min(d, e) − неотрицательное), поэтому, как только оно стало меньше OFF, ответ известен и остальные коробки не нужны.
     */
    boolean inside(float x, float y, float z) {
        float[][] b = box;
        float d = 1e9F;
        for (float[] o : b) {
            float hx = (o[3] - o[0]) / 2, hy = (o[4] - o[1]) / 2, hz = (o[5] - o[2]) / 2;
            float lx = x, ly = y, lz = z;
            if (o.length > 6) {
                float dx = x - o[15], dy = y - o[16], dz = z - o[17];
                lx = o[6] * dx + o[7] * dy + o[8] * dz;
                ly = o[9] * dx + o[10] * dy + o[11] * dz;
                lz = o[12] * dx + o[13] * dy + o[14] * dz;
            }
            float cx = lx - (o[0] + o[3]) / 2, cy = ly - (o[1] + o[4]) / 2, cz = lz - (o[2] + o[5]) / 2;
            float qx = Math.abs(cx) - hx, qy = Math.abs(cy) - hy, qz = Math.abs(cz) - hz;
            float nx = cx / hx, ny = cy / hy, nz = cz / hz, ax = Math.abs(nx), ay = Math.abs(ny), az = Math.abs(nz);
            float pil = ax >= ay && ax >= az ? Math.max(0, 1 - ny * ny) * Math.max(0, 1 - nz * nz)
                    : ay >= az ? Math.max(0, 1 - nx * nx) * Math.max(0, 1 - nz * nz) : Math.max(0, 1 - nx * nx) * Math.max(0, 1 - ny * ny);
            float mx = Math.max(qx, 0), my = Math.max(qy, 0), mz = Math.max(qz, 0);
            float e = (float) Math.sqrt(mx * mx + my * my + mz * mz) + Math.min(Math.max(qx, Math.max(qy, qz)), 0) - BULGE * pil;
            float h = Math.max(K - Math.abs(d - e), 0) / K;
            d = Math.min(d, e) - h * h * K * 0.25F;
            if (d < OFF) {
                return true;
            }
        }
        return false;
    }

    // --- цвет по вершинам ---

    /** Вид поля в кадре: цвет состояния, сила, время (с), кромка формирования, кромка срыва/отпускания. */
    static final class Look {
        float r, g, b, op, time;
        /** Формирование: видна часть с путём от излучателей меньше form; минус — всё. Яркость кромки fglow. */
        float form = -1, fglow = 1;
        /** Рябь: сила в вершинах из {@link #ripple} или null. */
        float[] rip;
        /** Срыв (tearMode: порог «рваный фронт») или отпускание (путь от излучателей): скрыта часть с порогом меньше diss; минус — нет. */
        float diss = -1, soft;
        boolean tearMode;
        /** Поле-деструктор без поля удержания (5н-9): видна только полоса перед фронтом, яркость гаснет на band px пути; 0 — нет. */
        float band;
        /** Порог diss — по пути волны деструктора (высота тела), а не по пути от излучателей. */
        boolean waveMode;
        /** Поле-деструктор: бегущие полосы перед фронтом волны (раскадровка: agg); 0 — нет. */
        float stripe;
        /** Яркость свечения кромки срыва/волны; минус — по мягкости (1 − soft·0,6). Деструктор: 0,5/0,9 (раскадровка: mix·0,5 + 0,1). */
        float gain = -1;
        /** Срыв поля-деструктора (питание пропало): пройденное волнами остаётся открытым — скрыта часть с путём волны меньше cut; минус — нет. */
        float cut = -1;
        /**
         * Преломление (5н-7): сюда shade кладёт по четыре числа на вершину — до кромки срыва/волны, до кромки формирования
         * (NO_EDGE — такой кромки нет; минус — за кромкой, скрыто), силу ряби и смещение вершины по нормали (см. disp);
         * null — не нужно.
         */
        float[] lens;
        /**
         * ВОЗМУЩЕНИЕ ПОЛЯ (правило 15.12, слова Антона: «сама геометрия модели поля должна реагировать на изменения»).
         * Сила возмущения в вершине — те же слагаемые, что у сдвига линзы (FieldLens): дрожь срыва trem, рябь от лучей и
         * частиц, кромка срыва/отпускания/волны sDiss (обратная ширина² sWInv), кромка формирования sForm, бегущие волны
         * деструктора wav; band гасит всё перед фронтом (bandCut — счёт от кромки формирования). Числа ставит HoldField,
         * их же берёт линза — источник один. По этой силе shade кладёт в disp смещение вершины по нормали (px модели):
         * свечение, полоса кромки и линза рисуются по одной сдвинутой модели, поэтому видимая граница поля — настоящая.
         * disp = null — поле спокойно, модель на месте.
         */
        float sDiss, sWInv = 1 / 0.3F, sForm, trem, wav;
        boolean bandCut;
        float[] disp;
    }

    /**
     * Смещение вершины: DISP_MAX · (1 − exp(−сила · DISP_A / DISP_MAX)) px модели наружу — 0,6 px на единицу силы, мягкий
     * потолок 1,2 px (одобрено Антоном по ролику раскадровки 15.12, field-model-waves.mp4). Волны модели длиннее волн сдвига
     * картинки: шаг сетки оболочки 0,25 px, и волны короче ~3 px на ней выходят угловатыми зубцами — дрожь sin(y·2 + t·40)
     * вместо y·4, волны деструктора sin(d·4 − t·14) вместо d·16.
     */
    static final float DISP_A = 0.6F, DISP_MAX = 1.2F;

    /** Сила возмущения от ряби (rip — сумма колец в вершине, до мягкого ограничения). */
    static float ripForce(float rip) {
        return (1 - expNeg(rip * 0.9F)) * 0.7F;
    }

    /** Смещение вершины по нормали (px модели) при силе возмущения sv. */
    static float dispOf(float sv) {
        return DISP_MAX * (1 - expNeg(sv * (DISP_A / DISP_MAX)));
    }

    /**
     * Числа для линзы (Look.lens) у спокойного поля без кромок — те же, что кладёт shade: кромок нет, рябь rip (или
     * null) и смещение вершины от неё. Нужны, когда цвет поля считает видеокарта (FieldGpu), а линзе числа отдаёт процессор.
     */
    void lensCalm(float[] rip, float[] lens) {
        for (int i = 0; i < nv; i++) {
            float r = rip != null ? rip[i] : 0, h = 0;
            if (r > 0) {
                float sv = ripForce(r);
                if (sv > 0) {
                    h = dispOf(sv);
                }
            }
            lens[i * 4] = NO_EDGE;
            lens[i * 4 + 1] = NO_EDGE;
            lens[i * 4 + 2] = r;
            lens[i * 4 + 3] = h;
        }
    }

    /** «Кромки нет» в числах для преломления (Look.lens): так далеко её свет и сдвиг равны нулю. */
    static final float NO_EDGE = 1000F;

    private static final float[] COS = new float[1024];

    static {
        for (int i = 0; i < COS.length; i++) {
            COS[i] = (float) Math.cos(i * 2 * Math.PI / COS.length);
        }
    }

    private static float cosTurns(float t) {
        // номер ячейки = floor(доля оборота · 1024): умножение на 1024 точное, поэтому floor(t · 1024) & 1023 даёт ту же
        // ячейку, что (t − floor(t)) · 1024, без Math.floor (в цикле по вершинам он стоил трети времени)
        float f = t * 1024;
        int q = (int) f;
        if (q > f) {
            q--;
        }
        return COS[q & 1023];
    }

    /**
     * Цвет вершин в out (0xAABBGGRR для BufferBuilder на little-endian — вызывающий кладёт как есть; 0 — вершина не
     * видна). Камера — в координатах оболочки. Возвращает число видимых вершин.
     */
    int shade(Look k, float camX, float camY, float camZ, int[] out) {
        return shade(k, camX, camY, camZ, out, null, null);
    }

    /**
     * То же, но с расстоянием до кромки в sd (минус — за кромкой, скрыто): цвет считается и у скрытых вершин рядом с
     * кромкой — край проводит текстура-профиль по sd для каждого пикселя, а не сетка по вершинам.
     */
    int shade(Look k, float camX, float camY, float camZ, int[] out, float[] sd, int[] glowOut) {
        return shade(k, camX, camY, camZ, out, sd, glowOut, 0, nv);
    }

    /**
     * То же для вершин с i0 по i1 (не включая): вершины друг от друга не зависят, поэтому участки считаются разными
     * потоками одновременно (FieldPar). k и массивы оболочки только читаются, пишутся ячейки своих вершин.
     */
    int shade(Look k, float camX, float camY, float camZ, int[] out, float[] sd, int[] glowOut, int i0, int i1) {
        int seen = 0;
        float form = k.form, diss = k.diss, t = k.time, cut = k.cut;
        boolean fe = form >= 0 || cut >= 0;
        float edge = 0.12F + k.soft * 0.5F, dissGain = k.gain >= 0 ? k.gain : 1 - k.soft * 0.6F;
        float[] disp = k.disp, lens = k.lens;
        float trem = k.trem, sDiss = diss >= 0 ? k.sDiss : 0, sForm = fe ? k.sForm : 0, wav = diss >= 0 ? k.wav : 0;
        float tremPh = t * 40 * 0.15915494F - 0.25F, wavPh = -t * 14 * 0.15915494F - 0.25F; // sin(x) = cosTurns(x/2π − ¼)
        for (int i = i0; i < i1; i++) {
            float dd = 0, fd = 0, d = 1e9F;
            if (diss >= 0) {
                dd = (k.tearMode ? tear[i] : k.waveMode ? wave[i] : em[i]) - diss;
                d = dd;
            }
            if (cut >= 0) {
                fd = em[i] - cut; // срыв посреди разборки: пройденное волнами (путь от излучателей) открыто
                d = Math.min(d, fd);
            } else if (form >= 0) {
                fd = form - em[i];
                if (sd != null) { // фронт формирования слегка волнуется (в раскадровке его шевелит преломление)
                    fd += 0.16F * cosTurns(pos[i * 3] * 0.11F + t * 0.5F) + 0.1F * cosTurns(pos[i * 3 + 2] * 0.17F + pos[i * 3 + 1] * 0.05F - t * 0.7F);
                }
                d = Math.min(d, fd);
            }
            if (sd != null) {
                sd[i] = d;
            }
            float h = 0;
            if (disp != null) {
                if (d > -1.5F) { // глубже за кромкой вершина не рисуется вовсе
                    float sv = 0;
                    if (trem > 0) {
                        sv = trem * (0.6F + 0.4F * cosTurns(pos[i * 3 + 1] * (2 * 0.15915494F) + tremPh));
                    }
                    if (k.rip != null && k.rip[i] > 0) {
                        sv += ripForce(k.rip[i]);
                    }
                    float q = dd * dd;
                    if (q < 4.4F) { // дальше от кромки оба слагаемых — нули (таблица exp кончается на 4)
                        if (sDiss > 0) {
                            sv += sDiss * expNeg(q * k.sWInv);
                        }
                        if (wav > 0) {
                            float wv = 0.5F + 0.5F * cosTurns(dd * (4 * 0.15915494F) + wavPh);
                            sv += wav * expNeg(q / 1.1F) * wv * wv;
                        }
                    }
                    if (sForm > 0 && fd * fd < 1.2F) {
                        sv += sForm * expNeg(fd * fd / 0.3F);
                    }
                    if (sv > 0) {
                        if (k.band > 0) {
                            sv *= expNeg(Math.max(k.bandCut ? fd : dd, 0) / k.band);
                        }
                        h = dispOf(sv);
                    }
                }
                disp[i] = h;
            }
            if (lens != null) {
                lens[i * 4] = diss >= 0 ? dd : NO_EDGE;
                lens[i * 4 + 1] = fe ? fd : NO_EDGE;
                lens[i * 4 + 2] = k.rip != null ? k.rip[i] : 0;
                lens[i * 4 + 3] = h;
            }
            if (d < 0 && (sd == null || d < -1.5F)) {
                out[i] = 0;
                if (glowOut != null) {
                    glowOut[i] = 0;
                }
                continue;
            }
            float x = pos[i * 3], y = pos[i * 3 + 1], z = pos[i * 3 + 2];
            float vx = camX - x, vy = camY - y, vz = camZ - z;
            float fr = 1 - Math.abs(nor[i * 3] * vx + nor[i * 3 + 1] * vy + nor[i * 3 + 2] * vz) / (float) Math.sqrt(vx * vx + vy * vy + vz * vz + 1e-9F);
            float hue = fr * 0.7F + y * 0.025F + t * 0.04F;
            float sr = 0.5F + 0.5F * cosTurns(hue), sg = 0.5F + 0.5F * cosTurns(hue + 0.33F), sb = 0.5F + 0.5F * cosTurns(hue + 0.67F);
            float f3 = fr * fr * fr, rim = 0.02F + 1.15F * f3, white = f3 * f3 * f3 * 0.45F;
            float wave = 0.8F + 0.4F * (0.5F + 0.5F * cosTurns((y * 6 + t * 2.5F + fr * 4) * 0.15915494F - 0.25F));
            float r = ((k.r + (sr - k.r) * 0.55F) * rim + white) * wave, g = ((k.g + (sg - k.g) * 0.55F) * rim + white) * wave,
                    b = ((k.b + (sb - k.b) * 0.55F) * rim + white) * wave;
            if (k.rip != null && k.rip[i] > 0) { // рябь: сумма мягко ограничена — где сходятся лучи, не пересвечивает
                float rp = (1 - (float) Math.exp(-k.rip[i] * 0.9F)) * (0.3F + 0.4F * fr);
                r += ((k.r + (sr - k.r) * 0.5F) * 0.8F + 0.1F) * rp;
                g += ((k.g + (sg - k.g) * 0.5F) * 0.8F + 0.1F) * rp;
                b += ((k.b + (sb - k.b) * 0.5F) * 0.8F + 0.1F) * rp;
            }
            float bd = cut >= 0 ? fd : diss >= 0 ? dd : 0;
            if (k.band > 0 && bd > 0) { // волна деструктора: полоса перед фронтом (раскадровка: c *= exp(−d2/band))
                float fa = expNeg(bd / k.band);
                r *= fa;
                g *= fa;
                b *= fa;
            }
            float glow = 0;
            if (diss >= 0 && dd * dd < edge * 6) {
                glow += (float) Math.exp(-dd * dd / edge) * dissGain;
            }
            if (fe && fd * fd < 0.72F) {
                glow += (float) Math.exp(-fd * fd / 0.12F) * k.fglow;
            }
            if (sd != null) {
                // свечение кромки рисует текстура-профиль для каждого пикселя (та же формула exp(−d²/0,12)); здесь — его
                // цвет в вершине: состояние поля со спектром по углу взгляда, как в раскадровке
                float gk = (diss >= 0 && (!fe || dd <= fd) ? dissGain : k.fglow) * k.op * 255;
                int gr = (int) (((k.r + (sr - k.r) * 0.6F) * 0.9F + 0.25F) * gk), gg = (int) (((k.g + (sg - k.g) * 0.6F) * 0.9F + 0.25F) * gk),
                        gb = (int) (((k.b + (sb - k.b) * 0.6F) * 0.9F + 0.25F) * gk);
                glowOut[i] = 0xFF000000 | (gb > 255 ? 255 : gb) << 16 | (gg > 255 ? 255 : gg) << 8 | (gr > 255 ? 255 : gr);
                glow = 0;
            }
            if (glow > 0) {
                r += ((k.r + (sr - k.r) * 0.6F) * 0.9F + 0.25F) * glow;
                g += ((k.g + (sg - k.g) * 0.6F) * 0.9F + 0.25F) * glow;
                b += ((k.b + (sb - k.b) * 0.6F) * 0.9F + 0.25F) * glow;
            }
            int ir = (int) (r * k.op * 255), ig = (int) (g * k.op * 255), ib = (int) (b * k.op * 255);
            out[i] = 0xFF000000 | (ib > 255 ? 255 : ib) << 16 | (ig > 255 ? 255 : ig) << 8 | (ir > 255 ? 255 : ir);
            if (d >= 0) {
                seen++;
            }
        }
        return seen;
    }


    // --- кромка: профиль свечения ступенями ---

    /** Уровни расстояния до кромки (в долях ширины свечения √w), по которым режутся грани у кромки. */
    private static final float[] LEVELS = {0.3F, 0.65F, 1.05F, 1.9F};
    private static final int A = 10; // x y z d, цвет поля r g b, цвет свечения r g b
    private final float[] pa = new float[12 * A], pb = new float[12 * A], pc = new float[12 * A];

    /** Часть многоугольника src (n вершин) со стороны d·sign >= lv·sign — в dst; возвращает число вершин. */
    private static int clip(float[] src, int n, float[] dst, float lv, float sign) {
        int m = 0;
        for (int i = 0; i < n; i++) {
            int a = i * A, b = (i + 1) % n * A;
            float da = (src[a + 3] - lv) * sign, db = (src[b + 3] - lv) * sign;
            if (da >= 0) {
                System.arraycopy(src, a, dst, m++ * A, A);
            }
            if (da >= 0 != db >= 0) {
                float t = da / (da - db);
                int o = m++ * A;
                for (int k = 0; k < A; k++) {
                    dst[o + k] = src[a + k] + (src[b + k] - src[a + k]) * t;
                }
                dst[o + 3] = lv;
            }
        }
        return m;
    }

    /**
     * passes — сколько раз полоса кладётся (с шейдерпаком 2–3): цвет самого поля в ней делится так, чтобы к дальнему краю
     * (far) сумма слоёв плавно сходила к обычному полю — без ступеньки яркости по краю полосы (она шла по целым граням и
     * прыгала с фазой бегущих полос: видео Антона 12.12).
     */
    private static int emit(float[] p, int n, float[] ePos, int[] eCol, int at, float w, float stripe, float ph, float band, int passes, float far,
            float dA, float gA, float bkA, float dB, float gB, float bkB) {
        if (n < 3) {
            return at;
        }
        for (int i = 1; i < n - 1; i += 2) {
            for (int j = 0; j < 4; j++) {
                int v = (j == 0 ? 0 : Math.min(i + j - 1, n - 1)) * A;
                float d = p[v + 3], g, bk;
                // почти все вершины ломтя лежат на его уровнях разреза (dA снизу, dB сверху): для них свечение и доля слоя
                // посчитаны один раз на кадр теми же формулами (bandsBegin) — числа те же до бита, без exp и sin на вершину
                if (d == dB) {
                    g = gB;
                    bk = bkB;
                } else if (d == dA) {
                    g = gA;
                    bk = bkA;
                } else {
                    g = glowAt(d, w, stripe, ph, band);
                    bk = layerAt(d, passes, far);
                }
                int r = (int) (p[v + 4] * bk + p[v + 7] * g), gr = (int) (p[v + 5] * bk + p[v + 8] * g), b = (int) (p[v + 6] * bk + p[v + 9] * g);
                ePos[at * 3] = p[v];
                ePos[at * 3 + 1] = p[v + 1];
                ePos[at * 3 + 2] = p[v + 2];
                eCol[at++] = 0xFF000000 | (b > 255 ? 255 : b) << 16 | (gr > 255 ? 255 : gr) << 8 | (r > 255 ? 255 : r);
            }
        }
        return at;
    }

    /** Свечение кромки на расстоянии d от неё: профиль exp(−d²/w) и бегущие полосы деструктора (раскадровка). */
    private static float glowAt(float d, float w, float stripe, float ph, float band) {
        float g = (float) Math.exp(-d * d / w);
        if (stripe > 0 && d > 0) { // раскадровка: exp(−d2²/1,1) · w², w = 0,5 + 0,5·sin(d2·16 − time·14); полоса — ещё и exp(−d2/band)
            float wv = 0.5F + 0.5F * (float) Math.sin(d * STRIPE_K - ph);
            g += stripe * expNeg(d * d / 1.1F) * wv * wv * (band > 0 ? expNeg(d / band) : 1);
        }
        return g;
    }

    /** Доля цвета самого поля в одном слое полосы на расстоянии d (см. emit: passes слоёв сходятся к обычному полю у far). */
    private static float layerAt(float d, int passes, float far) {
        return passes <= 1 ? 1 : (1 + (passes - 1) * Math.max(0, 1 - Math.max(0, d) / far)) / passes;
    }

    /**
     * Раскладывает цвета вершин по граням (qcol) и строит кромку: грани ближе 1,9·√w к кромке режутся по самой
     * кромке (sd = 0, снаружи резко) и по уровням LEVELS, в вершинах разреза свечение exp(−d²/w) из раскадровки — так
     * профиль полосы получается почти как посчитанный для каждого пикселя, без текстуры и своего шейдера (с
     * шейдерпаком текстурная кромка гасла: прогон 14). Возвращает число вершин в ePos/eCol.
     */
    int bands(float[] sd, int[] vcol, int[] vglow, int[] qcol, float[] ePos, int[] eCol, float w) {
        return bands(pos, sd, vcol, vglow, qcol, ePos, eCol, w, 0, 0, 0, 1);
    }

    /** Волновое число и скорость фазы бегущих полос деструктора (раскадровка: sin(d2·16 − time·14), time в секундах). */
    private static final float STRIPE_K = 16, STRIPE_W = 14, STRIPE_FAR = 2.2F;
    /**
     * Уровни разреза и фаза полос одного расчёта полосы кромки (cutBegin) и запас на одну грань. У оболочки свой (cut0) —
     * им считает поток отрисовки и участки одной машины (bandsBegin, bandsRange); расчёт машин пачкой (FieldBatch) даёт
     * каждому потоку свой, чтобы потоки считали разные машины на одной оболочке.
     */
    static final class Cut {
        final float[] lv = new float[40];
        int nl;
        float ph, far;
        /** Свечение и доля слоя на уровнях разреза: ячейка 0 — сама кромка (d = 0), l + 1 — уровень lv[l]. */
        final float[] lvD = new float[41], lvG = new float[41], lvBk = new float[41];
        final float[] pa = new float[BAND_SCRATCH], pb = new float[BAND_SCRATCH], pc = new float[BAND_SCRATCH];
    }

    private final Cut cut0 = new Cut();

    /**
     * То же с бегущими полосами деструктора (stripe > 0): полосы уже грани оболочки, поэтому грани перед фронтом
     * режутся по уровням, которые едут вместе с полосами — через четверть периода (гребень, склон, впадина, склон).
     * at — места вершин в этом кадре: сдвинутая возмущением модель (Look.disp) или pos.
     */
    int bands(float[] at3, float[] sd, int[] vcol, int[] vglow, int[] qcol, float[] ePos, int[] eCol, float w, float stripe, float time, float band, int passes) {
        bandsBegin(w, stripe, time, band, passes);
        int r = bandsRange(at3, sd, vcol, vglow, qcol, ePos, eCol, w, stripe, band, passes, 0, quads.length / 4, 0, eCol.length, pa, pb, pc);
        return r < 0 ? -1 - r : r;
    }

    /** Уровни разреза и фаза полос этого кадра — общие для всех участков bandsRange (считает поток отрисовки до них). */
    void bandsBegin(float w, float stripe, float time, float band, int passes) {
        cutBegin(cut0, w, stripe, time, band, passes);
    }

    static void cutBegin(Cut c, float w, float stripe, float time, float band, int passes) {
        float[] lv = c.lv, lvD = c.lvD, lvG = c.lvG, lvBk = c.lvBk;
        float sw = (float) Math.sqrt(w), ph = 0;
        int nl = 0;
        if (stripe > 0) {
            double phase = (double) STRIPE_W * time, quarter = Math.PI / 2;
            float pm = (float) (phase % quarter);
            ph = (float) (phase % (Math.PI * 2));
            for (int i = 0; nl < lv.length; i++) {
                float d = (pm + i * (float) quarter) / STRIPE_K;
                if (d > STRIPE_FAR) {
                    break;
                }
                if (d >= 0.03F) {
                    lv[nl++] = d;
                }
            }
        } else {
            for (float l : LEVELS) {
                lv[nl++] = l * sw;
            }
        }
        c.nl = nl;
        c.ph = ph;
        // граница полосы постоянна: раньше она ехала с фазой полос (2,10–2,20), и грани у края переключались туда-обратно
        float far = c.far = stripe > 0 ? STRIPE_FAR : lv[nl - 1];
        for (int i = 0; i <= nl; i++) {
            float d = i == 0 ? 0 : lv[i - 1];
            lvD[i] = d;
            lvG[i] = glowAt(d, w, stripe, ph, band);
            lvBk[i] = layerAt(d, passes, far);
        }
    }

    /** Запас чисел на одну грань для bandsRange: три таких массива на поток (многоугольник до 12 вершин). */
    static final int BAND_SCRATCH = 12 * A;

    /**
     * Грани с q0 по q1 (не включая; номера граней) после bandsBegin: цвета граней — в qcol, вершины кромки — в ePos/eCol
     * с места from и не дальше to. Грани друг от друга не зависят: участки считаются разными потоками (FieldPar), каждый
     * в свой отрезок ePos/eCol и со своими pa, pb, pc. Возвращает, где кончились вершины кромки; если места не хватило и
     * грань у кромки пропущена — то же число как −1 − число.
     */
    int bandsRange(float[] at3, float[] sd, int[] vcol, int[] vglow, int[] qcol, float[] ePos, int[] eCol, float w, float stripe, float band, int passes,
            int q0, int q1, int from, int to, float[] pa, float[] pb, float[] pc) {
        return bandsCut(at3, sd, vcol, vglow, qcol, ePos, eCol, w, stripe, band, passes, q0, q1, from, to, pa, pb, pc, cut0);
    }

    /** То же по уровням lc (cutBegin): расчёт машин пачкой — у каждого потока свои уровни и свой запас. */
    int bandsCut(float[] at3, float[] sd, int[] vcol, int[] vglow, int[] qcol, float[] ePos, int[] eCol, float w, float stripe, float band, int passes,
            int q0, int q1, int from, int to, float[] pa, float[] pb, float[] pc, Cut lc) {
        float[] lv = lc.lv, lvD = lc.lvD, lvG = lc.lvG, lvBk = lc.lvBk;
        int nl = lc.nl;
        float ph = lc.ph, far = lc.far;
        boolean full = false;
        int at = from, cap = to - 4 * 6 * (nl + 1);
        for (int q = q0 * 4, qe = q1 * 4; q < qe; q += 4) {
            float lo = 1e9F, hi = -1e9F;
            for (int j = 0; j < 4; j++) {
                float d = sd[quads[q + j]];
                lo = Math.min(lo, d);
                hi = Math.max(hi, d);
            }
            if (lo >= far) {
                for (int j = 0; j < 4; j++) {
                    qcol[q + j] = vcol[quads[q + j]];
                }
                continue;
            }
            qcol[q] = qcol[q + 1] = qcol[q + 2] = qcol[q + 3] = 0;
            if (hi < 0) {
                continue;
            }
            if (at > cap) {
                full = true;
                continue;
            }
            for (int j = 0; j < 4; j++) {
                int v = quads[q + j], o = j * A, c = vcol[v], g = vglow[v];
                pa[o] = at3[v * 3];
                pa[o + 1] = at3[v * 3 + 1];
                pa[o + 2] = at3[v * 3 + 2];
                pa[o + 3] = sd[v];
                pa[o + 4] = c & 255;
                pa[o + 5] = c >> 8 & 255;
                pa[o + 6] = c >> 16 & 255;
                pa[o + 7] = g & 255;
                pa[o + 8] = g >> 8 & 255;
                pa[o + 9] = g >> 16 & 255;
            }
            float[] cur = pb, nxt = pa;
            int n = lo < 0 ? clip(pa, 4, cur, 0, 1) : 4;
            if (lo >= 0) {
                cur = pa;
                nxt = pb;
            }
            int pl = 0; // нижний уровень текущего ломтя: 0 — кромка, l + 1 — уровень lv[l]
            for (int l = 0; l < nl && n >= 3; l++) {
                float cut = lv[l];
                if (hi <= cut) {
                    break;
                }
                if (lo < cut) {
                    at = emit(pc, clip(cur, n, pc, cut, -1), ePos, eCol, at, w, stripe, ph, band, passes, far, lvD[pl], lvG[pl], lvBk[pl], cut, lvG[l + 1], lvBk[l + 1]);
                    pl = l + 1;
                    n = clip(cur, n, nxt, cut, 1);
                    float[] t = cur;
                    cur = nxt;
                    nxt = t;
                }
            }
            at = emit(cur, n, ePos, eCol, at, w, stripe, ph, band, passes, far, lvD[pl], lvG[pl], lvBk[pl], Float.NaN, 0, 0);
        }
        return full ? -1 - at : at;
    }

    // --- вершины в буфер видеокарты: по 16 байт (место тремя числами и цвет), по 4 на грань ---

    /**
     * Сколько граней с q0 по q1 (не включая) видно: у грани хотя бы одна вершина с цветом не ноль. Ноль (с альфой 0) у всех
     * четырёх — грань скрыта за кромкой или отдана полосе кромки (bandsRange); при сложении по альфе она в кадр ничего не
     * добавляет, поэтому в буфер не идёт.
     */
    static int litQuads(int[] qcol, int q0, int q1) {
        int n = 0;
        for (int q = q0 * 4, e = q1 * 4; q < e; q += 4) {
            if ((qcol[q] | qcol[q + 1] | qcol[q + 2] | qcol[q + 3]) != 0) {
                n++;
            }
        }
        return n;
    }

    /**
     * Видимые грани с q0 по q1 — в to подряд с вершины номер at: места вершин из at3 (модель этого кадра), цвета из qcol.
     * Те же числа и в том же порядке, что шли в кадр массивами вершин, только без скрытых граней. Возвращает, где кончил.
     * Участки граней пишут разные потоки, каждый в свой отрезок to (запись по номеру ячейки, без общего указателя).
     */
    int packBody(float[] at3, int[] qcol, int q0, int q1, java.nio.IntBuffer to, int at) {
        int o = at * 4;
        for (int q = q0 * 4, e = q1 * 4; q < e; q += 4) {
            if ((qcol[q] | qcol[q + 1] | qcol[q + 2] | qcol[q + 3]) == 0) {
                continue;
            }
            for (int j = 0; j < 4; j++) {
                int v = quads[q + j] * 3;
                to.put(o, Float.floatToRawIntBits(at3[v]));
                to.put(o + 1, Float.floatToRawIntBits(at3[v + 1]));
                to.put(o + 2, Float.floatToRawIntBits(at3[v + 2]));
                to.put(o + 3, qcol[q + j]);
                o += 4;
            }
        }
        return o / 4;
    }

    /** Все грани с q0 по q1 — в to с вершины q0·4 (поле без кромок: скрытых граней нет): места из at3, цвета вершин из vcol. */
    void packAll(float[] at3, int[] vcol, int q0, int q1, java.nio.IntBuffer to) {
        int o = q0 * 16;
        for (int q = q0 * 4, e = q1 * 4; q < e; q++) {
            int i = quads[q], v = i * 3;
            to.put(o, Float.floatToRawIntBits(at3[v]));
            to.put(o + 1, Float.floatToRawIntBits(at3[v + 1]));
            to.put(o + 2, Float.floatToRawIntBits(at3[v + 2]));
            to.put(o + 3, vcol[i]);
            o += 4;
        }
    }

    /** n вершин полосы кромки (ePos, eCol с места from) — в to с вершины номер at. */
    static void packEdge(float[] ePos, int[] eCol, int from, int n, java.nio.IntBuffer to, int at) {
        int o = at * 4;
        for (int i = from, e = from + n; i < e; i++) {
            to.put(o, Float.floatToRawIntBits(ePos[i * 3]));
            to.put(o + 1, Float.floatToRawIntBits(ePos[i * 3 + 1]));
            to.put(o + 2, Float.floatToRawIntBits(ePos[i * 3 + 2]));
            to.put(o + 3, eCol[i]);
            o += 4;
        }
    }

    // --- прогрев ---

    /** Прогрев кода поля закончен (warm): до этого расчёт идёт одним потоком. */
    static volatile boolean warmDone;
    /** Чем кончился прогрев — для журнала. */
    static volatile String warmNote = "not started";

    /**
     * Прогрев (прогоны 47–48). Java первые вызовы нового пути кода исполняет медленно, до компиляции; на нескольких потоках
     * сразу — ещё в 3–5 раз медленнее: первый срыв поля и первый деструктор после запуска игры давали кадры по 150–200 мс.
     * Поэтому один раз за запуск игры все пути расчёта (shade, ripple, bandsRange во всех состояниях поля: покой, рябь,
     * формирование, срыв, затягивание, отпускание, волны деструктора и их срыв; с преломлением и без; один и три слоя
     * полосы) прогоняются в фоновом потоке на СВОЕЙ оболочке и своих массивах — к первому настоящему кадру код уже
     * собран. Числа случайные, но с постоянным зерном; на экран ничего не идёт. Вызывать из фонового потока.
     */
    static void warm(float[][] clonePx, float scale) {
        long t0 = System.nanoTime();
        int calls = 0;
        try {
            FieldShell s = build(clonePx, scale);
            java.util.Random r = new java.util.Random(7);
            int nv = s.nv, nq = s.quads.length / 4, cap = 200000;
            float[] hits = new float[72 * HIT], rip = new float[nv], sd = new float[nv], disp = new float[nv], lens = new float[nv * 4], at = new float[nv * 3];
            int[] out = new int[nv], glow = new int[nv], qcol = new int[nq * 4], eCol = new int[cap];
            float[] ePos = new float[cap * 3], pa = new float[BAND_SCRATCH], pb = new float[BAND_SCRATCH], pc = new float[BAND_SCRATCH];
            java.nio.IntBuffer pack = java.nio.ByteBuffer.allocateDirect((nq * 4 + cap) * 16).order(java.nio.ByteOrder.nativeOrder()).asIntBuffer();
            FieldBatch.Task wt = new FieldBatch.Task();
            java.util.concurrent.atomic.AtomicInteger wnext = new java.util.concurrent.atomic.AtomicInteger();
            while ((calls < 3000 || System.nanoTime() - t0 < 3000000000L) && System.nanoTime() - t0 < 20000000000L) {
                Look k = new Look();
                k.r = r.nextFloat();
                k.g = r.nextFloat();
                k.b = r.nextFloat();
                k.op = 0.5F + r.nextFloat() * 2.5F;
                k.time = r.nextFloat() * 3600;
                int mode = calls % 8;
                boolean edge = false;
                if (mode == 2) { // формирование
                    k.form = r.nextFloat() * (s.emMax + 0.6F);
                    k.sForm = 1.3F;
                    edge = true;
                } else if (mode == 3) { // волны деструктора (и полосой)
                    k.diss = r.nextFloat() * s.emMax * 1.04F;
                    k.waveMode = false; // как HoldField: фронт по пути от излучателей
                    k.soft = 0.36F;
                    k.band = r.nextBoolean() ? 2.5F : 0;
                    k.gain = 0.5F / 0.9F;
                    k.stripe = 1.4F;
                    k.sDiss = 0.9F;
                    k.wav = 1.4F;
                    edge = true;
                } else if (mode == 4) { // срыв и затягивание
                    k.diss = r.nextFloat() * s.emMax * 1.02F;
                    k.tearMode = true;
                    if (r.nextBoolean()) {
                        k.form = r.nextFloat() * s.emMax;
                        k.fglow = r.nextFloat();
                        k.sForm = 1.3F * k.fglow;
                    }
                    k.trem = r.nextBoolean() ? r.nextFloat() : 0;
                    k.sDiss = 1.3F;
                    edge = true;
                } else if (mode == 5) { // отпускание
                    k.diss = r.nextFloat() * (s.emMax + 0.6F);
                    k.soft = 1;
                    k.sDiss = 0.4F;
                    k.sWInv = 1 / 0.9F;
                    edge = true;
                } else if (mode == 6) { // срыв деструктора без питания
                    k.cut = r.nextFloat() * s.emMax * 1.04F;
                    k.diss = r.nextBoolean() ? r.nextFloat() * s.emMax : -1;
                    k.tearMode = true;
                    k.band = r.nextBoolean() ? 2.5F : 0;
                    k.bandCut = true;
                    k.fglow = r.nextFloat();
                    k.sForm = 1.8F * k.fglow;
                    k.sDiss = k.diss < 0 ? 0 : 1.8F;
                    k.trem = r.nextBoolean() ? r.nextFloat() : 0;
                    edge = true;
                }
                if (mode == 1 || mode == 5 || r.nextInt(4) == 0) { // рябь
                    int n = 1 + r.nextInt(72);
                    for (int i = 0; i < n; i++) {
                        int v = r.nextInt(nv);
                        hits[i * HIT] = s.pos[v * 3];
                        hits[i * HIT + 1] = s.pos[v * 3 + 1];
                        hits[i * HIT + 2] = s.pos[v * 3 + 2];
                        hits[i * HIT + 3] = k.time - r.nextFloat();
                        hits[i * HIT + 4] = i % 3 == 0 ? 1 : 0;
                    }
                    s.ripple(hits, n, k.time, rip);
                    k.rip = rip;
                }
                k.disp = edge || k.rip != null || r.nextBoolean() ? disp : null;
                k.lens = mode == 7 || r.nextBoolean() ? lens : null;
                float cx = (r.nextFloat() - 0.5F) * 300, cy = (r.nextFloat() - 0.3F) * 120, cz = (r.nextFloat() - 0.5F) * 300;
                int i0 = r.nextInt(4) == 0 ? r.nextInt(nv) : 0;
                if (edge) {
                    s.shade(k, cx, cy, cz, out, sd, glow, i0, nv);
                    s.shade(k, cx, cy, cz, out, sd, glow, 0, i0);
                    for (int i = 0; i < nv; i++) {
                        float h = disp[i];
                        at[i * 3] = s.pos[i * 3] + s.nor[i * 3] * h;
                        at[i * 3 + 1] = s.pos[i * 3 + 1] + s.nor[i * 3 + 1] * h;
                        at[i * 3 + 2] = s.pos[i * 3 + 2] + s.nor[i * 3 + 2] * h;
                    }
                    float w = 0.12F + k.soft * 0.5F;
                    s.bandsBegin(w, k.stripe, k.time, k.band, 1 + calls % 3);
                    int ne = s.bandsRange(at, sd, out, glow, qcol, ePos, eCol, w, k.stripe, k.band, 1 + calls % 3, 0, nq, 0, cap, pa, pb, pc);
                    int body = s.packBody(at, qcol, 0, nq, pack, 0);
                    if (body != litQuads(qcol, 0, nq) * 4) {
                        throw new IllegalStateException("visible faces: counted and written differ");
                    }
                    packEdge(ePos, eCol, 0, ne < 0 ? -1 - ne : ne, pack, body);
                    if (calls % 3 == 0) { // та же машина целиком одним вызовом (расчёт пачкой, FieldBatch): прогреть и его
                        wt.shell = s;
                        wt.k = k;
                        wt.camX = cx;
                        wt.camY = cy;
                        wt.camZ = cz;
                        wt.wave = calls % 12 != 0;
                        wt.passes = 1 + calls % 3;
                        wnext.set(0);
                        FieldBatch.compute(wt, pack, wnext, nq * 4 + cap);
                    }
                } else {
                    s.shade(k, cx, cy, cz, out, null, null, i0, nv);
                    s.shade(k, cx, cy, cz, out, null, null, 0, i0);
                    s.packAll(s.pos, out, 0, nq, pack);
                }
                calls++;
            }
            warmNote = String.format(java.util.Locale.ROOT, "done: %d passes in %.1f s", calls, (System.nanoTime() - t0) / 1e9);
        } catch (Throwable t) {
            warmNote = "failed after " + calls + " passes: " + t;
        }
        warmDone = true;
    }

    // --- рябь: кольца от точек, где поле прошивают лучи и частицы материи ---

    /** Жизнь кольца от луча и от частицы, с (раскадровка: HIT_LIFE 0,9 и 0,7). */
    static final float BEAM_LIFE = 0.9F, PART_LIFE = 0.7F;
    /** Одна запись удара: x, y, z, время начала (с), вид (0 — луч, 1 — частица). */
    static final int HIT = 5;
    private static final float GRID = 2;
    private float gx0, gy0, gz0;
    private int gnx, gny, gnz;
    private int[] cellStart, cellVert;

    private void grid() {
        float x1 = -1e9F, y1 = -1e9F, z1 = -1e9F;
        gx0 = gy0 = gz0 = 1e9F;
        for (int i = 0; i < nv; i++) {
            gx0 = Math.min(gx0, pos[i * 3]);
            gy0 = Math.min(gy0, pos[i * 3 + 1]);
            gz0 = Math.min(gz0, pos[i * 3 + 2]);
            x1 = Math.max(x1, pos[i * 3]);
            y1 = Math.max(y1, pos[i * 3 + 1]);
            z1 = Math.max(z1, pos[i * 3 + 2]);
        }
        gnx = (int) ((x1 - gx0) / GRID) + 1;
        gny = (int) ((y1 - gy0) / GRID) + 1;
        gnz = (int) ((z1 - gz0) / GRID) + 1;
        int[] cnt = new int[gnx * gny * gnz + 1], cell = new int[nv];
        for (int i = 0; i < nv; i++) {
            cell[i] = ((int) ((pos[i * 3 + 1] - gy0) / GRID) * gnz + (int) ((pos[i * 3 + 2] - gz0) / GRID)) * gnx + (int) ((pos[i * 3] - gx0) / GRID);
            cnt[cell[i] + 1]++;
        }
        for (int c = 0; c < cnt.length - 1; c++) {
            cnt[c + 1] += cnt[c];
        }
        cellStart = cnt.clone();
        cellVert = new int[nv];
        for (int i = 0; i < nv; i++) {
            cellVert[cnt[cell[i]]++] = i;
        }
    }

    /**
     * Сила ряби в вершинах (out, до мягкого ограничения) от n ударов hits в момент now — формула ripple() раскадровки:
     * кольцо расходится от точки удара (луч: 5,5 px/с, частица: 3,2 px/с, меньше и слабее) и вспышка в самой точке.
     * Вершины берутся из сетки клеток 2 px только у кольца и точки, а не все подряд. Возвращает число затронутых вершин.
     */
    int ripple(float[] hits, int n, float now, float[] out) {
        rippleBegin(hits, n, now, out);
        return rippleRange(out, 0, gny);
    }

    /** Удары этого вызова, готовые к счёту по слоям клеток (rippleBegin): по RP чисел и RC номеров клеток на удар. */
    private static final int RP = 12, RC = 6;
    private final float[] rp = new float[72 * RP];
    private final int[] rc = new int[72 * RC];
    private int rn;

    /** Сколько слоёв клеток по высоте: участки для rippleRange. */
    int rippleLayers() {
        if (cellStart == null) {
            grid();
        }
        return gny;
    }

    /**
     * Начало счёта ряби: out обнуляется, по каждому живому удару считаются числа кольца и вспышки и клетки, которых он
     * достаёт. Дальше — rippleRange по слоям клеток (слои друг от друга не зависят: вершина лежит в одной клетке).
     */
    void rippleBegin(float[] hits, int n, float now, float[] out) {
        if (cellStart == null) {
            grid();
        }
        java.util.Arrays.fill(out, 0, nv, 0);
        int m = hitParams(hits, n, now, rp);
        for (int h = 0; h < m; h++) {
            int o = h * RP, c = h * RC;
            float hx = rp[o], hy = rp[o + 1], hz = rp[o + 2], reach = rp[o + 7];
            rc[c] = Math.max(0, (int) ((hx - reach - gx0) / GRID));
            rc[c + 1] = Math.min(gnx - 1, (int) ((hx + reach - gx0) / GRID));
            rc[c + 2] = Math.max(0, (int) ((hy - reach - gy0) / GRID));
            rc[c + 3] = Math.min(gny - 1, (int) ((hy + reach - gy0) / GRID));
            rc[c + 4] = Math.max(0, (int) ((hz - reach - gz0) / GRID));
            rc[c + 5] = Math.min(gnz - 1, (int) ((hz + reach - gz0) / GRID));
        }
        rn = m;
    }

    /** Столько чисел на удар кладёт hitParams, не больше стольких ударов. */
    static final int HIT_PARAMS = RP, HIT_MAX = 72;

    /**
     * Числа колец и вспышек живых ударов в момент now — по HIT_PARAMS на удар в rp: место x, y, z; радиус кольца; сила
     * кольца; сила вспышки; радиус вспышки; дальний и ближний край кольца; 1/ширина² кольца; 1/ширина вспышки. Одна
     * формула и для счёта на процессоре (rippleBegin), и для видеокарты (FieldGpu). Возвращает число ударов.
     */
    static int hitParams(float[] hits, int n, float now, float[] rp) {
        int m = 0;
        for (int h = 0; h < n && m < HIT_MAX; h++) {
            float hx = hits[h * HIT], hy = hits[h * HIT + 1], hz = hits[h * HIT + 2], a = now - hits[h * HIT + 3];
            boolean part = hits[h * HIT + 4] > 0.5F;
            float life = part ? PART_LIFE : BEAM_LIFE;
            if (a < 0 || a >= life) {
                continue;
            }
            float rr = part ? 0.1F + a * 3.2F : 0.25F + a * 5.5F, w = part ? 0.25F : 0.35F, w2 = w * w;
            float ring = (float) Math.pow(1 - a / life, 1.6) * (part ? 0.55F : 0.6F);
            if (ring < 0.05F) { // кольцо на излёте: самое большое и уже невидимое (вклад в цвет меньше 1/100)
                continue;
            }
            float core = (float) Math.exp(-a * (part ? 8 : 5)) * (part ? 0.7F : 0.55F), cw = part ? 0.08F : 0.18F;
            float coreR = core > 0.02F ? (float) Math.sqrt(cw * 4) : 0, reach = rr + 1.7F * w;
            float lo = Math.max(0, rr - 1.7F * w);
            int o = m * RP;
            rp[o] = hx;
            rp[o + 1] = hy;
            rp[o + 2] = hz;
            rp[o + 3] = rr;
            rp[o + 4] = ring;
            rp[o + 5] = core;
            rp[o + 6] = coreR;
            rp[o + 7] = reach;
            rp[o + 8] = lo;
            rp[o + 9] = 1 / w2;
            rp[o + 10] = 1 / cw;
            m++;
        }
        return m;
    }

    /** Рябь в вершинах слоёв клеток с y0 по y1 (не включая) после rippleBegin; возвращает число затронутых вершин. */
    int rippleRange(float[] out, int y0, int y1) {
        int touched = 0;
        for (int h = 0; h < rn; h++) {
            int o = h * RP, q = h * RC;
            float hx = rp[o], hy = rp[o + 1], hz = rp[o + 2], rr = rp[o + 3], ring = rp[o + 4], core = rp[o + 5], coreR = rp[o + 6], reach = rp[o + 7], lo = rp[o + 8];
            float lo2 = lo * lo, hi2 = reach * reach, core2 = coreR * coreR, iw2 = rp[o + 9], icw = rp[o + 10];
            int cx0 = rc[q], cx1 = rc[q + 1], cy0 = Math.max(rc[q + 2], y0), cy1 = Math.min(rc[q + 3], y1 - 1), cz0 = rc[q + 4], cz1 = rc[q + 5];
            for (int cy = cy0; cy <= cy1; cy++) {
                for (int cz = cz0; cz <= cz1; cz++) {
                    for (int cx = cx0; cx <= cx1; cx++) {
                        // клетка целиком внутри кольца или снаружи — мимо
                        float mx = gx0 + (cx + 0.5F) * GRID - hx, my = gy0 + (cy + 0.5F) * GRID - hy, mz = gz0 + (cz + 0.5F) * GRID - hz;
                        float md = (float) Math.sqrt(mx * mx + my * my + mz * mz), half = GRID * 0.867F;
                        if (md - half > reach || md + half < lo && md - half > coreR) {
                            continue;
                        }
                        int c = (cy * gnz + cz) * gnx + cx;
                        for (int k = cellStart[c]; k < cellStart[c + 1]; k++) {
                            int v = cellVert[k];
                            float dx = pos[v * 3] - hx, dy = pos[v * 3 + 1] - hy, dz = pos[v * 3 + 2] - hz, d2 = dx * dx + dy * dy + dz * dz;
                            float add = 0;
                            if (d2 >= lo2 && d2 <= hi2) {
                                float e = (float) Math.sqrt(d2) - rr;
                                add = expNeg(e * e * iw2) * ring;
                            }
                            if (d2 < core2) {
                                add += expNeg(d2 * icw) * core;
                            }
                            if (add > 0.004F) {
                                if (out[v] == 0) {
                                    touched++;
                                }
                                out[v] += add;
                            }
                        }
                    }
                }
            }
        }
        return touched;
    }

    private static final float[] EXP = new float[257];

    static {
        for (int i = 0; i < EXP.length; i++) {
            EXP[i] = (float) Math.exp(-i / 64.0);
        }
    }

    /** exp(−x) для x от 0 до 4 по таблице (шаг 1/64, между узлами — прямая); дальше — ноль. */
    private static float expNeg(float x) {
        if (x >= 4) {
            return 0;
        }
        float f = x * 64;
        int i = (int) f;
        return EXP[i] + (EXP[i + 1] - EXP[i]) * (f - i);
    }

    /** Точка, где отрезок от a к b входит в поле (в out), или false — не входит. Координаты оболочки. */
    boolean entry(float ax, float ay, float az, float bx, float by, float bz, float[] out) {
        if (sdf(ax, ay, az) < 0) {
            return false;
        }
        float t0 = 0;
        for (int i = 1; i <= 24; i++) {
            float t = i / 24F;
            if (sdf(ax + (bx - ax) * t, ay + (by - ay) * t, az + (bz - az) * t) < 0) {
                float lo = t0, hi = t;
                for (int k = 0; k < 6; k++) {
                    float m = (lo + hi) * 0.5F;
                    if (sdf(ax + (bx - ax) * m, ay + (by - ay) * m, az + (bz - az) * m) < 0) {
                        hi = m;
                    } else {
                        lo = m;
                    }
                }
                out[0] = ax + (bx - ax) * hi;
                out[1] = ay + (by - ay) * hi;
                out[2] = az + (bz - az) * hi;
                return true;
            }
            t0 = t;
        }
        return false;
    }
}
