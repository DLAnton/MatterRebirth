package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.renderer.GlStateManager;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Callable;
import java.util.concurrent.Future;

/**
 * 5н-5, 5н-13: поле удержания вокруг тела (раскадровка v7, сквозной режим; лор Антона 06.12–07.12: поле = удержание
 * 16 EU/t, держит напечатанное, пока клон не собран). Одна цельная оболочка (FieldShell), цвет по вершинам — на
 * процессоре, сложением со светом; рисуется после клона, до стекла, в координатах модели машины.
 *
 * Состояния (как TH.field раскадровки): формируется от излучателей к поясу (быстро в начале, медленнее к концу, 1,6 с),
 * держится, срывается «рваным фронтом» от пояса к излучателям (2,2 с), затягивается (питание вернулось посреди
 * срыва), мягко отпускает готового клона (2,4 с), собирается обратно. Любой переход продолжается с текущего покрытия.
 * Пока состояние выводится на клиенте из облика машины (кольца, откат); в пакет машины оно уйдёт вместе с 5н-8.
 */
final class HoldField {

    private HoldField() {
    }

    static final float FORM_T = 1.6F, COLLAPSE_T = 2.2F, RELEASE_T = 2.4F, CQ_T = COLLAPSE_T - 0.15F;
    private static final int OFF = 0, FORM = 1, ON = 2, COLLAPSE = 3, HEAL = 4, RELEASE = 5, UNREL = 6;
    private static final String[] NAMES = {"off", "forming", "holding", "collapsing", "healing", "releasing", "gathering back"};
    /** На паузе (кольца белые) поле бледнее, как была голограмма. */
    private static final float IDLE_DIM = 0.6F;
    private static final int GROW_RGB = 0x5FD8DC;

    /** Поле одной машины: состояние, начало (секунды мира), покрытие на момент перехода. */
    private static final class Field {
        int st = OFF;
        double t0;
        float fq = 1, cq0, rq0;
        boolean fresh = true, seen;
    }

    private static final Map<TileReplicator, Field> FIELDS = new WeakHashMap<>();
    /** Покрытие: доля формирования, срыва, отпускания. */
    private static final float[] Z = new float[3];

    private static float sat(float v) {
        return v < 0 ? 0 : v > 1 ? 1 : v;
    }

    /** Формирование неравномерно: быстро в начале, медленнее к концу (Антон 07.12). */
    static float ez(float q) {
        q = sat(q);
        return q * (1.6F - 0.6F * q);
    }

    static float ezInv(float y) {
        y = sat(y);
        return (1.6F - (float) Math.sqrt(Math.max(0, 2.56F - 2.4F * y))) / 1.2F;
    }

    private static float cqOf(float a) {
        return sat((a - 0.15F) / CQ_T);
    }

    private static void snap(Field f, float a) {
        Z[0] = 1;
        Z[1] = Z[2] = 0;
        switch (f.st) {
            case FORM:
                Z[0] = ez(a / FORM_T);
                break;
            case COLLAPSE:
                Z[0] = f.fq;
                Z[1] = cqOf(a);
                break;
            case HEAL:
                Z[0] = f.fq;
                Z[1] = Math.max(0, f.cq0 - a / CQ_T);
                break;
            case RELEASE:
                Z[2] = sat(a / RELEASE_T);
                break;
            case UNREL:
                Z[2] = Math.max(0, f.rq0 - 2 * a / RELEASE_T);
                break;
            case OFF:
                Z[0] = 0;
                Z[1] = 1;
                break;
            default:
        }
    }

    private static void formAt(Field f, float fq, double now) {
        if (fq < 1) {
            f.st = FORM;
            f.t0 = now - ezInv(fq) * FORM_T;
        } else {
            f.st = ON;
            f.t0 = now;
        }
        f.fq = 1;
    }

    /** Переход к цели (FORM, COLLAPSE или RELEASE) с текущего покрытия. */
    private static void to(Field f, int want, double now) {
        snap(f, (float) (now - f.t0));
        float fq = Z[0], cq = Z[1], rq = Z[2];
        if (want == COLLAPSE) {
            if (f.st == OFF || f.st == COLLAPSE || f.st == RELEASE) {
                return; // отпускаемое и так уходит
            }
            if (f.st == UNREL) { // собиралось после отпускания, питания нет — отпускает дальше
                f.st = RELEASE;
                f.t0 = now - rq * RELEASE_T;
                return;
            }
            f.fresh = cq <= 0;
            f.st = COLLAPSE;
            f.t0 = f.fresh ? now : now - (0.15F + cq * CQ_T);
            f.fq = fq;
        } else if (want == FORM) {
            if (f.st == ON || f.st == FORM || f.st == HEAL || f.st == UNREL) {
                return;
            }
            if (f.st == COLLAPSE) {
                if (cq <= 0) {
                    formAt(f, fq, now);
                } else { // питание вернулось посреди срыва: дыры затягиваются, формирование идёт дальше
                    f.st = HEAL;
                    f.t0 = now;
                    f.cq0 = cq;
                    f.fq = fq;
                }
            } else if (f.st == RELEASE) {
                f.st = UNREL;
                f.t0 = now;
                f.rq0 = rq;
            } else {
                f.st = FORM;
                f.t0 = now;
                f.fq = 1;
            }
        } else if (want == RELEASE) {
            if (f.st == ON || f.st == UNREL) {
                boolean back = f.st == UNREL; // собиралось обратно — отпускает дальше с того же места
                f.st = RELEASE;
                f.t0 = back ? now - rq * RELEASE_T : now;
            } else if (f.st != OFF && f.st != RELEASE) {
                to(f, COLLAPSE, now); // держать нечего, а поле ещё не встало целиком: рушится то, что есть
            }
        }
    }

    private static void step(Field f, double now) {
        float a = (float) (now - f.t0);
        if (f.st == FORM && a >= FORM_T) {
            f.st = ON;
        } else if (f.st == COLLAPSE && a >= COLLAPSE_T || f.st == RELEASE && a >= RELEASE_T) {
            f.st = OFF;
        } else if (f.st == HEAL || f.st == UNREL) {
            snap(f, a);
            if (f.st == HEAL && Z[1] <= 0) {
                formAt(f, Z[0], now);
            } else if (f.st == UNREL && Z[2] <= 0) {
                f.st = ON;
                f.t0 = now;
            }
        }
    }

    /** Чего хочет машина: FORM — держать (тело растёт или ждёт, энергия есть), COLLAPSE — питания нет / откат, RELEASE — держать нечего. */
    private static int want(TileReplicator te, BlockReplicator.Light light) {
        boolean body = te.getStage() < TileReplicator.STAGES && !te.isDead() && !te.isDecaying()
                && (te.getLookCurrent() || te.getStage() > 0 || te.getShownGrowth(1) > 0.001F);
        if (!body) {
            return RELEASE;
        }
        return te.getLookRollback() || light == BlockReplicator.Light.ROLLBACK || light == BlockReplicator.Light.OFF ? COLLAPSE : FORM;
    }

    // --- оболочка: расчёт в фоне, буферы ---

    private static final class Mesh {
        FieldShell shell;
        ByteBuffer pos, col;
        IntBuffer colInts;
        int[] vcol, qcol;
        int quads;
        /** Расстояние вершины до кромки формирования/срыва и оно же координатой текстуры-профиля (на кадр). */
        ByteBuffer tex;
        FloatBuffer texF;
        float[] sd, qtex;
        ByteBuffer gcol;
        IntBuffer gcolI;
        int[] vglow, qglow;
        boolean edge;
    }

    /**
     * Кромка поля для каждого пикселя: расстояние до кромки (px машины) идёт координатой в текстуру-профиль шириной
     * 2·EDGE_RANGE. MASK режет поле по кромке (скрыто / видно), GLOW — свечение кромки по формуле раскадровки
     * exp(−d²/EDGE_W) (яркая полоса с мягким краем; Антон 12.12: вид как в раскадровке с выключенным преломлением).
     * Так кромка считается для каждого пикселя при любой сетке; свой шейдер не нужен.
     */
    private static final float EDGE_RANGE = 2, EDGE_W = 0.12F;
    private static final int EDGE_TEX = 512;
    private static int maskTex = -1, lineTex = -1;
    static int dbgEdgeFrames;

    private static int profile(boolean line) {
        java.nio.IntBuffer px = BufferUtils.createIntBuffer(EDGE_TEX);
        for (int i = 0; i < EDGE_TEX; i++) {
            float d = ((i + 0.5F) / EDGE_TEX - 0.5F) * 2 * EDGE_RANGE, v;
            if (d < 0) {
                v = 0;
            } else if (!line) {
                v = 1;
            } else {
                v = i == EDGE_TEX - 1 ? 0 : (float) Math.exp(-d * d / EDGE_W); // дальше края текстуры свечения нет
            }
            int b = (int) (v * 255 + 0.5F);
            px.put(i, (line && d >= 0 ? 255 : b) << 24 | b << 16 | b << 8 | b); // свечение: сила в цвете, без квадрата от прозрачности
        }
        int id = GlStateManager.generateTexture();
        GlStateManager.bindTexture(id);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, org.lwjgl.opengl.GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, EDGE_TEX, 1, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, px);
        return id;
    }

    private static final Mesh[] MESH = new Mesh[2];
    @SuppressWarnings("unchecked")
    private static final Future<FieldShell>[] JOB = new Future[2];
    private static final boolean[] meshFailed = new boolean[2];

    private static final class Build implements Callable<FieldShell> {
        private final boolean slim;

        Build(boolean slim) {
            this.slim = slim;
        }

        @Override
        public FieldShell call() {
            return FieldShell.build(slim ? CloneRenderer.MUSCLE_BOXES_SLIM : CloneRenderer.MUSCLE_BOXES, CloneRenderer.SCALE);
        }
    }

    /** Оболочка, готовая к показу, или null — считается в фоне (первый показ: ~70 мс вне потока отрисовки). */
    private static Mesh mesh(boolean slim) {
        int v = slim ? 1 : 0;
        if (MESH[v] != null) {
            return MESH[v];
        }
        if (meshFailed[v]) {
            return null;
        }
        if (JOB[v] == null) {
            JOB[v] = CloneRenderer.PRE.submit(new Build(slim));
            return null;
        }
        if (!JOB[v].isDone()) {
            return null;
        }
        FieldShell s;
        try {
            s = JOB[v].get();
        } catch (Exception e) {
            meshFailed[v] = true; // повтора нет: поле не рисуется, строка в журнале одна
            dlx.matterrebirth.MatterRebirth.LOG.warn("holding field shell failed: {}", e.toString());
            return null;
        }
        Mesh m = new Mesh();
        m.shell = s;
        m.quads = s.quads.length / 4;
        m.pos = BufferUtils.createByteBuffer(m.quads * 4 * 12);
        FloatBuffer fb = m.pos.asFloatBuffer();
        for (int q : s.quads) {
            fb.put(s.pos[q * 3]).put(s.pos[q * 3 + 1]).put(s.pos[q * 3 + 2]);
        }
        m.col = BufferUtils.createByteBuffer(m.quads * 4 * 4);
        m.colInts = m.col.asIntBuffer();
        m.vcol = new int[s.nv];
        m.qcol = new int[m.quads * 4];
        m.sd = new float[s.nv];
        m.vglow = new int[s.nv];
        m.qglow = new int[m.quads * 4];
        m.gcol = BufferUtils.createByteBuffer(m.quads * 4 * 4);
        m.gcolI = m.gcol.asIntBuffer();
        m.qtex = new float[m.quads * 4 * 2];
        java.util.Arrays.fill(m.qtex, 0.5F);
        m.tex = BufferUtils.createByteBuffer(m.quads * 4 * 8);
        m.texF = m.tex.asFloatBuffer();
        MESH[v] = m;
        RenderDebug.always(null, String.format(java.util.Locale.ROOT, "built holding field shell%s: %d vertices, %d quads, background cpu %.1f ms, "
                + "path from emitters up to %.2f px", slim ? " slim" : "", s.nv, m.quads, s.cpuNs / 1e6, s.emMax));
        return m;
    }

    // --- замеры для /mrtest (по правилу Антона 12.12: мс процессора и видеокарты на свой код, не FPS) ---

    static long dbgSumNs, dbgWorstNs, dbgShadeNs, dbgGpuNs;
    static int dbgFrames, dbgGpuN, dbgSeenSum;
    static boolean dbgGpuOn;
    private static int[] gpuQ;
    private static int gpuHead, gpuTail;
    private static boolean gpuOpen, gpuBad, arraysBad;

    static void dbgReset() {
        dbgSumNs = dbgWorstNs = dbgShadeNs = dbgGpuNs = 0;
        dbgFrames = dbgGpuN = dbgSeenSum = dbgEdgeFrames = 0;
    }

    private static void gpuBegin() {
        if (!dbgGpuOn || gpuBad) {
            return;
        }
        try {
            if (gpuQ == null) {
                if (!org.lwjgl.opengl.GLContext.getCapabilities().OpenGL33) {
                    gpuBad = true;
                    return;
                }
                gpuQ = new int[8];
                for (int i = 0; i < gpuQ.length; i++) {
                    gpuQ[i] = org.lwjgl.opengl.GL15.glGenQueries();
                }
            }
            while (gpuTail < gpuHead && org.lwjgl.opengl.GL15.glGetQueryObjecti(gpuQ[gpuTail % gpuQ.length], org.lwjgl.opengl.GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
                dbgGpuNs += org.lwjgl.opengl.GL33.glGetQueryObjectui64(gpuQ[gpuTail % gpuQ.length], org.lwjgl.opengl.GL15.GL_QUERY_RESULT);
                dbgGpuN++;
                gpuTail++;
            }
            if (gpuHead - gpuTail < gpuQ.length) {
                org.lwjgl.opengl.GL15.glBeginQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED, gpuQ[gpuHead % gpuQ.length]);
                gpuOpen = true;
            }
        } catch (Throwable e) {
            gpuBad = true;
            RenderDebug.always(null, "holding field GPU timer unavailable: " + e);
        }
    }

    private static void gpuEnd() {
        if (!gpuOpen) {
            return;
        }
        gpuOpen = false;
        try {
            org.lwjgl.opengl.GL15.glEndQuery(org.lwjgl.opengl.GL33.GL_TIME_ELAPSED);
            gpuHead++;
        } catch (Throwable e) {
            gpuBad = true;
        }
    }

    /** Состояние поля машины для журнала и теста: «holding», «collapsing 40%»… */
    /** Для /mrtest: поле этой машины формируется заново с нуля (снимки формирования, когда поле уже стояло). */
    static void debugForm(TileReplicator te) {
        Field f = FIELDS.get(te);
        if (f != null && te != null && te.getWorld() != null) {
            f.st = FORM;
            f.t0 = te.getWorld().getTotalWorldTime() / 20.0;
            f.fq = 1;
            f.cq0 = f.rq0 = 0;
            f.fresh = false;
        }
    }

    static String debugState(TileReplicator te) {
        Field f = FIELDS.get(te);
        return f == null ? "none" : NAMES[f.st];
    }

    // --- отрисовка ---

    private static final FloatBuffer VIEW_FB = BufferUtils.createFloatBuffer(16);
    private static final float[] VIEW_M = new float[16];
    private static final FieldShell.Look LOOK = new FieldShell.Look();

    /**
     * Поле машины в этом кадре. Вызывает отрисовщик машины после клона и пыли, в координатах модели (1/16 блока), без
     * текстуры и освещения, свет 240, отбор граней выключен; в проход теней не вызывается. far — дальше «Дальности
     * подробной отрисовки»: состояние идёт, поле не рисуется.
     */
    static void render(TileReplicator te, float partialTicks, BlockReplicator.Light light, int ringRgb, boolean far) {
        long t0 = System.nanoTime();
        double now = (te.getWorld().getTotalWorldTime() + (double) partialTicks) / 20;
        Field f = FIELDS.get(te);
        int want = want(te, light);
        if (f == null) {
            FIELDS.put(te, f = new Field());
        }
        if (!f.seen) { // первая встреча (вход в мир, подгрузка чанка): сразу установившееся, без формирования на глазах
            f.seen = true;
            f.st = want == FORM ? ON : OFF;
            f.t0 = now;
        } else if (now < f.t0 - 1) {
            f.t0 = now; // время мира перевели назад
        }
        to(f, want, now);
        step(f, now);
        boolean shown = f.st != OFF;
        if (light != BlockReplicator.Light.OFF) {
            te.holoColor(ringRgb, light == BlockReplicator.Light.IDLE ? IDLE_DIM : 1, !shown);
        } else if (!te.holoColorSet()) {
            te.holoColor(GROW_RGB, 1, true);
        }
        if (RenderDebug.on()) {
            RenderDebug.state(te, "holding field", NAMES[f.st] + (shown && far ? " (not drawn beyond detail distance)" : "")
                    + (shown && light != BlockReplicator.Light.OFF ? ", color " + light.getName() : ""));
        }
        if (!shown || far) {
            return;
        }
        Mesh m = mesh(CloneRenderer.slim(te));
        if (m == null || arraysBad) {
            return;
        }
        FieldShell s = m.shell;
        float a = (float) (now - f.t0), r = s.emMax + 0.6F;
        snap(f, a);
        float fq = Z[0], cq = Z[1], rq = Z[2];
        float[] c = te.getHoloColor();
        FieldShell.Look k = LOOK;
        k.r = c[0];
        k.g = c[1];
        k.b = c[2];
        k.time = (float) (now % 3600);
        k.form = k.diss = -1;
        k.fglow = 1;
        k.soft = 0;
        k.tearMode = false;
        float op = 1;
        if (f.st == FORM) {
            float q = a / FORM_T;
            k.form = ez(q) * r;
            op = 1 + 0.8F * (float) Math.exp(-Math.pow((q - 0.15F) / 0.2F, 2));
        } else if (f.st == COLLAPSE || f.st == HEAL) {
            if (fq < 1) {
                k.form = fq * r;
                k.fglow = f.st == COLLAPSE ? 1 - cq : 0.4F;
            }
            k.diss = cq <= 0 ? -1 : cq * s.emMax * 1.02F;
            k.tearMode = true;
            if (f.st == COLLAPSE && f.fresh) { // срыв: вспышка поля
                op = 1 + 1.6F * (float) Math.exp(-Math.pow((a - 0.15F) / 0.14F, 2));
            }
        } else if (f.st == RELEASE || f.st == UNREL) {
            k.diss = rq <= 0 ? -1 : rq * r;
            k.soft = 1;
        }
        k.op = Math.min(3, op) * c[3];

        GlStateManager.pushMatrix();
        GlStateManager.translate(CloneRenderer.CENTER_X, CloneRenderer.feetPx(te, partialTicks), CloneRenderer.CENTER_Z);
        GlStateManager.rotate(180, 0, 1, 0);
        VIEW_FB.clear();
        GlStateManager.getFloat(GL11.GL_MODELVIEW_MATRIX, VIEW_FB);
        VIEW_FB.get(VIEW_M);
        float[] mv = VIEW_M;
        float s2 = Math.max(1e-9F, mv[0] * mv[0] + mv[1] * mv[1] + mv[2] * mv[2]);
        float camX = -(mv[0] * mv[12] + mv[1] * mv[13] + mv[2] * mv[14]) / s2, camY = -(mv[4] * mv[12] + mv[5] * mv[13] + mv[6] * mv[14]) / s2,
                camZ = -(mv[8] * mv[12] + mv[9] * mv[13] + mv[10] * mv[14]) / s2;
        long ts = System.nanoTime();
        int seen;
        int[] quads = s.quads, vc = m.vcol, qc = m.qcol;
        if (k.diss >= 0 || k.form >= 0) {
            seen = s.shade(k, camX, camY, camZ, vc, m.sd, m.vglow);
            int[] vg = m.vglow, qg = m.qglow;
            float[] sd = m.sd, qt = m.qtex;
            float ku = 0.5F / EDGE_RANGE;
            for (int i = 0; i < qc.length; i++) {
                int v = quads[i];
                float d = sd[v];
                qc[i] = vc[v];
                qg[i] = vg[v];
                qt[i * 2] = 0.5F + (d > EDGE_RANGE ? EDGE_RANGE : d < -EDGE_RANGE ? -EDGE_RANGE : d) * ku;
            }
            m.texF.clear();
            m.texF.put(qt);
            m.gcolI.clear();
            m.gcolI.put(qg);
            m.edge = true;
            dbgEdgeFrames++;
        } else {
            seen = s.shade(k, camX, camY, camZ, vc);
            for (int i = 0; i < qc.length; i++) {
                qc[i] = vc[quads[i]];
            }
            m.edge = false;
        }
        m.colInts.clear();
        m.colInts.put(qc);
        long shadeNs = System.nanoTime() - ts;

        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        GlStateManager.disableAlpha();
        GlStateManager.shadeModel(GL11.GL_SMOOTH);
        gpuBegin();
        try {
            // как WorldVertexBufferUploader: массивы вершин из памяти — место (постоянное) и цвет (этого кадра)
            net.minecraft.client.renderer.OpenGlHelper.glBindBuffer(net.minecraft.client.renderer.OpenGlHelper.GL_ARRAY_BUFFER, 0);
            m.pos.position(0);
            m.col.position(0);
            GlStateManager.glVertexPointer(3, GL11.GL_FLOAT, 12, m.pos);
            GlStateManager.glEnableClientState(GL11.GL_VERTEX_ARRAY);
            GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 4, m.col);
            GlStateManager.glEnableClientState(GL11.GL_COLOR_ARRAY);
            if (m.edge) {
                if (maskTex < 0) {
                    maskTex = profile(false);
                    lineTex = profile(true);
                }
                m.tex.position(0);
                GlStateManager.enableTexture2D();
                GlStateManager.bindTexture(maskTex);
                GlStateManager.glTexCoordPointer(2, GL11.GL_FLOAT, 8, m.tex);
                GlStateManager.glEnableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, m.quads * 4); // поле, обрезанное по кромке
                m.gcol.position(0);
                GlStateManager.glColorPointer(4, GL11.GL_UNSIGNED_BYTE, 4, m.gcol);
                GlStateManager.bindTexture(lineTex);
                GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, m.quads * 4); // свечение кромки
                GlStateManager.glDisableClientState(GL11.GL_TEXTURE_COORD_ARRAY);
                GlStateManager.disableTexture2D();
            } else {
                GlStateManager.glDrawArrays(GL11.GL_QUADS, 0, m.quads * 4);
            }
            GlStateManager.glDisableClientState(GL11.GL_COLOR_ARRAY);
            GlStateManager.glDisableClientState(GL11.GL_VERTEX_ARRAY);
        } catch (Throwable e) {
            arraysBad = true;
            RenderDebug.always(te, "holding field: drawing from vertex arrays failed, field is not drawn: " + e);
        }
        gpuEnd();
        GlStateManager.resetColor();
        GlStateManager.color(1, 1, 1, 1);
        GlStateManager.shadeModel(GL11.GL_FLAT);
        GlStateManager.enableAlpha();
        GlStateManager.depthMask(true);
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.disableBlend();
        GlStateManager.popMatrix();

        long dt = System.nanoTime() - t0;
        dbgSumNs += dt;
        dbgShadeNs += shadeNs;
        dbgWorstNs = Math.max(dbgWorstNs, dt);
        dbgSeenSum += seen;
        dbgFrames++;
    }
}
