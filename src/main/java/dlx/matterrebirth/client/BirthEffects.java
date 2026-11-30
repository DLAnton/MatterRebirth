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

    /**
     * Контур тела — рёбра шести коробок скина (голова, туловище, руки, ноги; у тонкого скина руки 3 пикселя) там же,
     * где клон: центр площадки, ступни с покачиванием, лицом к лицу машины. Цвет — цвет колец (5л, идея Антона 30.11:
     * голограмма показывает состояние репликации), сменяется плавно за ~0,5 с; без питания (OFF) цвет не меняется, пока
     * голограмма тает.
     */
    static void hologram(TileReplicator te, float partialTicks, BlockReplicator.Light light, int ringRgb, boolean far) {
        float vis = te.getHologram(partialTicks);
        boolean shown = vis > 0.004F;
        if (light != BlockReplicator.Light.OFF) {
            // пока голограммы не видно, цвет сразу нужный: появляется уже в цвете колец
            te.holoColor(ringRgb, light == BlockReplicator.Light.IDLE ? IDLE_DIM : 1, !shown);
        } else if (!te.holoColorSet()) {
            te.holoColor(GROW_RGB, 1, true);
        }
        if (RenderDebug.on()) {
            RenderDebug.state(te, "hologram", shown ? "visible at stage " + te.getStage() : "hidden");
            if (shown && light != BlockReplicator.Light.OFF) {
                RenderDebug.state(te, "hologram color", light.getName());
            }
            RenderDebug.state(te, "hologram grid", !shown ? "off" : far ? "off (beyond detail distance)"
                    : CloneRenderer.holoKeys(te) == null ? "waits for print tree" : "on, stage " + te.getStage());
        }
        if (!shown) {
            return;
        }
        float[] c = te.getHoloColor();
        cr = c[0];
        cg = c[1];
        cb = c[2];
        float a = HOLO_ALPHA * vis * c[3];
        GlStateManager.pushMatrix();
        GlStateManager.translate(CloneRenderer.CENTER_X, CloneRenderer.feetPx(te, partialTicks), CloneRenderer.CENTER_Z);
        GlStateManager.rotate(180, 0, 1, 0);
        GlStateManager.scale(CloneRenderer.SCALE, CloneRenderer.SCALE, CloneRenderer.SCALE);
        GlStateManager.enableBlend();
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        GlStateManager.disableAlpha();
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_COLOR);
        for (float[] b : CloneRenderer.slim(te) ? CloneRenderer.MUSCLE_BOXES_SLIM : CloneRenderer.MUSCLE_BOXES) {
            float x0 = b[0] - HOLO_PAD, y0 = b[1] - HOLO_PAD, z0 = b[2] - HOLO_PAD;
            float x1 = b[3] + HOLO_PAD, y1 = b[4] + HOLO_PAD, z1 = b[5] + HOLO_PAD;
            for (float y : new float[]{y0, y1}) {
                for (float z : new float[]{z0, z1}) {
                    edge(buf, 0, x0, x1, y, z, a);
                }
            }
            for (float x : new float[]{x0, x1}) {
                for (float z : new float[]{z0, z1}) {
                    edge(buf, 1, y0, y1, x, z, a);
                }
                for (float y : new float[]{y0, y1}) {
                    edge(buf, 2, z0, z1, x, y, a);
                }
            }
        }
        if (!far) {
            grid(buf, te, partialTicks, a);
        }
        tess.draw();
        GlStateManager.enableAlpha();
        GlStateManager.depthMask(true);
        GlStateManager.blendFunc(GlStateManager.SourceFactor.SRC_ALPHA, GlStateManager.DestFactor.ONE_MINUS_SRC_ALPHA);
        GlStateManager.disableBlend();
        GlStateManager.popMatrix();
    }

    /**
     * Сетчатая волна: отрезки сетки, у которых хоть один конец в полосе фронта (ключи концов — по дереву печати, как у
     * вокселей), яркость концов своя — полоса плавно идёт вдоль отрезка. a — яркость контура.
     */
    private static void grid(BufferBuilder buf, TileReplicator te, float partialTicks, float a) {
        byte[] keys = CloneRenderer.holoKeys(te);
        int top = CloneRenderer.holoTop(te, partialTicks);
        if (keys == null || top < 0) {
            return;
        }
        float[] g = CloneRenderer.holoGrid(CloneRenderer.slim(te));
        if (gridAlpha.length < keys.length) {
            gridAlpha = new float[keys.length];
        }
        float phase = (te.getWorld().getTotalWorldTime() % 960 + partialTicks) / GRID_RIPPLE_TICKS, peak = a * GRID_GAIN;
        for (int v = 0; v < keys.length; v++) {
            int k = keys[v] & 255;
            float d = top - k, env;
            if (k >= 255 || d < -GRID_LEAD || d >= GRID_BAND) {
                env = 0;
            } else if (d < 0) {
                env = 1 + d / GRID_LEAD;
            } else {
                env = 1 - d / GRID_BAND;
                env *= env;
            }
            gridAlpha[v] = env <= 0 ? 0 : peak * env * (0.55F + 0.45F * MathHelper.cos((d / GRID_RIPPLE + phase) * 6.2831855F));
        }
        for (int i = 0, v = 0; i < g.length; i += 7, v += 2) {
            float a0 = gridAlpha[v], a1 = gridAlpha[v + 1];
            if (a0 > 0.003F || a1 > 0.003F) {
                segment(buf, g, i, a0, a1, (int) g[i + 6]);
            }
        }
    }

    /**
     * Отрезок сетки g[i..i+6] (вдоль одной оси): одна полоска GRID_W в плоскости грани (сетка лежит на грани, ребром к
     * глазу не встаёт, как рёбра контура), яркость a0 у начала и a1 у конца. face — ось нормали грани.
     */
    private static void segment(BufferBuilder buf, float[] g, int i, float a0, float a1, int face) {
        int axis = g[i] != g[i + 3] ? 0 : g[i + 1] != g[i + 4] ? 1 : 2;
        float h = GRID_W / 2;
        int o = 3 - axis - face; // поперёк отрезка в плоскости грани
        for (int e = 0; e < 4; e++) { // начало −, конец −, конец +, начало +
            int end = e == 1 || e == 2 ? 3 : 0;
            float sgn = e < 2 ? -h : h;
            float x = g[i + end] + (o == 0 ? sgn : 0), y = g[i + end + 1] + (o == 1 ? sgn : 0), z = g[i + end + 2] + (o == 2 ? sgn : 0);
            buf.pos(x, y, z).color(cr, cg, cb, end == 0 ? a0 : a1).endVertex();
        }
    }

    /** Ребро вдоль оси axis (0 x, 1 y, 2 z) от s0 до s1; p, q — две другие координаты по порядку x, y, z. */
    private static void edge(BufferBuilder buf, int axis, float s0, float s1, float p, float q, float a) {
        float h = HOLO_W / 2;
        for (int k = 0; k < 2; k++) {
            float dp = k == 0 ? h : 0, dq = k == 0 ? 0 : h;
            vertex(buf, axis, s0, p - dp, q - dq, a);
            vertex(buf, axis, s1, p - dp, q - dq, a);
            vertex(buf, axis, s1, p + dp, q + dq, a);
            vertex(buf, axis, s0, p + dp, q + dq, a);
        }
    }

    private static void vertex(BufferBuilder buf, int axis, float s, float p, float q, float a) {
        float x = axis == 0 ? s : p, y = axis == 1 ? s : axis == 0 ? p : q, z = axis == 2 ? s : q;
        buf.pos(x, y, z).color(cr, cg, cb, a).endVertex();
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
