package dlx.matterrebirth.client;

import dlx.matterrebirth.block.BlockReplicator;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.BufferBuilder;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.renderer.Tessellator;
import net.minecraft.client.renderer.vertex.DefaultVertexFormats;
import net.minecraft.util.ResourceLocation;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Линзы излучателей (Антон 18.12, набросок «A · купол»): пол колодца и потолок ниши капсулы — одно и то же устройство.
 * В плите выемка (внутренность прежнего кольца, ступени по сетке текселя), в ней гладкий купол линзы, под ним полость с
 * ядром: перелив пятнами к цвету состояния машины. Преломление — расчётом луча внутрь полости (shaders/emitter_lens.fsh),
 * картинка кадра для него не нужна: то, что стоит перед линзой (ступни клона, пыль, рука), не искажается по построению.
 *
 * Модель блока не меняется. Линза рисуется НЕ в кадр, а в свою текстуру, в координатах плиты: каждой точке плоскости
 * плиты — цвет, который увидела бы камера, глядя в эту точку (у каждого излучателя своя ячейка, её размер — по размеру
 * излучателя на экране). Потом на плиту кладутся две плоские грани с этой ячейкой:
 *   «освещаемое» (стенки выемки, стекло, дно полости) — в основном проходе отрисовщика машины, как обычная грань с
 *   текстурой: её освещает мир и шейдерпак, как саму плиту; грань обрезана по ступеням выемки прозрачностью ячейки;
 *   «свечение» (ядро, перелив, кольцо поля) — сложением в точке линзы кадра (FieldOrder), одним вызовом на все машины.
 * Ячейки считаются в точке линзы, поэтому «освещаемое» берёт ячейку прошлого кадра (сдвиг ракурса на кадр внутри линзы
 * не виден), «свечение» — этого. Под гранями в текстуре плиты лежит та же линза неподвижной картинкой
 * (tools/replicator/gen_emitter.py): её видно дальше detailDistance, при выключенной настройке и в первом кадре.
 *
 * Излучатель, в который камера заглянуть не может (край колодца закрывает выемку), не считается и не рисуется.
 * Любой сбой — линзы выключены до перезапуска игры, одна строка в журнале; остаётся картинка в текстуре плиты.
 */
@SideOnly(Side.CLIENT)
final class EmitterLens {

    private EmitterLens() {
    }

    /** Половина ширины выемки в текселях плиты (1/4 px) по строкам от центра; то же в gen_emitter.py и lens_preview.js. */
    static final int[] HW = {15, 15, 15, 15, 15, 14, 13, 13, 13, 12, 11, 10, 9, 6, 5, 0};
    /** Сторона половины своей текстуры: слева ячейки «освещаемого», справа, на том же месте, — «свечения». */
    private static final int HALF = 1024, AW = HALF * 2, AH = HALF;
    /** Ячейка — 32·k точек на 8 px плиты (тексель плиты = k точек): граница прозрачности ложится на ступени выемки. */
    private static final int K_MAX = 8, MAX = 128;
    /** Ячейка покрывает ±E px от центра излучателя; грань — ±Q (выемка ±3,75 и полтекселя на срез прозрачности). */
    private static final float E = 4F, Q = 3.875F;
    private static final int FLOATS = 17, VERTS = 6;
    private static final float FLOOR_Y = 2F, CEIL_Y = 30F, FLOOR_LIP = 3F, CEIL_LIP = 1.5F, WELL = 6.5F, HOLE = 3.75F;
    /** Свой цвет ядра (без состояния) — 5CE0E0, как в наброске. */
    private static final float OWN_R = 0x5C / 255F, OWN_G = 0xE0 / 255F, OWN_B = 0xE0 / 255F;

    private static final class Cell {
        int x, y, size;
        /** Кадр, в котором ячейка посчитана; кадр, в котором по ней нарисовано «освещаемое». */
        long made = -1, based = -1;
        /** Подъём грани над плитой, px (lift — по расстоянию до камеры в кадре made; baseLift — с каким нарисовано «освещаемое»). */
        float lift, baseLift;
    }

    private static final class Slot {
        final Cell floor = new Cell(), ceil = new Cell();
        float phase = -1;
    }

    private static final Map<TileReplicator, Slot> SLOTS = new WeakHashMap<>();

    // заявки кадра
    private static final Cell[] rCell = new Cell[MAX];
    private static final FloatBuffer[] rMv = new FloatBuffer[MAX];
    private static final boolean[] rCeil = new boolean[MAX];
    private static final int[] rK = new int[MAX], rX = new int[MAX], rY = new int[MAX];
    private static final float[] rL = new float[MAX];
    /** На заявку: камера (3), цвет состояния (3), цвет ядра (3), яркость свечения, поле, сдвиг времени. */
    private static final float[] rF = new float[MAX * 12];
    private static int rn;
    private static float pxScale, time;

    private static boolean failed, capsRead, capsOk;
    private static int program, uT, fbo, tex, vao, vbo;
    private static String variant = "none";
    private static final FloatBuffer FB16 = BufferUtils.createFloatBuffer(16);
    private static final IntBuffer VIEW = BufferUtils.createIntBuffer(16);
    private static final FloatBuffer DATA = BufferUtils.createFloatBuffer(MAX * 2 * VERTS * FLOATS);

    /** Для журнала теста: кадры с линзами, ячеек, точек ячеек, граней «освещаемого» и «свечения», время процессора. */
    static int dbgFrames;
    static long dbgCells, dbgPixels, dbgBase, dbgGlow, dbgHidden, dbgNs, dbgShrunk;

    static String status() {
        return failed ? "emitter lenses are OFF until the game restarts (the picture in the plate texture stays)"
                : program == 0 ? "emitter lenses: not built yet" : "emitter lenses ok, GLSL " + variant + ", texture " + AW + "x" + AH;
    }

    private static boolean on() {
        if (failed || !MRConfig.PERFORMANCE.emitterLens || MRConfig.potato()) {
            return false;
        }
        if (!capsRead) {
            capsRead = true;
            capsOk = GLContext.getCapabilities().OpenGL30;
            if (!capsOk) {
                fail("OpenGL 3.0 is needed (framebuffer and vertex array objects)", null);
            }
        }
        return capsOk;
    }

    private static void fail(String why, Throwable t) {
        failed = true;
        RenderDebug.always(null, "emitter lenses are off until the game restarts (the picture in the plate texture stays): " + why + (t == null ? "" : ": " + t));
    }

    // --- основной проход отрисовщика машины: «освещаемое» ---

    /**
     * Грани «освещаемого» пола и потолка по ячейкам прошлого кадра. Матрицы стоят на модели машины (px), текстура
     * включена; освещение выключает и возвращает сам. Свет — как у граней модели блока внутри машины.
     */
    static void base(TileReplicator te, IBlockState state) {
        if (!on() || tex == 0) {
            return;
        }
        Slot s = SLOTS.get(te);
        if (s == null) {
            return;
        }
        long f = FieldOrder.frame();
        boolean fl = s.floor.made == f - 1, ce = s.ceil.made == f - 1;
        if (!fl && !ce) {
            return;
        }
        int l = state.getPackedLightmapCoords(te.getWorld(), te.getPos());
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, l & 0xFFFF, l >>> 16);
        GlStateManager.disableLighting();
        GlStateManager.enableAlpha();
        GlStateManager.alphaFunc(GL11.GL_GREATER, 0.5F); // срез ровно по границе текселей плиты
        // Грань лежит на плите. Сдвиг глубины «по наклону» (как у трещин ломаемого блока) здесь нельзя: он равен глубине
        // трёх точек экрана, и линза проступила бы сквозь низ ступней клона. Поэтому грань приподнята над плитой на
        // несколько шагов буфера глубины (Cell.lift, тысячные доли px вблизи) и сдвинута на постоянные три шага
        GlStateManager.doPolygonOffset(0F, -3F);
        GlStateManager.enablePolygonOffset();
        GlStateManager.bindTexture(tex);
        GlStateManager.color(1F, 1F, 1F, 1F);
        Tessellator tess = Tessellator.getInstance();
        BufferBuilder buf = tess.getBuffer();
        buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX_COLOR_NORMAL);
        if (fl) {
            s.floor.baseLift = s.floor.lift;
            quad(buf, s.floor, false, 1F);
            s.floor.based = f;
            dbgBase++;
        }
        if (ce) {
            // без шейдерпака нижние грани игра затеняет вдвое (как потолок модели блока); с паком затеняет он сам
            s.ceil.baseLift = s.ceil.lift;
            quad(buf, s.ceil, true, RenderReplicator.shaderPackInUse() ? 1F : 0.5F);
            s.ceil.based = f;
            dbgBase++;
        }
        tess.draw();
        RenderDebug.drew();
        GlStateManager.doPolygonOffset(0F, 0F);
        GlStateManager.disablePolygonOffset();
        GlStateManager.alphaFunc(GL11.GL_GREATER, 0.1F);
        GlStateManager.enableLighting();
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
    }

    private static void quad(BufferBuilder buf, Cell c, boolean ceil, float sh) {
        float in = c.size / 64F; // полтекселя плиты в точках ячейки
        float u0 = (c.x + in) / AW, u1 = (c.x + c.size - in) / AW, v0 = (c.y + in) / AH, v1 = (c.y + c.size - in) / AH;
        float a = 8 - Q, b = 8 + Q;
        float fy = FLOOR_Y + c.baseLift, cy = CEIL_Y - c.baseLift;
        if (!ceil) {
            buf.pos(a, fy, a).tex(u0, v0).color(sh, sh, sh, 1F).normal(0, 1, 0).endVertex();
            buf.pos(a, fy, b).tex(u0, v1).color(sh, sh, sh, 1F).normal(0, 1, 0).endVertex();
            buf.pos(b, fy, b).tex(u1, v1).color(sh, sh, sh, 1F).normal(0, 1, 0).endVertex();
            buf.pos(b, fy, a).tex(u1, v0).color(sh, sh, sh, 1F).normal(0, 1, 0).endVertex();
        } else {
            buf.pos(a, cy, a).tex(u0, v0).color(sh, sh, sh, 1F).normal(0, -1, 0).endVertex();
            buf.pos(b, cy, a).tex(u1, v0).color(sh, sh, sh, 1F).normal(0, -1, 0).endVertex();
            buf.pos(b, cy, b).tex(u1, v1).color(sh, sh, sh, 1F).normal(0, -1, 0).endVertex();
            buf.pos(a, cy, b).tex(u0, v1).color(sh, sh, sh, 1F).normal(0, -1, 0).endVertex();
        }
    }

    // --- точка линзы кадра: заявки, ячейки, «свечение» ---

    /** Начало точки линзы: заявок нет; масштаб экрана — из матрицы проекции кадра. */
    static void begin(float partial) {
        rn = 0;
        Minecraft mc = Minecraft.getMinecraft();
        if (!on() || mc.world == null) {
            return;
        }
        FB16.clear();
        GlStateManager.getFloat(GL11.GL_PROJECTION_MATRIX, FB16);
        pxScale = Math.abs(FB16.get(5)) * mc.displayHeight * 0.5F; // точек экрана на единицу длины на расстоянии 1
        time = (float) ((mc.world.getTotalWorldTime() % 72000L + (double) partial) / 20.0);
    }

    /**
     * Машина кадра: mv — матрица вида на её модели (px). Излучатели, которые видит камера, становятся заявками.
     * far — дальше detailDistance: там остаётся картинка в текстуре плиты.
     */
    static void add(TileReplicator te, FloatBuffer mv, boolean far, float partial) {
        if (far || rn > MAX - 2 || !on()) {
            return;
        }
        // камера в координатах модели: матрица вида — поворот с равным растяжением и сдвиг
        float tx = mv.get(12), ty = mv.get(13), tz = mv.get(14);
        float cx = -col(mv, 0, tx, ty, tz), cy = -col(mv, 4, tx, ty, tz), cz = -col(mv, 8, tx, ty, tz);
        float px = cx - 8, pz = cz - 8;
        int first = rn;
        want(mv, false, px, cy - FLOOR_Y, pz, FLOOR_LIP);
        want(mv, true, px, CEIL_Y - cy, pz, CEIL_LIP);
        if (rn == first) {
            return;
        }
        Slot s = SLOTS.get(te);
        if (s == null) {
            SLOTS.put(te, s = new Slot());
        }
        if (s.phase < 0) { // у каждой машины перелив идёт со своего места
            s.phase = (te.getPos().hashCode() & 1023) * 0.37F;
        }
        BlockReplicator.Light light = te.deployClosedLook(te.getDeployTime(partial)) ? BlockReplicator.Light.OFF : te.getLookLight();
        float level = light == BlockReplicator.Light.OFF ? 0 : 1, field = level > 0 && HoldField.shown(te) ? 1 : 0;
        float sr = 0, sg = 0, sb = 0, kr = OWN_R, kg = OWN_G, kb = OWN_B;
        if (level > 0 && light != BlockReplicator.Light.GROW) {
            // цвет состояния — тот же, что у колец и ореола; ядро переходит к нему и обратно за 64 тика, как ядро «Нейросвязи»
            int rgb = RenderReplicator.glowColor(light, Shimmer.color(te.getWorld()));
            sr = (rgb >> 16 & 255) / 255F;
            sg = (rgb >> 8 & 255) / 255F;
            sb = (rgb & 255) / 255F;
            float ticks = te.getWorld().getTotalWorldTime() % 64 + partial;
            float ka = 0.35F + 0.65F * (0.5F - 0.5F * (float) Math.cos(Math.PI * 2 * ticks / 64));
            kr += (sr - kr) * ka;
            kg += (sg - kg) * ka;
            kb += (sb - kb) * ka;
        }
        for (int i = first; i < rn; i++) {
            rCell[i] = rCeil[i] ? s.ceil : s.floor;
            int o = i * 12;
            rF[o + 3] = sr;
            rF[o + 4] = sg;
            rF[o + 5] = sb;
            rF[o + 6] = kr;
            rF[o + 7] = kg;
            rF[o + 8] = kb;
            rF[o + 9] = level;
            rF[o + 10] = field;
            rF[o + 11] = s.phase;
        }
    }

    /** Скалярное произведение столбца матрицы на сдвиг, делённое на квадрат длины столбца. */
    private static float col(FloatBuffer m, int at, float tx, float ty, float tz) {
        float a = m.get(at), b = m.get(at + 1), c = m.get(at + 2);
        return (a * tx + b * ty + c * tz) / (a * a + b * b + c * c);
    }

    /**
     * Заявка на излучатель, если камера может заглянуть в выемку. px, pz — камера от центра излучателя, h — её высота
     * над плитой в сторону камеры (у потолка ось перевёрнута); lip — высота края колодца над плитой, проём колодца ±WELL.
     */
    private static void want(FloatBuffer mv, boolean ceil, float px, float h, float pz, float lip) {
        if (h <= 0.05F) {
            return;
        }
        if (h > lip) {
            // луч из точки выемки p (|p| ≤ HOLE) в камеру проходит высоту края в точке p·(1 − s) + камера·s
            float s = lip / h, w = HOLE * (1 - s);
            if (px * s - w >= WELL || px * s + w <= -WELL || pz * s - w >= WELL || pz * s + w <= -WELL) {
                dbgHidden++;
                return;
            }
        }
        float dist = (float) Math.sqrt(px * px + h * h + pz * pz);
        // точек экрана на px плиты; вдоль взгляда плита сжата — берётся среднее по двум осям
        float t = pxScale / dist * (float) Math.sqrt(Math.max(0.25F, h / dist));
        int k = Math.round(t * 0.25F);
        int i = rn++;
        rK[i] = k < 1 ? 1 : Math.min(k, K_MAX);
        rCeil[i] = ceil;
        rMv[i] = mv;
        // подъём грани над плитой: восемь шагов буфера глубины на этом расстоянии (ближняя плоскость 0,05 блока, 24 бита:
        // шаг = d² / 838 860 блока) и запас 0,0001 блока на разницу округлений граней игры и своих; в px модели
        float d = dist / 16F;
        rL[i] = 0.0016F + d * d * 1.526e-4F;
        int o = i * 12;
        rF[o] = px;
        rF[o + 1] = h;
        rF[o + 2] = pz;
    }

    /** Места ячеек в половине текстуры: полками, от больших к меньшим; не поместились — всем на ступень меньше. */
    private static boolean place() {
        for (int tries = 0; tries < K_MAX; tries++) {
            int x = 0, y = 0, row = 0;
            boolean ok = true;
            for (int k = K_MAX; k >= 1 && ok; k--) {
                int size = 32 * k;
                for (int i = 0; i < rn; i++) {
                    if (rK[i] != k) {
                        continue;
                    }
                    if (x + size > HALF) {
                        x = 0;
                        y += row;
                        row = 0;
                    }
                    if (y + size > HALF) {
                        ok = false;
                        break;
                    }
                    if (row == 0) {
                        row = size;
                    }
                    rX[i] = x;
                    rY[i] = y;
                    x += size;
                }
            }
            if (ok) {
                return true;
            }
            dbgShrunk++;
            for (int i = 0; i < rn; i++) {
                if (rK[i] > 1) {
                    rK[i]--;
                }
            }
        }
        return false;
    }

    private static void vert(float x, float y, float u, float w, int o, float layer) {
        DATA.put(x).put(y).put(u).put(w);
        DATA.put(rF, o, 11);
        DATA.put(rF[o + 11]).put(layer);
    }

    /** Шесть вершин ячейки заявки i: layer 0 — «освещаемое» (левая половина текстуры), 1 — «свечение» (правая). */
    private static void cell(int i, int layer) {
        int size = 32 * rK[i], o = i * 12;
        float x0 = (rX[i] + layer * HALF) * 2F / AW - 1, x1 = x0 + size * 2F / AW, y0 = rY[i] * 2F / AH - 1, y1 = y0 + size * 2F / AH;
        vert(x0, y0, -E, -E, o, layer);
        vert(x1, y0, E, -E, o, layer);
        vert(x1, y1, E, E, o, layer);
        vert(x0, y0, -E, -E, o, layer);
        vert(x1, y1, E, E, o, layer);
        vert(x0, y1, -E, E, o, layer);
    }

    /**
     * Конец точки линзы: запросы видимости машин (MachineCull — то же состояние OpenGL), ячейки заявок в свою текстуру,
     * затем «свечение» всех машин одним вызовом. Состояние OpenGL возвращается как было.
     */
    static void flush() {
        boolean cull = MachineCull.waiting();
        if (rn == 0 && !cull) {
            return;
        }
        long t0 = System.nanoTime();
        try {
            boolean cells = rn > 0 && place();
            int verts = 0;
            if (cells) {
                DATA.clear();
                for (int i = 0; i < rn; i++) {
                    cell(i, 0);
                    verts += VERTS;
                    if (rF[i * 12 + 9] > 0) {
                        cell(i, 1);
                        verts += VERTS;
                    }
                }
                DATA.flip();
            }
            if (gl(cells, verts, cull)) {
                long f = FieldOrder.frame();
                for (int i = 0; i < rn; i++) {
                    Cell c = rCell[i];
                    c.x = rX[i];
                    c.y = rY[i];
                    c.size = 32 * rK[i];
                    c.made = f;
                    c.lift = rL[i];
                    dbgPixels += (long) c.size * c.size * (rF[i * 12 + 9] > 0 ? 2 : 1);
                }
                dbgFrames++;
                dbgCells += rn;
                glow(f);
            }
        } catch (Throwable t) { // сбой линз не должен выключать точку линзы поля (FieldOrder)
            fail("the lens point failed", t);
            MachineCull.off(t);
        }
        for (int i = 0; i < rn; i++) {
            rCell[i] = null;
            rMv[i] = null;
        }
        rn = 0;
        dbgNs += System.nanoTime() - t0;
    }

    /**
     * «Свечение» линз сложением, одним вызовом: вершины переводятся в координаты вида на процессоре (матрица вида —
     * единичная). Только у излучателей, чьё «освещаемое» нарисовано в этом кадре: иначе свечение легло бы на картинку
     * текстуры плиты, в которой оно уже есть.
     */
    private static void glow(long f) {
        int n = 0;
        for (int i = 0; i < rn; i++) {
            if (rF[i * 12 + 9] > 0 && rCell[i].based == f) {
                n++;
            }
        }
        if (n == 0) {
            return;
        }
        float lastX = OpenGlHelper.lastBrightnessX, lastY = OpenGlHelper.lastBrightnessY;
        OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, 240F, 240F);
        GlStateManager.pushMatrix();
        GlStateManager.loadIdentity();
        GlStateManager.enableTexture2D();
        GlStateManager.disableLighting();
        GlStateManager.disableCull();
        FieldOrder.glowOn(GlStateManager.SourceFactor.ONE, GlStateManager.DestFactor.ONE);
        GlStateManager.depthMask(false);
        // чуть ближе «освещаемого» (его вершины считала видеокарта, эти — процессор): выше него ещё на один подъём и на
        // три шага глубины; без сдвига «по наклону» — см. base
        GlStateManager.doPolygonOffset(0F, -6F);
        GlStateManager.enablePolygonOffset();
        GlStateManager.bindTexture(tex);
        GlStateManager.color(1F, 1F, 1F, 1F);
        try {
            Tessellator tess = Tessellator.getInstance();
            BufferBuilder buf = tess.getBuffer();
            buf.begin(GL11.GL_QUADS, DefaultVertexFormats.POSITION_TEX);
            float a = 8 - Q, b = 8 + Q;
            for (int i = 0; i < rn; i++) {
                Cell c = rCell[i];
                if (rF[i * 12 + 9] <= 0 || c.based != f) {
                    continue;
                }
                float up = c.baseLift + c.lift;
                float in = c.size / 64F, y = rCeil[i] ? CEIL_Y - up : FLOOR_Y + up;
                float u0 = (c.x + HALF + in) / AW, u1 = (c.x + HALF + c.size - in) / AW, v0 = (c.y + in) / AH, v1 = (c.y + c.size - in) / AH;
                FloatBuffer m = rMv[i];
                eye(buf, m, a, y, a, u0, v0);
                eye(buf, m, a, y, b, u0, v1);
                eye(buf, m, b, y, b, u1, v1);
                eye(buf, m, b, y, a, u1, v0);
                dbgGlow++;
            }
            tess.draw();
            RenderDebug.drew();
        } finally {
            GlStateManager.doPolygonOffset(0F, 0F);
            GlStateManager.disablePolygonOffset();
            GlStateManager.depthMask(true);
            FieldOrder.glowOff();
            GlStateManager.enableCull();
            GlStateManager.enableLighting();
            GlStateManager.popMatrix();
            OpenGlHelper.setLightmapTextureCoords(OpenGlHelper.lightmapTexUnit, lastX, lastY);
        }
    }

    private static void eye(BufferBuilder buf, FloatBuffer m, float x, float y, float z, float u, float v) {
        buf.pos(m.get(0) * x + m.get(4) * y + m.get(8) * z + m.get(12), m.get(1) * x + m.get(5) * y + m.get(9) * z + m.get(13),
                m.get(2) * x + m.get(6) * y + m.get(10) * z + m.get(14)).tex(u, v).endVertex();
    }

    // --- OpenGL: своя программа, своя текстура ---

    /**
     * Работа со своим состоянием OpenGL в точке линзы: запросы видимости (в кадр, без записи цвета и глубины) и ячейки
     * линз (в свою текстуру). Что меняется — запоминается по-настоящему (не из кэша GlStateManager) и возвращается.
     * Порядок, проверенный линзой поля (FieldLens) с Actinium: смешивание переключается ДО привязки своего буфера кадра
     * (Actinium по нему подбирает проход шейдерпака), на выходе — буфер кадра, затем программа, затем остальное.
     * true — ячейки посчитаны.
     */
    private static boolean gl(boolean cells, int verts, boolean cull) {
        int wasProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int wasVao = GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING);
        int wasArray = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int wasDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        boolean wasBlend = GL11.glIsEnabled(GL11.GL_BLEND), wasDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST), wasCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean wasAlpha = GL11.glIsEnabled(GL11.GL_ALPHA_TEST), wasScissor = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        boolean wasMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int wasFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        boolean own = false, view = false, done = false;
        try {
            if (cull) {
                MachineCull.queries();
            }
            if (cells) {
                try {
                    if (program == 0) {
                        build();
                    }
                    if (tex == 0) {
                        target();
                    }
                    VIEW.clear();
                    GlStateManager.glGetInteger(GL11.GL_VIEWPORT, VIEW);
                    GL11.glDisable(GL11.GL_BLEND);
                    GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
                    own = true;
                    GL11.glViewport(0, 0, AW, AH);
                    view = true;
                    GL11.glDisable(GL11.GL_DEPTH_TEST);
                    GL11.glDepthMask(false);
                    GL11.glDisable(GL11.GL_CULL_FACE);
                    GL11.glDisable(GL11.GL_ALPHA_TEST); // иначе точки вокруг выемки (прозрачность 0) не записались бы
                    GL11.glDisable(GL11.GL_SCISSOR_TEST);
                    GL20.glUseProgram(program);
                    GL20.glUniform1f(uT, time);
                    GL30.glBindVertexArray(vao);
                    GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
                    GL15.glBufferData(GL15.GL_ARRAY_BUFFER, DATA, GL15.GL_STREAM_DRAW);
                    GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, verts);
                    RenderDebug.drew();
                    done = true;
                } catch (Throwable t) {
                    fail("drawing into their own texture failed", t);
                }
            }
        } finally {
            if (own) {
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, wasDraw);
            }
            GL20.glUseProgram(wasProgram);
            GL30.glBindVertexArray(wasVao);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, wasArray);
            if (view) {
                GL11.glViewport(VIEW.get(0), VIEW.get(1), VIEW.get(2), VIEW.get(3));
            }
            GL11.glDepthFunc(wasFunc);
            GL11.glDepthMask(wasMask);
            set(GL11.GL_DEPTH_TEST, wasDepth);
            set(GL11.GL_CULL_FACE, wasCull);
            set(GL11.GL_ALPHA_TEST, wasAlpha);
            set(GL11.GL_SCISSOR_TEST, wasScissor);
            set(GL11.GL_BLEND, wasBlend);
        }
        return done;
    }

    private static void set(int cap, boolean on) {
        if (on) {
            GL11.glEnable(cap);
        } else {
            GL11.glDisable(cap);
        }
    }

    /** Своя текстура (обе половины) и буфер кадра над ней. Привязки текстуры блока 0 и буфера кадра возвращает. */
    private static void target() {
        int wasUnit = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int wasTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        int wasPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        int wasDraw = GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING);
        int id = 0, fb = 0;
        try {
            if (wasPbo != 0) { // чужой буфер пикселей, останься он привязан, подменил бы данные новой текстуры
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
            }
            id = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_RGBA8, AW, AH, 0, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, (ByteBuffer) null);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
            fb = GL30.glGenFramebuffers();
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fb);
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, id, 0);
            int status = GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                throw new IllegalStateException(String.format(Locale.ROOT, "framebuffer status 0x%X", status));
            }
            tex = id;
            fbo = fb;
            RenderDebug.always(null, "emitter lenses: texture " + id + " (" + AW + "x" + AH + ") and framebuffer " + fb + " are built");
        } catch (RuntimeException e) {
            if (fb != 0) {
                GL30.glDeleteFramebuffers(fb);
            }
            if (id != 0) {
                GL11.glDeleteTextures(id);
            }
            throw e;
        } finally {
            GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, wasDraw);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, wasTex);
            if (wasPbo != 0) {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, wasPbo);
            }
            GL13.glActiveTexture(wasUnit);
        }
    }

    private static final String VS = "#version 120\n"
            + "attribute vec2 aPos;\nattribute vec2 aPlane;\nattribute vec3 aCam;\nattribute vec3 aSt;\nattribute vec3 aCore;\nattribute vec4 aM;\n"
            + "varying vec2 vP;\nvarying vec3 vCam;\nvarying vec3 vSt;\nvarying vec3 vCore;\nvarying vec4 vM;\n"
            + "void main(){\n vP=aPlane;\n vCam=aCam;\n vSt=aSt;\n vCore=aCore;\n vM=aM;\n gl_Position=vec4(aPos,0.,1.);\n}\n";
    private static final String[] ATTRS = {"aPos", "aPlane", "aCam", "aSt", "aCore", "aM"};
    private static final int[] SIZES = {2, 2, 3, 3, 3, 4};

    /**
     * Текст шейдера линзы из ресурсов мода: таблица выемки подставлена, пояснения убраны (в них не латиница — не всякий
     * драйвер её терпит в тексте GLSL 1.20).
     */
    private static String fragment() throws java.io.IOException {
        String src;
        try (InputStream in = Minecraft.getMinecraft().getResourceManager().getResource(new ResourceLocation("matterrebirth", "shaders/emitter_lens.fsh")).getInputStream()) {
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] part = new byte[4096];
            for (int r; (r = in.read(part)) > 0; ) {
                out.write(part, 0, r);
            }
            src = new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
        StringBuilder hw = new StringBuilder("    return ");
        for (int j = 0; j < HW.length; j++) {
            hw.append(j < HW.length - 1 ? "j < " + (j + 1) + ".0 ? " + HW[j] + ".0 : " : HW[j] + ".0;");
        }
        if (!src.contains("//HW")) {
            throw new IllegalStateException("the lens shader has no place for the table of the recess");
        }
        src = src.replace("//HW", hw.toString());
        StringBuilder sb = new StringBuilder(src.length());
        for (String line : src.split("\n")) {
            int c = line.indexOf("//");
            String code = c < 0 ? line : line.substring(0, c);
            for (int i = 0; i < code.length(); i++) {
                char ch = code.charAt(i);
                if (ch != '\r') {
                    sb.append(ch >= 32 && ch < 127 || ch == '\t' ? ch : ' ');
                }
            }
            sb.append('\n');
        }
        return sb.toString();
    }

    private static int shader(int type, String src) {
        int sh = GL20.glCreateShader(type);
        GL20.glShaderSource(sh, src);
        GL20.glCompileShader(sh);
        if (GL20.glGetShaderi(sh, GL20.GL_COMPILE_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetShaderInfoLog(sh, 2048);
            GL20.glDeleteShader(sh);
            throw new IllegalStateException((type == GL20.GL_VERTEX_SHADER ? "vertex" : "fragment") + " shader did not compile: " + log.trim());
        }
        return sh;
    }

    private static int link(String vs, String fs) {
        int v = shader(GL20.GL_VERTEX_SHADER, vs), f;
        try {
            f = shader(GL20.GL_FRAGMENT_SHADER, fs);
        } catch (RuntimeException e) {
            GL20.glDeleteShader(v);
            throw e;
        }
        int p = GL20.glCreateProgram();
        GL20.glAttachShader(p, v);
        GL20.glAttachShader(p, f);
        for (int i = 0; i < ATTRS.length; i++) {
            GL20.glBindAttribLocation(p, i, ATTRS[i]);
        }
        GL20.glLinkProgram(p);
        GL20.glDeleteShader(v);
        GL20.glDeleteShader(f);
        if (GL20.glGetProgrami(p, GL20.GL_LINK_STATUS) == GL11.GL_FALSE) {
            String log = GL20.glGetProgramInfoLog(p, 2048);
            GL20.glDeleteProgram(p);
            throw new IllegalStateException("program did not link: " + log.trim());
        }
        return p;
    }

    /**
     * Программа линзы (сначала GLSL 120 — Actinium сам переводит его на 330; не собрался — 330 core), массив вершин и
     * буфер. Вызывается, когда привязки программы, массива и буфера уже запомнены (gl) — их вернёт вызывающий.
     */
    private static void build() throws java.io.IOException {
        String fs = fragment(), first;
        int p;
        try {
            p = link(VS, fs);
            variant = "120";
        } catch (IllegalStateException e) {
            first = e.getMessage();
            try {
                p = link(FieldLens.core(VS, true), FieldLens.core(fs, false));
                variant = "330 core";
                RenderDebug.always(null, "emitter lenses: GLSL 120 was refused (" + first + "), GLSL 330 core is used");
            } catch (IllegalStateException e2) {
                throw new IllegalStateException("GLSL 120: " + first + "; GLSL 330 core: " + e2.getMessage());
            }
        }
        uT = GL20.glGetUniformLocation(p, "uT");
        vao = GL30.glGenVertexArrays();
        GL30.glBindVertexArray(vao);
        vbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        long at = 0;
        for (int i = 0; i < SIZES.length; i++) {
            GL20.glEnableVertexAttribArray(i);
            GL20.glVertexAttribPointer(i, SIZES[i], GL11.GL_FLOAT, false, FLOATS * 4, at);
            at += SIZES[i] * 4L;
        }
        program = p;
        RenderDebug.always(null, "emitter lenses: program built, GLSL " + variant + ", time uniform " + uT);
    }
}
