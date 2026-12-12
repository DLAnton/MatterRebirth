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

    /** Расстояние до оболочки (минус — внутри) в точке модели; b — коробки {x0, y0, z0, x1, y1, z1} в px модели машины. */
    static float sdf(float[][] b, float x, float y, float z) {
        float d = 1e9F;
        for (float[] o : b) {
            float hx = (o[3] - o[0]) / 2, hy = (o[4] - o[1]) / 2, hz = (o[5] - o[2]) / 2;
            float cx = x - (o[0] + o[3]) / 2, cy = y - (o[1] + o[4]) / 2, cz = z - (o[2] + o[5]) / 2;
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
    static FieldShell build(float[][] clonePx, float scale) {
        long t0 = System.nanoTime();
        float[][] b = new float[clonePx.length][6];
        float x0 = 1e9F, y0 = 1e9F, z0 = 1e9F, x1 = -1e9F, y1 = -1e9F, z1 = -1e9F;
        for (int i = 0; i < b.length; i++) {
            for (int k = 0; k < 6; k++) {
                b[i][k] = clonePx[i][k] * scale;
            }
            x0 = Math.min(x0, b[i][0]);
            y0 = Math.min(y0, b[i][1]);
            z0 = Math.min(z0, b[i][2]);
            x1 = Math.max(x1, b[i][3]);
            y1 = Math.max(y1, b[i][4]);
            z1 = Math.max(z1, b[i][5]);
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
        // 5н-13, «рваный фронт»: порог срыва = 0,7·близость к поясу + 0,25·крупный шум + 0,05·мелкий шум
        float[] tear = new float[nv];
        for (int i = 0; i < nv; i++) {
            float x = pos[i * 3], y = pos[i * 3 + 1], z = pos[i * 3 + 2];
            tear[i] = emMax * (0.7F * (1 - em[i] / emMax) + 0.25F * noise(x * 0.45F, y * 0.45F, z * 0.45F) + 0.05F * noise(x * 2.1F, y * 2.1F, z * 2.1F));
        }
        FieldShell s = new FieldShell(b, pos, nor, em, tear, quads, emMax);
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

    // --- цвет по вершинам ---

    /** Вид поля в кадре: цвет состояния, сила, время (с), кромка формирования, кромка срыва/отпускания. */
    static final class Look {
        float r, g, b, op, time;
        /** Формирование: видна часть с путём от излучателей меньше form; минус — всё. Яркость кромки fglow. */
        float form = -1, fglow = 1;
        /** Срыв (tearMode: порог «рваный фронт») или отпускание (путь от излучателей): скрыта часть с порогом меньше diss; минус — нет. */
        float diss = -1, soft;
        boolean tearMode;
    }

    private static final float[] COS = new float[1024];

    static {
        for (int i = 0; i < COS.length; i++) {
            COS[i] = (float) Math.cos(i * 2 * Math.PI / COS.length);
        }
    }

    private static float cosTurns(float t) {
        return COS[(int) ((t - (float) Math.floor(t)) * 1024) & 1023];
    }

    /**
     * Цвет вершин в out (0xAABBGGRR для BufferBuilder на little-endian — вызывающий кладёт как есть; 0 — вершина не
     * видна). Камера — в координатах оболочки. Возвращает число видимых вершин.
     */
    int shade(Look k, float camX, float camY, float camZ, int[] out) {
        return shade(k, camX, camY, camZ, out, null);
    }

    /**
     * То же, но с расстоянием до кромки в sd (минус — за кромкой, скрыто): цвет считается и у скрытых вершин рядом с
     * кромкой, чтобы {@link #cut} провёл край внутри грани, а не по вершинам.
     */
    int shade(Look k, float camX, float camY, float camZ, int[] out, float[] sd) {
        int seen = 0;
        float form = k.form, diss = k.diss, t = k.time;
        float edge = 0.12F + k.soft * 0.5F, dissGain = 1 - k.soft * 0.6F;
        for (int i = 0; i < nv; i++) {
            float dd = 0, fd = 0, d = 1e9F;
            if (diss >= 0) {
                dd = (k.tearMode ? tear[i] : em[i]) - diss;
                d = dd;
            }
            if (form >= 0) {
                fd = form - em[i];
                d = Math.min(d, fd);
            }
            if (sd != null) {
                sd[i] = d;
            }
            if (d < 0 && (sd == null || d < -1.5F)) {
                out[i] = 0;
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
            float glow = 0;
            if (diss >= 0 && dd * dd < edge * 6) {
                glow += (float) Math.exp(-dd * dd / edge) * dissGain;
            }
            if (form >= 0 && fd * fd < 0.72F) {
                glow += (float) Math.exp(-fd * fd / 0.12F) * k.fglow;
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

    // --- кромка внутри грани ---

    /** Цвет линии по самой кромке (состояние поля, чуть к белому), сила gain. */
    static int edgeColor(Look k, float gain) {
        float m = k.op * gain * (k.diss >= 0 ? 1 - k.soft * 0.6F : k.fglow) * 255;
        int r = (int) ((k.r * 0.9F + 0.25F) * m), g = (int) ((k.g * 0.9F + 0.25F) * m), b = (int) ((k.b * 0.9F + 0.25F) * m);
        return 0xFF000000 | Math.min(255, b) << 16 | Math.min(255, g) << 8 | Math.min(255, r);
    }

    private static int mix(int a, int b, float t, int add) {
        int r = (int) ((a & 255) + ((b & 255) - (a & 255)) * t) + (add & 255);
        int g = (int) ((a >> 8 & 255) + ((b >> 8 & 255) - (a >> 8 & 255)) * t) + (add >> 8 & 255);
        int bl = (int) ((a >> 16 & 255) + ((b >> 16 & 255) - (a >> 16 & 255)) * t) + (add >> 16 & 255);
        return 0xFF000000 | Math.min(255, bl) << 16 | Math.min(255, g) << 8 | Math.min(255, r);
    }

    private final float[] cp = new float[6 * 3], cf = new float[4 * 3];
    private final int[] cc = new int[6], ci = new int[4];
    private final boolean[] cExit = new boolean[4];

    /**
     * Раскладывает цвета вершин по граням (qcol, по 4 на грань) и режет грани, через которые идёт кромка (sd меняет
     * знак): видимая часть грани и светящаяся бахрома шириной feather за кромкой (гаснет к нулю) пишутся в ePos/eCol
     * четырёхугольниками. Так край поля идёт с точностью до пикселя, а не по вершинам сетки. Возвращает число вершин
     * в ePos/eCol.
     */
    int cut(float[] sd, int[] vcol, int[] qcol, float[] ePos, int[] eCol, int edgeCol, float feather) {
        int n = 0, cap = eCol.length - 16;
        for (int q = 0; q < quads.length; q += 4) {
            int neg = 0;
            for (int j = 0; j < 4; j++) {
                if (sd[quads[q + j]] < 0) {
                    neg++;
                }
            }
            if (neg == 0) {
                for (int j = 0; j < 4; j++) {
                    qcol[q + j] = vcol[quads[q + j]];
                }
                continue;
            }
            qcol[q] = qcol[q + 1] = qcol[q + 2] = qcol[q + 3] = 0;
            if (neg == 4 || n > cap) {
                continue;
            }
            int np = 0, nc = 0;
            for (int j = 0; j < 4; j++) {
                int a = quads[q + j], b = quads[q + (j + 1 & 3)];
                float sa = sd[a], sb = sd[b];
                if (sa >= 0) {
                    cp[np * 3] = pos[a * 3];
                    cp[np * 3 + 1] = pos[a * 3 + 1];
                    cp[np * 3 + 2] = pos[a * 3 + 2];
                    cc[np++] = vcol[a];
                }
                if (sa >= 0 != sb >= 0) {
                    float t = sa / (sa - sb);
                    float ax = pos[a * 3], ay = pos[a * 3 + 1], az = pos[a * 3 + 2];
                    float dx = pos[b * 3] - ax, dy = pos[b * 3 + 1] - ay, dz = pos[b * 3 + 2] - az;
                    float x = ax + dx * t, y = ay + dy * t, z = az + dz * t;
                    cp[np * 3] = x;
                    cp[np * 3 + 1] = y;
                    cp[np * 3 + 2] = z;
                    cc[np] = mix(vcol[a], vcol[b], t, edgeCol);
                    // бахрома уходит в скрытую сторону вдоль ребра грани
                    float l = feather / (float) Math.sqrt(dx * dx + dy * dy + dz * dz + 1e-12F) * (sa >= 0 ? 1 : -1);
                    cf[nc * 3] = x + dx * l;
                    cf[nc * 3 + 1] = y + dy * l;
                    cf[nc * 3 + 2] = z + dz * l;
                    ci[nc] = np;
                    cExit[nc++] = sa >= 0;
                    np++;
                }
            }
            for (int i = 1; i < np - 1; i += 2) {
                n = put(ePos, eCol, n, 0);
                n = put(ePos, eCol, n, i);
                n = put(ePos, eCol, n, i + 1);
                n = put(ePos, eCol, n, Math.min(i + 2, np - 1));
            }
            for (int c = 0; c < nc; c++) {
                if (!cExit[c]) {
                    continue;
                }
                int e = (c + 1) % nc; // за выходом из видимой части идёт вход: между ними отрезок кромки
                n = put(ePos, eCol, n, ci[c]);
                n = put(ePos, eCol, n, ci[e]);
                ePos[n * 3] = cf[e * 3];
                ePos[n * 3 + 1] = cf[e * 3 + 1];
                ePos[n * 3 + 2] = cf[e * 3 + 2];
                eCol[n++] = 0xFF000000;
                ePos[n * 3] = cf[c * 3];
                ePos[n * 3 + 1] = cf[c * 3 + 1];
                ePos[n * 3 + 2] = cf[c * 3 + 2];
                eCol[n++] = 0xFF000000;
            }
        }
        return n;
    }

    private int put(float[] ePos, int[] eCol, int n, int i) {
        ePos[n * 3] = cp[i * 3];
        ePos[n * 3 + 1] = cp[i * 3 + 1];
        ePos[n * 3 + 2] = cp[i * 3 + 2];
        eCol[n] = cc[i];
        return n + 1;
    }
}
