package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.math.MathHelper;
import org.lwjgl.opengl.GL11;

/**
 * Голограмма-чертёж и вспышка рождения (раскадровка «Рождение клона» v28; Антон 29.11: голограмма — да, максимально
 * ненавязчивая; 30.11: вспышка — светом в камере). Рисует отрисовщик машины в непрозрачном проходе, в координатах модели
 * (1/16 блока, лицо — z = 0), после ореола колец: без текстуры и освещения, свет 240, отбор граней выключен. Стекло и UU
 * ложатся поверх, как на клона. В проход теней шейдера не рисуется.
 */
final class BirthEffects {

    private BirthEffects() {
    }

    /** Цвет роста (кольца «рост», раскадровка holoMat 5fd8dc): пока цвет колец ещё не известен (машина без питания). */
    private static final int GROW_RGB = 0x5FD8DC;
    /** На паузе (кольца белые) голограмма бледнее: белый со светом заметнее бирюзового. */
    private static final float IDLE_DIM = 0.6F;
    /** Цвет текущей голограммы (r, g, b), задаёт hologram — рисуется в одном потоке. */
    private static float cr, cg, cb;
    /**
     * Непрозрачность контура при полной видимости, складывается со светом (раскадровка: 0,16; Антон 30.11 после /mrtest:
     * «тоньше и ярче», очень плохо различима — 0,45 при вдвое тоньших линиях; затем «рамку не такой яркой» — 0,3).
     */
    private static final float HOLO_ALPHA = 0.3F;
    /** Контур — на столько пикселей клона шире коробок скина с каждой стороны (раскадровка: +0,5 на ребро коробки). */
    private static final float HOLO_PAD = CloneRenderer.HOLO_PAD;
    /**
     * 5м, сетчатая волна (Антон 30.11: «расходящаяся сетчатая волна по фактической волне роста стадии»): сетка на гранях
     * контура светится полосой за фронтом печати — GRID_BAND ключей волны (из 256) позади, GRID_LEAD впереди; по полосе
     * от начала стадии к фронту бегут волны длиной GRID_RIPPLE ключей за GRID_RIPPLE_TICKS тиков. Ярче контура в
     * GRID_GAIN раз на пике. Дальше detailDistance сетки нет, только контур.
     */
    private static final float GRID_BAND = 28, GRID_LEAD = 3, GRID_RIPPLE = 7, GRID_RIPPLE_TICKS = 16, GRID_GAIN = 3F;
    /**
     * Толщина линий сетки, пиксели клона: тоньше контура (шаг сетки — 1 пиксель; Антон 30.11: тоньше — было 0,08, потом
     * «сетку более выраженной» — ярче, пик 0,9 при контуре 0,3, толщина та же).
     */
    private static final float GRID_W = 0.04F;
    /** Яркость концов отрезков сетки текущего кадра (поток отрисовки). */
    private static float[] gridAlpha = new float[0];
    /**
     * Толщина линии контура, пиксели клона: две скрещённые полоски вдоль ребра (линии GL с шейдерами ненадёжны); Антон
     * 30.11: тоньше — было 0,15.
     */
    private static final float HOLO_W = 0.07F;

    // --- вид «Голограмма» с поведением поля (5н-10) ---

    /**
     * Сетка у кромки поля ярче контура во столько раз (раскадровка drawHoloThrough: контур ×0,32, сетка у кромки ×0,42);
     * сетка у фронта печати — прежняя (GRID_GAIN).
     */
    private static final float GRID_EDGE = 0.42F / 0.32F;
    /** Шаг точек контура вдоль ребра, пиксели клона: кромки формирования и срыва идут по контуру, а не по углам. */
    private static final float CONTOUR_STEP = 0.5F;

    /**
     * Контур одной модели (обычной, тонкой): точки вдоль рёбер шести коробок через CONTOUR_STEP (p — x, y, z), на каждый
     * кусок ребра две скрещённые полоски (pos — их вершины, ref — номер точки каждой вершины); col — цвета этого кадра.
     */
    private static final class Contour {
        float[] p;
        int[] ref, ci;
        java.nio.ByteBuffer pos, col;
        java.nio.IntBuffer colI;
        int verts;
    }

    private static final Contour[] CONTOUR = new Contour[4];
    /** [slim] концы отрезков сетки в позе погибшего (по 6 чисел на отрезок). */
    private static final float[][] GRID_DEAD = new float[2][];

    /**
     * Точка части part в позе погибшего (он обмяк): матрица части CloneDissolve.slumpMatrix по столбцам, фигура сдвинута
     * назад на DEAD_SHIFT — как у оболочки объёмного поля (FieldShell.build). dir — повернуть направление, без сдвига.
     */
    private static void posed(int part, float x, float y, float z, boolean dir, float[] out, int o) {
        float[] a = CloneDissolve.slumpMatrix(part);
        out[o] = a[0] * x + a[4] * y + a[8] * z + (dir ? 0 : a[12]);
        out[o + 1] = a[1] * x + a[5] * y + a[9] * z + (dir ? 0 : a[13]);
        out[o + 2] = a[2] * x + a[6] * y + a[10] * z + (dir ? 0 : a[14] - CloneRenderer.DEAD_SHIFT);
    }

    private static float[] gridDead(boolean slim) {
        float[] d = GRID_DEAD[slim ? 1 : 0];
        if (d == null) {
            float[] g = CloneRenderer.holoGrid(slim);
            d = new float[g.length / 7 * 6];
            for (int i = 0, o = 0; i < g.length; i += 7, o += 6) {
                int part = (int) g[i + 6] >> 2;
                posed(part, g[i], g[i + 1], g[i + 2], false, d, o);
                posed(part, g[i + 3], g[i + 4], g[i + 5], false, d, o + 3);
            }
            GRID_DEAD[slim ? 1 : 0] = d;
        }
        return d;
    }

    /** Контур модели: обычной или тонкой, стоящей или в позе погибшего (dead). Только в потоке отрисовки. */
    private static Contour contour(boolean slim, boolean dead) {
        int variant = (slim ? 1 : 0) + (dead ? 2 : 0);
        Contour m = CONTOUR[variant];
        if (m != null) {
            return m;
        }
        java.util.ArrayList<float[]> pts = new java.util.ArrayList<>();
        java.util.ArrayList<float[]> quads = new java.util.ArrayList<>(); // x, y, z, номер точки
        float h = HOLO_W / 2;
        float[][] boxes = slim ? CloneRenderer.MUSCLE_BOXES_SLIM : CloneRenderer.MUSCLE_BOXES;
        for (int part = 0; part < boxes.length; part++) {
            float[] b = boxes[part];
            float[] lo = {b[0] - HOLO_PAD, b[1] - HOLO_PAD, b[2] - HOLO_PAD}, hi = {b[3] + HOLO_PAD, b[4] + HOLO_PAD, b[5] + HOLO_PAD};
            for (int axis = 0; axis < 3; axis++) {
                int pa = axis == 0 ? 1 : 0, qa = axis == 2 ? 1 : 2; // две другие оси по порядку x, y, z
                for (int c = 0; c < 4; c++) {
                    float pv = (c & 1) == 0 ? lo[pa] : hi[pa], qv = (c & 2) == 0 ? lo[qa] : hi[qa];
                    int n = Math.max(1, (int) Math.ceil((hi[axis] - lo[axis]) / CONTOUR_STEP)), first = pts.size();
                    for (int j = 0; j <= n; j++) {
                        float[] pt = new float[4];
                        pt[3] = part;
                        pt[axis] = lo[axis] + (hi[axis] - lo[axis]) * j / n;
                        pt[pa] = pv;
                        pt[qa] = qv;
                        pts.add(pt);
                    }
                    for (int j = 0; j < n; j++) {
                        for (int k = 0; k < 2; k++) { // две скрещённые полоски вдоль ребра (линии GL с шейдерами ненадёжны)
                            float dp = k == 0 ? h : 0, dq = k == 0 ? 0 : h;
                            for (int e = 0; e < 4; e++) { // начало −, конец −, конец +, начало +
                                int at = first + j + (e == 1 || e == 2 ? 1 : 0);
                                float sg = e < 2 ? -1 : 1;
                                float[] v = pts.get(at).clone(), o = new float[4];
                                v[pa] += sg * dp;
                                v[qa] += sg * dq;
                                if (dead) {
                                    posed(part, v[0], v[1], v[2], false, o, 0);
                                } else {
                                    System.arraycopy(v, 0, o, 0, 3);
                                }
                                o[3] = at;
                                quads.add(o);
                            }
                        }
                    }
                }
            }
        }
        m = new Contour();
        m.p = new float[pts.size() * 3];
        for (int i = 0; i < pts.size(); i++) {
            float[] pt = pts.get(i);
            if (dead) {
                posed((int) pt[3], pt[0], pt[1], pt[2], false, m.p, i * 3);
            } else {
                System.arraycopy(pt, 0, m.p, i * 3, 3);
            }
        }
        m.verts = quads.size();
        m.ref = new int[m.verts];
        m.ci = new int[m.verts];
        m.pos = org.lwjgl.BufferUtils.createByteBuffer(m.verts * 12);
        java.nio.FloatBuffer pf = m.pos.asFloatBuffer();
        for (int i = 0; i < m.verts; i++) {
            float[] o = quads.get(i);
            pf.put(o, 0, 3);
            m.ref[i] = (int) o[3];
        }
        m.col = org.lwjgl.BufferUtils.createByteBuffer(m.verts * 4);
        m.colI = m.col.asIntBuffer();
        return CONTOUR[variant] = m;
    }

    /** Яркость точек контура этого кадра (поток отрисовки). */
    private static float[] contourW = new float[0];
    /**
     * Поле этого кадра для vis (раскадровка drawHoloThrough): hMode — 0 держит, 1 формирование, 3 отпускание, 4 срыв и
     * затягивание, 5 волны деструктора; hQ — докуда дошла кромка; hBand — яркость кромки; hBase — мерцание срыва; hFqm —
     * докуда поле успело сформироваться; hOm — пройденное волнами деструктора (остаётся открытым); hBo — поля вокруг тела
     * нет, видна только волна; hT — секунды; hPhase — фаза переливов контура.
     */
    private static int hMode;
    private static float hQ, hBand, hBase, hFqm, hOm, hT, hPhase;
    private static boolean hBo;
    static long dbgNs;
    static int dbgFrames, dbgGridSegs;

    private static float sat(float v) {
        return v < 0 ? 0 : v > 1 ? 1 : v;
    }

    private static float smooth(float v) {
        v = sat(v);
        return v * v * (3 - 2 * v);
    }

    /** exp(−v²); дальше трёх ширин — ноль. */
    private static float bell(float v) {
        return v > 3 || v < -3 ? 0 : (float) Math.exp(-v * v);
    }

    /**
     * Яркость поля в точке (x, yl, z — пиксели клона, yl от ступней): доля от излучателей к поясу ue (0 у макушки и
     * ступней, 1 на поясе) против кромки состояния. Контур (grid = false): поле ×мерцание ×перелив по номеру точки v +
     * свечение кромки. Сетка (grid = true): только свечение кромки и бегущие полосы перед фронтом деструктора.
     */
    private static float vis(float x, float yl, float z, boolean grid, int v) {
        float ue = Math.min(sat(yl / 16), sat((32 - yl) / 16)), k = 1, e = 0;
        if (hMode == 1) { // формирование: от излучателей к поясу
            k = smooth((hQ - ue) / 0.06F + 0.5F);
            e = bell((ue - hQ) / 0.07F);
        } else if (hMode == 3) { // отпускание: от излучателей
            k = smooth((ue - hQ) / 0.08F + 0.5F);
        } else if (hMode == 4 && hQ > 0) { // срыв рваным фронтом: от пояса, у излучателей позже
            float lo = 0.7F * (1 - ue) - hQ; // порог рваного фронта минус кромка лежит в [lo, lo + 0,3]
            if (lo + 0.3F < -0.2F) {
                k = 0;
            } else if (lo <= 0.2F) {
                float d = lo + 0.25F * FieldShell.noise(x * 0.3F + 3, yl * 0.3F, z * 0.3F + 7) + 0.05F * FieldShell.noise(x * 1.5F, yl * 1.5F, z * 1.5F);
                k = smooth(d / 0.05F + 0.5F);
                e = bell(d / 0.06F);
            }
        } else if (hMode == 5) { // волны деструктора: от излучателей к поясу, перед фронтом бегут полосы
            float d = ue - hQ;
            k = smooth(d / 0.06F + 0.5F);
            e = bell(d / 0.07F);
            if (d > 0 && !grid) {
                float ex = (float) Math.exp(-d / 0.25F), sw = 0.5F + 0.5F * MathHelper.sin(d * 60 - hT * 14);
                k *= 0.55F + 0.45F * sw * sw * ex + 0.45F * (1 - ex);
            }
        }
        float ff = hFqm < 1 ? smooth((hFqm - ue) / 0.06F + 0.5F) : 1, fo = hOm > 0 ? smooth((ue - hOm) / 0.06F + 0.5F) : 1;
        if (grid) {
            float g = e * hBand * ff * fo;
            if (hMode == 5 && ue > hQ) {
                float sw = 0.5F + 0.5F * MathHelper.sin((ue - hQ) * 60 - hT * 14);
                g += 1.2F * sw * sw * (float) Math.exp(-(ue - hQ) / 0.12F);
            }
            return g;
        }
        k *= ff * fo;
        if (hBo) {
            float r = ue - (hMode == 5 ? hQ : hOm);
            if (r > 0) {
                k *= (float) Math.exp(-r / 0.12F);
            }
        }
        return k * hBase * (1 + 0.25F * MathHelper.sin(v * 0.37F + hPhase)) + e * hBand;
    }

    /**
     * Вид поля «Голограмма»: контур тела — рёбра шести коробок скина (голова, туловище, руки, ноги; у тонкого скина
     * руки 3 пикселя) там же, где клон, и сетка на их гранях. Поле ведёт себя так же, как объёмное (состояние одно —
     * HoldField.advance): контур формируется от излучателей к поясу, срывается рваным фронтом от пояса, затягивается,
     * отпускает готового клона, волны деструктора идут от излучателей. Сетка НЕ горит фоном по телу (Антон 08.12): она
     * видна полосой у фронта печати (5м) и на кромке формирования, срыва и волн деструктора. Цвет — цвет колец (5л).
     * far — дальше «Дальности подробной отрисовки»: контур без сетки.
     */
    private static boolean arraysBad;

    static void hologram(TileReplicator te, float partialTicks, BlockReplicator.Light light, int ringRgb, boolean far) {
        long t0 = System.nanoTime();
        double now = (te.getWorld().getTotalWorldTime() + (double) partialTicks) / 20;
        HoldField.Field f = HoldField.advance(te, partialTicks, light, ringRgb, false, now);
        boolean shown = f.st != HoldField.OFF;
        if (RenderDebug.on()) {
            RenderDebug.state(te, "hologram grid", !shown ? "off" : far ? "off (beyond detail distance)"
                    : CloneRenderer.holoKeys(te) == null ? "at the field edge only (no print tree for this stage)" : "on, stage " + te.getStage());
        }
        if (!shown) {
            return;
        }
        float age = (float) (now - f.t0);
        float[] z = HoldField.snapOf(f, age);
        float fq = z[0], cq = z[1], rq = z[2];
        hMode = 0;
        hQ = 1;
        hBand = 0;
        hBase = 1;
        hFqm = 1;
        hOm = 0;
        hBo = false;
        hT = (float) (now % 3600);
        hPhase = (float) (now * 8 % (Math.PI * 2)); // раскадровка: wt·0,4 при 20 тиках в секунду
        if (f.destroy) {
            hMode = 5;
            hQ = f.lastPr;
            hBand = 2.4F;
            hBo = f.band;
        } else if (f.st == HoldField.FORM) {
            hMode = 1;
            hQ = fq;
            hBand = 1.6F;
        } else if (f.st == HoldField.COLLAPSE || f.st == HoldField.HEAL) {
            hMode = 4;
            hQ = cq;
            hFqm = fq;
            hBand = 2.2F;
            if (f.st == HoldField.COLLAPSE && f.fresh && age < 0.6F) {
                hBase = 0.55F + 0.45F * MathHelper.sin(hT * 47) * MathHelper.sin(hT * 13.3F + 1);
            }
            if (f.cut >= 0) { // срыв деструктора без питания: пройденное волнами остаётся открытым
                hOm = f.cut;
                hBo = f.cutBand;
            }
        } else if (f.st == HoldField.RELEASE || f.st == HoldField.UNREL) {
            hMode = 3;
            hQ = rq;
            hBand = 0.6F;
        }
        float[] c = te.getHoloColor();
        cr = c[0];
        cg = c[1];
        cb = c[2];
        float a = HOLO_ALPHA * c[3];
        boolean slim = CloneRenderer.slim(te), dead = te.isDecaying() && te.isDead(); // погибший обмяк: контур по его позе, как оболочка объёмного поля
        Contour m = contour(slim, dead);
        int np = m.p.length / 3, rgb = (int) (sat(cb) * 255) << 16 | (int) (sat(cg) * 255) << 8 | (int) (sat(cr) * 255);
        if (contourW.length < np) {
            contourW = new float[np];
        }
        float[] p = m.p, w = contourW;
        for (int i = 0; i < np; i++) {
            w[i] = sat(vis(p[i * 3], p[i * 3 + 1], p[i * 3 + 2], false, i) * a);
        }
        int[] ci = m.ci, ref = m.ref;
        for (int i = 0; i < ci.length; i++) {
            ci[i] = (int) (w[ref[i]] * 255) << 24 | rgb;
        }
        m.colI.clear();
        m.colI.put(ci);
        GlStateManager.pushMatrix();
        GlStateManager.translate(CloneRenderer.CENTER_X, CloneRenderer.feetPx(te, partialTicks), CloneRenderer.CENTER_Z);
        GlStateManager.rotate(180, 0, 1, 0);
        GlStateManager.scale(CloneRenderer.SCALE, CloneRenderer.SCALE, CloneRenderer.SCALE);
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        GlStateManager.disableAlpha();
        // контур — массивами вершин из памяти, как свечение объёмного поля (HoldField): места постоянные, цвета этого кадра
        if (!arraysBad) {
            try {
                net.minecraft.client.renderer.OpenGlHelper.glBindBuffer(net.minecraft.client.renderer.OpenGlHelper.GL_ARRAY_BUFFER, 0);
                m.pos.position(0);
                m.col.position(0);
                GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 12, m.pos);
                GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
                GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 4, m.col);
                GlStateManager.glEnableClientState(GL11.GL_COLOR_ARRAY);
                GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, m.verts);
                RenderDebug.drew();
                GlStateManager.glDisableClientState(GL11.GL_COLOR_ARRAY);
                GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
            } catch (Throwable e) { // как у объёмного поля (HoldField): отказ массивов вершин — контур не рисуется, кадр цел
                arraysBad = true;
                RenderDebug.always(te, "hologram: drawing from vertex arrays failed, the outline is not drawn: " + e);
            }
        }
        GlStateManager.resetColor();
        if (!far) {
            grid(te, partialTicks, a, slim, dead);
        }
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.enableAlpha();
        GlStateManager.depthMask(true);
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.disableBlend();
        GlStateManager.popMatrix();
        dbgNs += System.nanoTime() - t0;
        dbgFrames++;
    }

    /**
     * Сетка: отрезки, у которых хоть один конец светится, яркость концов своя — полоса плавно идёт вдоль отрезка.
     * Светится (1) полоса за фронтом печати — ключи концов по дереву печати, как у вокселей (5м), и (2) кромка поля —
     * формирование, срыв, волны деструктора (vis). a — яркость контура.
     */
    private static void grid(TileReplicator te, float partialTicks, float a, boolean slim, boolean dead) {
        byte[] keys = CloneRenderer.holoKeys(te);
        int top = CloneRenderer.holoTop(te, partialTicks);
        boolean print = keys != null && top >= 0 && !te.isDestroying() && !dead, edge = hMode == 1 || hMode == 4 && hQ > 0 || hMode == 5;
        if (!print && !edge) {
            return;
        }
        float[] g = CloneRenderer.holoGrid(slim), gd = dead ? gridDead(slim) : null;
        int nv = g.length / 7 * 2;
        if (gridAlpha.length < nv) {
            gridAlpha = new float[nv];
        }
        if (print && keys.length < nv) {
            print = false;
        }
        float phase = (te.getWorld().getTotalWorldTime() % 960 + partialTicks) / GRID_RIPPLE_TICKS, peak = a * GRID_GAIN, ea = a * GRID_EDGE;
        for (int v = 0; v < nv; v++) {
            float al = 0;
            if (print) {
                int k = keys[v] & 255;
                float d = top - k;
                if (k < 255 && d >= -GRID_LEAD && d < GRID_BAND) {
                    float env = d < 0 ? 1 + d / GRID_LEAD : (1 - d / GRID_BAND) * (1 - d / GRID_BAND);
                    al = peak * env * (0.55F + 0.45F * MathHelper.cos((d / GRID_RIPPLE + phase) * 6.2831855F));
                }
            }
            if (edge) {
                if (gd != null) {
                    int o = v * 3;
                    al += ea * vis(gd[o], gd[o + 1], gd[o + 2], true, v);
                } else {
                    int o = v / 2 * 7 + (v & 1) * 3;
                    al += ea * vis(g[o], g[o + 1], g[o + 2], true, v);
                }
            }
            gridAlpha[v] = al > 1 ? 1 : al;
        }
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        for (int i = 0, v = 0; i < g.length; i += 7, v += 2) {
            float a0 = gridAlpha[v], a1 = gridAlpha[v + 1];
            if (a0 > 0.003F || a1 > 0.003F) {
                segment(buf, g, i, gd, a0, a1);
                dbgGridSegs++;
            }
        }
        tess.draw();
        RenderDebug.drew();
    }

    private static final float[] SEG = new float[3];

    /**
     * Отрезок сетки g[i..i+6] (вдоль одной оси): одна полоска GRID_W в плоскости грани (сетка лежит на грани, ребром к
     * глазу не встаёт, как рёбра контура), яркость a0 у начала и a1 у конца. gd — концы отрезков в позе погибшего
     * (null — тело стоит): полоска поворачивается вместе со своей частью.
     */
    private static void segment(BufferBuilder buf, float[] g, int i, float[] gd, float a0, float a1) {
        int code = (int) g[i + 6], face = code & 3, axis = g[i] != g[i + 3] ? 0 : g[i + 1] != g[i + 4] ? 1 : 2;
        float h = GRID_W / 2;
        int o = 3 - axis - face; // поперёк отрезка в плоскости грани
        float ox = o == 0 ? h : 0, oy = o == 1 ? h : 0, oz = o == 2 ? h : 0;
        float[] e = g;
        int at = i;
        if (gd != null) {
            posed(code >> 2, ox, oy, oz, true, SEG, 0);
            ox = SEG[0];
            oy = SEG[1];
            oz = SEG[2];
            e = gd;
            at = i / 7 * 6;
        }
        for (int c = 0; c < 4; c++) { // начало −, конец −, конец +, начало +
            int end = c == 1 || c == 2 ? 3 : 0;
            float sgn = c < 2 ? -1 : 1;
            buf.pos(e[at + end] + sgn * ox, e[at + end + 1] + sgn * oy, e[at + end + 2] + sgn * oz).color(cr, cg, cb, end == 0 ? a0 : a1).endVertex();
        }
    }

    // --- вспышка рождения ---

    /** Объём камеры для вспышки, пиксели модели: внутри стёкол (0,5) и задней стенки, от колодца до ниши излучателя. */
    private static final float FX0 = 1, FX1 = 15, FZ0 = 1, FZ1 = 14.5F, FY0 = 2.2F, FYM = 16, FY1 = 29.8F;

    /**
     * Свет в камере (раскадровка: радиальный градиент e9ffff → 5cc8c8, непрозрачность до 0,75): грани объёма камеры,
     * складываются со светом, ярче всего по середине высоты. Клон стоит внутри и тоже заливается светом спереди.
     */
    static void flash(TileReplicator te, float f) {
        if (f <= 0) {
            return;
        }
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        GlStateManager.disableAlpha();
        GlStateManager.shadeModel(GL11.GL_SMOOTH);
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        float mid = 0.6F * f, edge = 0.2F * f;
        // четыре стенки: низ → середина → верх
        float[][] walls = {{FX0, FZ0, FX1, FZ0}, {FX1, FZ0, FX1, FZ1}, {FX1, FZ1, FX0, FZ1}, {FX0, FZ1, FX0, FZ0}};
        for (float[] w : walls) {
            wall(buf, w, FY0, FYM, edge, mid);
            wall(buf, w, FYM, FY1, mid, edge);
        }
        // пол и потолок объёма — тусклее
        for (float y : new float[]{FY0, FY1}) {
            fx(buf, FX0, y, FZ0, edge);
            fx(buf, FX1, y, FZ0, edge);
            fx(buf, FX1, y, FZ1, edge);
            fx(buf, FX0, y, FZ1, edge);
        }
        tess.draw();
        RenderDebug.drew();
        GlStateManager.shadeModel(GL11.GL_FLAT);
        GlStateManager.enableAlpha();
        GlStateManager.depthMask(true);
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.disableBlend();
    }

    private static void wall(BufferBuilder buf, float[] w, float y0, float y1, float a0, float a1) {
        fx(buf, w[0], y0, w[1], a0);
        fx(buf, w[2], y0, w[3], a0);
        fx(buf, w[2], y1, w[3], a1);
        fx(buf, w[0], y1, w[1], a1);
    }

    /** Вершина вспышки: чем ярче, тем белее (e9ffff), тусклые края — бирюзовые (5cc8c8). */
    private static void fx(BufferBuilder buf, float x, float y, float z, float a) {
        float k = Math.min(1, a / 0.6F);
        float r = (0x5C + (0xE9 - 0x5C) * k) / 255F, g = (0xC8 + (0xFF - 0xC8) * k) / 255F, b = (0xC8 + (0xFF - 0xC8) * k) / 255F;
        buf.pos(x, y, z).color(r, g, b, a).endVertex();
    }
}
