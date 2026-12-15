package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraft.client.shader.Framebuffer;
import net.minecraftforge.client.event.RenderWorldLastEvent;
import net.minecraftforge.fml.common.Mod;
import net.minecraftforge.fml.common.eventhandler.EventPriority;
import net.minecraftforge.fml.common.eventhandler.SubscribeEvent;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GLContext;

import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.IntBuffer;
import java.util.IdentityHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 5н-7: преломление поля удержания (раскадровка v7, shellLensMat). Когда всё, что ЗА полем, уже нарисовано, а всё, что
 * перед ним, ещё нет (точку в кадре держит FieldOrder: конец непрозрачной части, до стекла, воды и частиц),
 * прямоугольник кадра вокруг поля копируется в свою текстуру, и оболочка поля рисуется ещё раз своей программой: каждый
 * её пиксель берёт цвет из копии со сдвигом вдоль нормали. С шейдерпаком это середина его конвейера: кадр там яркий
 * (HDR) и с несколькими выходами, поэтому копия — RGBA16F, а рисует линза через свой буфер кадра с одним выходом — тем
 * же цветом и той же глубиной (ClaudeDevEnv notes/actinium-refraction.md). Если точка FieldOrder не сработала, линза
 * рисуется по-старому, в конце кадра (RenderWorldLastEvent), — тогда стекло камеры гнётся вместе с картинкой. Формула силы и
 * направления сдвига — из раскадровки без изменений; расстояния до кромок и рябь считает FieldShell.shade (те же числа,
 * что у свечения), сюда они приходят по вершинам.
 *
 * Сдвиг привязан к миру, а не к экрану: в раскадровке он 2,2 % высоты кадра на единицу силы при её камере (71,9 px до
 * машины, угол 32°) — это 0,907 px модели = 0,0567 блока; здесь он уменьшается с расстоянием, как всё остальное.
 *
 * Всё состояние OpenGL, которое трогает линза, читается перед отрисовкой и возвращается после неё. Любая ошибка
 * (программа не собралась, вызов не прошёл) выключает линзу до перезапуска игры одной строкой в журнале — поле
 * остаётся без преломления.
 */
@SideOnly(Side.CLIENT)
@Mod.EventBusSubscriber(modid = MatterRebirth.MOD_ID, value = Side.CLIENT)
public final class FieldLens {

    private FieldLens() {
    }

    /** Сдвиг в блоках на единицу силы (см. выше). */
    private static final float K = 0.0567F;
    /**
     * Запас прямоугольника копии: сдвиг не больше |dir| 1,31 · сила S_MAX · 1,5 (красный канал). Сила: кромка срыва 1,3 +
     * дрожь 1,1 + рябь 0,7 = 3,1 — больше не бывает (деструктор: 0,9 + 1,4); выборка за прямоугольником прижимается к его краю.
     */
    private static final float S_MAX = 3.2F, DIR_MAX = 1.31F;
    private static final int MAX = 4;
    /**
     * Линза закрывает ВСЁ свечение оболочки с запасом: свечение ярче всего как раз по контуру, и пиксель контура, не попавший
     * под линзу, остаётся несдвинутой «леской» по настоящей границе модели. Расхождение растеризации свечения и линзы: в своей
     * точке кадра — дрожание кадра шейдерпака (до половины пикселя) и округление, в конце кадра с паком — ещё и его сглаживание.
     */
    private static final float RIM_PX = 2.5F, RIM_MID_PX = 1.0F;
    /**
     * ПРАВИЛО (15.12, замечание Антона по записи вплотную к полю): у поля нет жёсткой оптической границы. Оболочка сдвигает
     * картинку в полную силу до самого контура, и без продолжения фон за полем ломался на контуре ступенькой — прямой
     * неподвижной линией по настоящей границе модели (с трёх блоков 1–3 пикселя, вплотную — около ста). Вокруг контура идёт
     * КАЙМА шириной FRINGE блока: каждый кадр находятся рёбра силуэта оболочки (у двух соседних граней одна к камере, другая
     * от неё), по каждому — полоса наружу по нормалям вершин. На полосе та же программа с теми же числами вершин ребра, сдвиг
     * умножен на h: 1 у контура (совпадает с оболочкой на том же ребре — стык непрерывен по построению) и 0 у внешнего края
     * (сдвига нет — стык с нетронутой картинкой тоже непрерывен). Кайма рисуется ПЕРЕД оболочкой: каймы внутренних силуэтов
     * (рука перед телом) оболочка перекрывает; там, где две каймы легли друг на друга, их сводит прозрачность (тоже h).
     * Внутри контура картинка не меняется. Ширина — выбор по кадрам раскадровки (0,075 / 0,125 / 0,19 блока, лист fringe_widths.jpg):
     * чем уже, тем меньше искажение выходит за оболочку, но при сдвиге больше ширины (сила > 1,1) фон у края гнётся круче.
     */
    private static final float FRINGE = 0.075F;

    /** Для /mrtest lens: 0 — как в игре; 1 — оболочка зелёным без сдвига, с тестом глубины; 2 — то же без теста глубины; 3 — сдвиг в полную силу по всей оболочке. */
    static int debugMode;

    private static final class Entry {
        FieldShell shell;
        final float[] mv = new float[16], pr = new float[16], mvp = new float[16];
        FloatBuffer dyn;
        double stamp;
        float aDiss, wInv, aForm, trem, wav, band, bandSel, time;
        boolean live;
    }

    /** Буферы оболочки на видеокарте и её границы (px модели от ступней). */
    private static final class Gpu {
        int vao, vboStatic, vboDyn, ibo, indices;
        float x0, y0, z0, x1, y1, z1;
        /** Кайма: рёбра оболочки (по 4 числа: две вершины и две грани), стороны граней в этом кадре, буфер полос. */
        int[] edges;
        boolean[] face;
        FloatBuffer fin;
        int finVao, finVbo;
    }

    private static final Entry[] Q = new Entry[MAX];
    private static int count;
    private static final Map<FieldShell, Gpu> GPU = new IdentityHashMap<>();
    private static final FloatBuffer FB16 = BufferUtils.createFloatBuffer(16);

    private static boolean failed;
    private static String reason = "";
    private static int program, texId, depthId, texW, texH;
    private static boolean texHdr;
    /** Свой буфер кадра для середины конвейера шейдерпака: вложения — чужие цвет и глубина (имена и вид на момент сборки). */
    private static int fbo, fboCol, fboDepth, fboDepthType;
    /** Середина кадра линзе не далась (буфер пака не тот): до перезапуска — в конце кадра. */
    private static boolean midOff;
    /** Где линза рисовала в последний раз: в своей точке кадра или в его конце; через свой буфер кадра или прямо. */
    private static String place = "nowhere yet";
    /** Копия глубины кадра берётся (первая копия прошла без ошибки OpenGL); иначе преломление идёт без защиты от затягивания. */
    private static boolean depthOk = true, depthTried;
    private static String variant = "none";
    private static int uProj, uMv, uInv, uRect, uK, uA, uB, uM, uG, uF;
    private static boolean vaoOk, capsRead, timerOk;

    // --- замеры для /mrtest lens (мс процессора и видеокарты на свой код) ---

    static boolean dbgOn;
    static int dbgFrames, dbgEntries, dbgGpuN;
    /** Кайма: рёбер силуэта за все кадры замера и время процессора на их поиск. */
    static long dbgFinEdges, dbgFinNs;
    static long dbgCpuNs, dbgQueueNs, dbgCopyNs, dbgDrawNs, dbgSamples, dbgRectPx;
    private static boolean infoPending;
    private static int[] qCopy, qDraw, qSamp;
    private static int qHead, qTail;
    /** Открытые запросы времени и пикселей: при ошибке посреди отрисовки их закрывает finally. */
    private static boolean qTime, qSamples;

    static void dbgReset() {
        dbgFrames = dbgEntries = dbgGpuN = 0;
        dbgCpuNs = dbgQueueNs = dbgCopyNs = dbgDrawNs = dbgSamples = dbgRectPx = dbgFinEdges = dbgFinNs = 0;
        infoPending = true;
        qTail = qHead; // замеры, начатые до сброса, в новый счёт не идут
    }

    /** «ok, GLSL 120» или причина, по которой линза выключена. */
    static String status() {
        return failed ? "OFF: " + reason : program == 0 ? "not used yet"
                : "ok, GLSL " + variant + ", drawn " + place + (vaoOk ? "" : ", no vertex array objects") + (depthOk ? "" : ", NO depth copy (things in front of the field are not protected)");
    }

    private static boolean warm;

    /**
     * Машина в кадре: программу линзы собрать заранее, в конце этого кадра, — её сборка (около 60 мс в прогоне 27) не
     * должна приходиться на первый кадр формирования или срыва поля.
     */
    static void warm() {
        warm = true;
    }

    /** Нужны ли линзе в этом кадре расстояния до кромок (FieldShell.Look.lens). */
    static boolean wanted() {
        return !failed && (dlx.matterrebirth.init.MRConfig.PERFORMANCE.fieldLens || debugMode != 0);
    }

    /**
     * Поле машины в этом кадре преломляет. Вызывает HoldField.render в прозрачном проходе, когда матрицы стоят на
     * оболочке (mv — вид модели в этот момент). lens — по три числа на вершину: до кромки срыва/волны, до кромки
     * формирования (FieldShell.NO_EDGE — кромки нет), сила ряби. stamp — время мира в секундах (кадр, к которому запись).
     */
    static void queue(FieldShell s, float[] lens, float[] mv, FieldShell.Look k, boolean destroy, boolean release, float trem, double stamp) {
        if (failed || count >= MAX) {
            return;
        }
        long t0 = System.nanoTime();
        Entry e = Q[count];
        if (e == null) {
            Q[count] = e = new Entry();
        }
        int n = s.nv * 3;
        if (e.dyn == null || e.dyn.capacity() < n) {
            e.dyn = BufferUtils.createFloatBuffer(n);
        }
        e.dyn.clear();
        e.dyn.put(lens, 0, n);
        e.dyn.flip();
        System.arraycopy(mv, 0, e.mv, 0, 16);
        FB16.clear();
        GlStateManager.getFloat(GL11.GL_PROJECTION_MATRIX, FB16);
        FB16.get(e.pr);
        e.shell = s;
        e.stamp = stamp;
        // раскадровка: amp = (деструктор ? 1,8 : 1,3) · (1 − soft · 0,4); soft = 1 только у отпускания готового клона
        float soft = release ? 1 : 0, amp = (destroy ? 1.8F : 1.3F) * (1 - soft * 0.4F);
        e.aDiss = k.diss < 0 ? 0 : destroy ? amp * 0.5F : amp * (1 - soft * 0.5F);
        e.wInv = 1 / (0.3F + soft * 0.6F);
        e.aForm = k.form >= 0 || k.cut >= 0 ? amp * k.fglow : 0;
        e.trem = trem;
        e.wav = destroy ? 1.4F : 0;
        e.band = k.band;
        e.bandSel = k.cut >= 0 ? 1 : 0;
        e.time = k.time;
        count++;
        dbgQueueNs += System.nanoTime() - t0;
    }

    /**
     * Точка линзы в кадре (FieldOrder): записи этого кадра рисуются сейчас. false — не вышло (буфер кадра шейдерпака не
     * тот), записи остаются до конца кадра.
     */
    static boolean flush(float partial, boolean mid) {
        int n = count;
        if (failed || n == 0 || mid && midOff) {
            return false;
        }
        long t0 = System.nanoTime();
        boolean ok = false;
        try {
            ok = draw(n, partial, mid);
        } catch (Throwable t) {
            fail(t.toString());
        }
        if (ok || !mid) {
            count = 0;
        }
        dbgCpuNs += System.nanoTime() - t0;
        return ok;
    }

    @SubscribeEvent(priority = EventPriority.LOWEST)
    public static void onRenderWorldLast(RenderWorldLastEvent event) {
        int n = count;
        count = 0;
        boolean seen = warm;
        warm = false;
        if (failed || n == 0 && !seen) {
            return;
        }
        long t0 = System.nanoTime();
        try {
            if (n == 0) {
                Minecraft mc = Minecraft.getMinecraft();
                Framebuffer fb = OpenGlHelper.isFramebufferEnabled() ? mc.getFramebuffer() : null;
                int w = fb != null ? fb.framebufferWidth : mc.displayWidth, h = fb != null ? fb.framebufferHeight : mc.displayHeight;
                if (w <= 0 || h <= 0 || program != 0 && texId != 0 && texW == w && texH == h && texHdr == RenderReplicator.shaderPackInUse()) {
                    return;
                }
                warmUp(w, h);
            } else {
                draw(n, event.getPartialTicks(), false);
            }
        } catch (Throwable t) {
            fail(t.toString());
        }
        dbgCpuNs += System.nanoTime() - t0;
    }

    private static void fail(String why) {
        failed = true;
        reason = why;
        RenderDebug.always(null, "field lens is off until the game restarts, the field is drawn without refraction: " + why);
    }

    private static void mul(float[] a, float[] b, float[] out) {
        for (int c = 0; c < 4; c++) {
            for (int r = 0; r < 4; r++) {
                out[c * 4 + r] = a[r] * b[c * 4] + a[4 + r] * b[c * 4 + 1] + a[8 + r] * b[c * 4 + 2] + a[12 + r] * b[c * 4 + 3];
            }
        }
    }

    private static Gpu bounds(FieldShell s) {
        Gpu g = GPU.get(s);
        if (g == null) {
            g = new Gpu();
            g.x0 = g.y0 = g.z0 = 1e9F;
            g.x1 = g.y1 = g.z1 = -1e9F;
            for (int i = 0; i < s.nv; i++) {
                float x = s.pos[i * 3], y = s.pos[i * 3 + 1], z = s.pos[i * 3 + 2];
                g.x0 = Math.min(g.x0, x);
                g.x1 = Math.max(g.x1, x);
                g.y0 = Math.min(g.y0, y);
                g.y1 = Math.max(g.y1, y);
                g.z0 = Math.min(g.z0, z);
                g.z1 = Math.max(g.z1, z);
            }
            GPU.put(s, g);
        }
        return g;
    }

    private static final int[] RECT = new int[4];

    private static boolean draw(int n, float partial, boolean mid) {
        Minecraft mc = Minecraft.getMinecraft();
        if (mc.world == null) {
            return true;
        }
        double now = (mc.world.getTotalWorldTime() + (double) partial) / 20;
        Framebuffer fb = OpenGlHelper.isFramebufferEnabled() ? mc.getFramebuffer() : null;
        int w = fb != null ? fb.framebufferWidth : mc.displayWidth, h = fb != null ? fb.framebufferHeight : mc.displayHeight;
        if (w <= 0 || h <= 0) {
            return true;
        }
        // прямоугольник копии: проекция границ оболочек на экран с запасом на самый большой сдвиг
        int rx0 = w, ry0 = h, rx1 = 0, ry1 = 0, live = 0;
        for (int i = 0; i < n; i++) {
            Entry e = Q[i];
            e.live = false;
            if (Math.abs(e.stamp - now) > 0.1) {
                continue; // запись не этого кадра (мир рисовали без события конца кадра)
            }
            mul(e.pr, e.mv, e.mvp);
            if (!rect(bounds(e.shell), e, w, h)) {
                continue;
            }
            e.live = true;
            live++;
            rx0 = Math.min(rx0, RECT[0]);
            ry0 = Math.min(ry0, RECT[1]);
            rx1 = Math.max(rx1, RECT[2]);
            ry1 = Math.max(ry1, RECT[3]);
        }
        if (live == 0 || rx1 - rx0 < 2 || ry1 - ry0 < 2) {
            return true;
        }
        if (!capsRead) {
            capsRead = true;
            vaoOk = GLContext.getCapabilities().OpenGL30;
            timerOk = GLContext.getCapabilities().OpenGL33;
        }

        // что линза меняет — запомнить по-настоящему (не из кэша GlStateManager) и вернуть в конце
        int wasProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int wasUnit = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int wasTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        int wasTex1 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int wasVao = vaoOk ? GL11.glGetInteger(GL30.GL_VERTEX_ARRAY_BINDING) : 0;
        int wasArray = GL11.glGetInteger(GL15.GL_ARRAY_BUFFER_BINDING);
        int wasElem = vaoOk ? 0 : GL11.glGetInteger(GL15.GL_ELEMENT_ARRAY_BUFFER_BINDING);
        boolean wasBlend = GL11.glIsEnabled(GL11.GL_BLEND), wasDepth = GL11.glIsEnabled(GL11.GL_DEPTH_TEST), wasCull = GL11.glIsEnabled(GL11.GL_CULL_FACE);
        boolean wasMask = GL11.glGetBoolean(GL11.GL_DEPTH_WRITEMASK);
        int wasFunc = GL11.glGetInteger(GL11.GL_DEPTH_FUNC);
        int wasSrc = GL11.glGetInteger(GL14.GL_BLEND_SRC_RGB), wasDst = GL11.glGetInteger(GL14.GL_BLEND_DST_RGB);
        int wasSrcA = GL11.glGetInteger(GL14.GL_BLEND_SRC_ALPHA), wasDstA = GL11.glGetInteger(GL14.GL_BLEND_DST_ALPHA);
        boolean pack = RenderReplicator.shaderPackInUse();
        // буфер кадра, в который сейчас рисуют: один выход (свой кадр Minecraft) — линза рисует прямо в него; несколько
        // (проход шейдерпака) — через свой буфер с его же цветом и глубиной, иначе испортила бы остальные выходы
        int wasDraw = vaoOk ? GL11.glGetInteger(GL30.GL_DRAW_FRAMEBUFFER_BINDING) : 0;
        boolean many = mid && wasDraw != 0 && GL11.glGetInteger(GL20.GL_DRAW_BUFFER0 + 1) != GL11.GL_NONE;
        int col = 0, colType = 0, dep = 0, depType = 0;
        if (many || infoPending && wasDraw != 0) {
            colType = GL30.glGetFramebufferAttachmentParameteri(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
            col = colType == GL11.GL_NONE ? 0 : GL30.glGetFramebufferAttachmentParameteri(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
            depType = GL30.glGetFramebufferAttachmentParameteri(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_TYPE);
            dep = depType == GL11.GL_NONE ? 0 : GL30.glGetFramebufferAttachmentParameteri(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_FRAMEBUFFER_ATTACHMENT_OBJECT_NAME);
        }
        if (infoPending) {
            infoPending = false;
            int format = 0;
            if (col != 0 && colType == GL11.GL_TEXTURE) {
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, col);
                format = GL11.glGetTexLevelParameteri(GL11.GL_TEXTURE_2D, 0, GL11.GL_TEXTURE_INTERNAL_FORMAT);
                GL11.glBindTexture(GL11.GL_TEXTURE_2D, wasTex);
            }
            RenderDebug.always(null, String.format(Locale.ROOT, "field lens %s: frame %dx%d, bound framebuffer %s (Minecraft's own %s), %s, color attachment 0: %s %d format 0x%X, "
                            + "depth attachment: %s %d, shader pack %s, program in use %d, depth test %s (func 0x%X, write %s), blend %s, vertex array objects %s",
                    mid ? "at its point in the frame" : "at the end of the world pass", w, h, vaoOk ? String.valueOf(wasDraw) : "?", fb != null ? String.valueOf(fb.framebufferObject) : "none",
                    many ? "several outputs" : "one output", colType == GL11.GL_TEXTURE ? "texture" : colType == GL11.GL_NONE ? "none" : "not a texture", col,
                    format, depType == GL11.GL_TEXTURE ? "texture" : depType == GL11.GL_NONE ? "none" : "not a texture", dep,
                    pack ? "in use" : "not in use", wasProgram, wasDepth ? "on" : "off", wasFunc, wasMask ? "on" : "off", wasBlend ? "on" : "off",
                    vaoOk ? "yes" : "no"));
        }
        if (many && (colType != GL11.GL_TEXTURE || col == 0 || dep == 0)) {
            midOff = true;
            RenderDebug.always(null, "field lens: the shader pack's framebuffer has no color texture or no depth to draw through; the lens goes back to the end of the frame until the game restarts");
            GL13.glActiveTexture(wasUnit);
            return false;
        }
        boolean timing = dbgOn && timerOk;
        boolean own = false;
        try {
            if (program == 0) {
                build();
            }
            if (timing) {
                harvest();
                timing = qHead - qTail < qCopy.length;
            }
            // копия кадра (с шейдерпаком кадр в середине конвейера ярче 1 — копия не должна его обрезать)
            textures(w, h, pack);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, texId);
            int q = qHead % (qCopy == null ? 1 : qCopy.length);
            if (timing) {
                GL15.glBeginQuery(GL33.GL_TIME_ELAPSED, qCopy[q]);
                qTime = true;
            }
            GL11.glCopyTexSubImage2D(GL11.GL_TEXTURE_2D, 0, rx0, ry0, rx0, ry0, rx1 - rx0, ry1 - ry0);
            // глубина того же прямоугольника: предмет перед полем (стойка, рука) в линзу не затягивается
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, depthId);
            if (depthOk) {
                if (!depthTried) { // первая копия глубины: прошла ли она, скажет только ошибка OpenGL
                    depthTried = true;
                    for (int i = 0; i < 16 && GL11.glGetError() != GL11.GL_NO_ERROR; i++) {
                        // чужие ошибки этого кадра — мимо
                    }
                    GL11.glCopyTexSubImage2D(GL11.GL_TEXTURE_2D, 0, rx0, ry0, rx0, ry0, rx1 - rx0, ry1 - ry0);
                    int err = GL11.glGetError();
                    if (err != GL11.GL_NO_ERROR) {
                        depthOk = false;
                        RenderDebug.always(null, String.format(Locale.ROOT, "field lens: the depth of the frame cannot be copied (OpenGL error 0x%X), "
                                + "refraction goes on without the guard for things in front of the field", err));
                    }
                } else {
                    GL11.glCopyTexSubImage2D(GL11.GL_TEXTURE_2D, 0, rx0, ry0, rx0, ry0, rx1 - rx0, ry1 - ry0);
                }
            }
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            if (timing) {
                GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
                qTime = false;
            }

            // смешивание гасится ДО своего буфера кадра: Actinium по нему заново выбирает проход шейдерпака и мог бы
            // вернуть его буфер с несколькими выходами. Дальше до отрисовки BLEND и TEXTURE_2D не переключать
            // Смешивание теперь ВКЛЮЧЕНО на всю линзу (прозрачность каймы); оболочка пишет альфу 1 — для неё это то же, что без
            // смешивания. Включается здесь же, до своего буфера и программы, и до выхода не трогается
            GL14.glBlendFuncSeparate(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA, GL11.GL_ONE, GL11.GL_ONE_MINUS_SRC_ALPHA);
            GL11.glEnable(GL11.GL_BLEND);
            if (many) {
                if (!target(col, dep, depType, w, h)) {
                    GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, wasDraw);
                    midOff = true;
                    RenderDebug.always(null, "field lens: its own framebuffer over the shader pack's color and depth is not complete; the lens goes back to the end of the frame until the game restarts");
                    return false;
                }
                own = true;
            }
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL11.glDepthMask(false);
            GL11.glDepthFunc(GL11.GL_LEQUAL);
            if (debugMode == 2) {
                GL11.glDisable(GL11.GL_DEPTH_TEST);
            } else {
                GL11.glEnable(GL11.GL_DEPTH_TEST);
            }
            GL20.glUseProgram(program);
            GL20.glUniform2f(uInv, 1F / w, 1F / h);
            GL20.glUniform4f(uRect, (rx0 + 0.5F) / w, (ry0 + 0.5F) / h, (rx1 - 0.5F) / w, (ry1 - 0.5F) / h);
            if (timing) {
                GL15.glBeginQuery(GL15.GL_SAMPLES_PASSED, qSamp[q]);
                qSamples = true;
                GL15.glBeginQuery(GL33.GL_TIME_ELAPSED, qDraw[q]);
                qTime = true;
            }
            boolean tint = debugMode == 1 || debugMode == 2;
            for (int i = 0; i < n; i++) {
                Entry e = Q[i];
                if (!e.live) {
                    continue;
                }
                Gpu g = GPU.get(e.shell);
                if (g.vboStatic == 0) {
                    upload(e.shell, g);
                }
                if (vaoOk) {
                    GL30.glBindVertexArray(g.vao);
                } else {
                    pointers(g);
                }
                GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, g.vboDyn);
                GL15.glBufferData(GL15.GL_ARRAY_BUFFER, e.dyn, GL15.GL_STREAM_DRAW);
                FB16.clear();
                FB16.put(e.pr).flip();
                OpenGlHelper.glUniformMatrix4(uProj, false, FB16);
                FB16.clear();
                FB16.put(e.mv).flip();
                OpenGlHelper.glUniformMatrix4(uMv, false, FB16);
                GL20.glUniform2f(uK, K * 0.5F * e.pr[0], K * 0.5F * e.pr[5]);
                GL20.glUniform4f(uA, e.aDiss, e.wInv, e.aForm, e.trem);
                GL20.glUniform4f(uB, e.wav, e.band, e.time, e.bandSel);
                // оболочка линзы шире свечения поля (см. RIM_PX): в конце кадра с шейдерпаком — на RIM_PX пикселя (сглаживание
                // пака размывает светящийся край за геометрию, прогон 27), иначе — на RIM_MID_PX
                GL20.glUniform2f(uG, (pack && !mid ? RIM_PX : RIM_MID_PX) * 2 / (Math.abs(e.pr[5]) * h), depthOk ? 1 : 0);
                GL20.glUniform1f(uF, FRINGE);
                if (!tint) { // кайма по силуэту — до оболочки (см. FRINGE)
                    long f0 = System.nanoTime();
                    int fv = fins(e.shell, g, e);
                    dbgFinNs += System.nanoTime() - f0;
                    dbgFinEdges += fv / 6;
                    if (fv > 0) {
                        finPointers(g);
                        GL20.glUniform2f(uM, debugMode, 2);
                        GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, fv);
                        GL20.glDisableVertexAttribArray(3);
                        if (vaoOk) {
                            GL30.glBindVertexArray(g.vao);
                        } else {
                            pointers(g);
                        }
                    }
                }
                GL20.glVertexAttrib1f(3, 0F); // у вершин оболочки aFin = 0
                // сначала дальняя сторона оболочки, потом ближняя — ближняя ложится поверх (в раскадровке их разводит запись глубины)
                for (int side = tint ? 1 : 0; side < 2; side++) {
                    GL20.glUniform2f(uM, debugMode, side);
                    GL11.glDrawElements(GL11.GL_TRIANGLES, g.indices, GL11.GL_UNSIGNED_INT, 0L);
                }
                if (!vaoOk) {
                    for (int a = 0; a < 3; a++) {
                        GL20.glDisableVertexAttribArray(a);
                    }
                }
            }
            if (timing) {
                GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
                qTime = false;
                GL15.glEndQuery(GL15.GL_SAMPLES_PASSED);
                qSamples = false;
                qHead++;
            }
            dbgFrames++;
            dbgEntries += live;
            dbgRectPx += (long) (rx1 - rx0) * (ry1 - ry0);
            place = (mid ? "at its point in the frame" : "at the END of the frame (glass in front of the field bends)") + (own ? ", through its own framebuffer" : "");
        } finally {
            if (qTime) { // ошибка посреди замера: открытый запрос сломал бы и замер поля в HoldField
                qTime = false;
                GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
            }
            if (qSamples) {
                qSamples = false;
                GL15.glEndQuery(GL15.GL_SAMPLES_PASSED);
            }
            // порядок выхода: буфер кадра, затем программа (Actinium по ней сам вернёт проход шейдерпака), затем остальное
            if (own) {
                GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, wasDraw);
            }
            GL20.glUseProgram(wasProgram);
            if (vaoOk) {
                GL30.glBindVertexArray(wasVao);
            } else {
                GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, wasElem);
            }
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, wasArray);
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, wasTex1);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, wasTex);
            GL13.glActiveTexture(wasUnit);
            GL11.glDepthFunc(wasFunc);
            GL11.glDepthMask(wasMask);
            set(GL11.GL_DEPTH_TEST, wasDepth);
            set(GL11.GL_CULL_FACE, wasCull);
            GL14.glBlendFuncSeparate(wasSrc, wasDst, wasSrcA, wasDstA);
            set(GL11.GL_BLEND, wasBlend);
        }
        return true;
    }

    /**
     * Свой буфер кадра привязан на запись, в нём цвет col и глубина dep чужого буфера (у шейдерпака выходов несколько,
     * линзе нужен один — цвет). Вложения меняются, только когда сменились имена (размер окна, перезагрузка пака).
     * false — буфер не собрался (на запись остаётся привязан он — вызывающий возвращает прежний).
     */
    private static boolean target(int col, int dep, int depType, int w, int h) {
        if (fbo == 0) {
            fbo = GL30.glGenFramebuffers();
            fboCol = fboDepth = 0;
        }
        GL30.glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, fbo);
        if (col == fboCol && dep == fboDepth && depType == fboDepthType) {
            return true;
        }
        GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0, GL11.GL_TEXTURE_2D, col, 0);
        if (depType == GL11.GL_TEXTURE) {
            GL30.glFramebufferRenderbuffer(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, 0);
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, dep, 0);
        } else {
            GL30.glFramebufferTexture2D(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL11.GL_TEXTURE_2D, 0, 0);
            GL30.glFramebufferRenderbuffer(GL30.GL_DRAW_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT, GL30.GL_RENDERBUFFER, dep);
        }
        int status = GL30.glCheckFramebufferStatus(GL30.GL_DRAW_FRAMEBUFFER);
        if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
            fboCol = fboDepth = 0;
            RenderDebug.always(null, String.format(Locale.ROOT, "field lens: framebuffer status 0x%X with color texture %d and depth %d", status, col, dep));
            return false;
        }
        fboCol = col;
        fboDepth = dep;
        fboDepthType = depType;
        RenderDebug.always(null, String.format(Locale.ROOT, "field lens: its own framebuffer %d is built over color texture %d and depth %d (%dx%d)", fbo, col, dep, w, h));
        return true;
    }

    /**
     * Текстуры копии кадра (цвет и глубина) под размер кадра; есть и того же размера — ничего не делает. Меняет привязки
     * текстур блоков 0 и 1 (вызывающий их возвращает), активным оставляет блок 0.
     */
    private static void textures(int w, int h, boolean hdr) {
        if (texId != 0 && texW == w && texH == h && texHdr == hdr) {
            return;
        }
        if (texId != 0) {
            GL11.glDeleteTextures(texId);
            GL11.glDeleteTextures(depthId);
            texId = depthId = 0;
        }
        // чужой буфер пикселей (PBO), останься он привязан, подменил бы данные новой текстуры
        int wasPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
        if (wasPbo != 0) {
            GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
        }
        try {
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            depthId = texture(GL14.GL_DEPTH_COMPONENT24, GL11.GL_DEPTH_COMPONENT, GL11.GL_UNSIGNED_INT, GL11.GL_NEAREST, w, h);
            far(w, h);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            texId = hdr ? texture(GL30.GL_RGBA16F, GL11.GL_RGBA, GL11.GL_FLOAT, GL11.GL_LINEAR, w, h)
                    : texture(GL11.GL_RGBA8, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, GL11.GL_LINEAR, w, h);
        } finally {
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            if (wasPbo != 0) {
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, wasPbo);
            }
        }
        texW = w;
        texH = h;
        texHdr = hdr;
    }

    /**
     * Машина в кадре, а линзе рисовать нечего: программу и текстуры копии завести заранее — их разовая цена (сборка
     * программы ~60 мс, заливка текстуры глубины — прогон 28: первый шаг формирования 0,36 мс на кадр вместо 0,09) не
     * должна приходиться на первый кадр кромки поля.
     */
    private static void warmUp(int w, int h) {
        int wasProgram = GL11.glGetInteger(GL20.GL_CURRENT_PROGRAM);
        int wasUnit = GL11.glGetInteger(GL13.GL_ACTIVE_TEXTURE);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        int wasTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE1);
        int wasTex1 = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        GL13.glActiveTexture(GL13.GL_TEXTURE0);
        try {
            if (program == 0) {
                build();
            }
            textures(w, h, RenderReplicator.shaderPackInUse());
        } finally {
            GL13.glActiveTexture(GL13.GL_TEXTURE1);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, wasTex1);
            GL13.glActiveTexture(GL13.GL_TEXTURE0);
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, wasTex);
            GL13.glActiveTexture(wasUnit);
            GL20.glUseProgram(wasProgram);
        }
    }

    /** Своя текстура размером с кадр на текущем текстурном блоке (остаётся привязанной). */
    private static int texture(int internal, int format, int type, int filter, int w, int h) {
        int id = GL11.glGenTextures();
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
        GL11.glTexImage2D(GL11.GL_TEXTURE_2D, 0, internal, w, h, 0, format, type, (ByteBuffer) null);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, filter);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
        GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
        return id;
    }

    /**
     * Текстура глубины (привязана) целиком «дальше всего»: если копия глубины молча не пройдёт (контекст без сообщений
     * об ошибках), защита просто никого не закроет, а не погасит всё преломление.
     */
    private static void far(int w, int h) {
        int rows = Math.min(h, 64);
        IntBuffer ones = BufferUtils.createIntBuffer(w * rows);
        for (int i = w * rows; i > 0; i--) {
            ones.put(-1);
        }
        // чужая раскладка распаковки (длина строки, пропуски) увела бы чтение за конец буфера — на время заливки своя
        int wasRow = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH), wasSkipR = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
        int wasSkipP = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS), wasAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
        GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
        GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
        try {
            for (int y = 0; y < h; y += rows) {
                ones.position(0);
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, y, w, Math.min(rows, h - y), GL11.GL_DEPTH_COMPONENT, GL11.GL_UNSIGNED_INT, ones);
            }
        } finally {
            GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, wasRow);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, wasSkipR);
            GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, wasSkipP);
            GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, wasAlign);
        }
    }

    private static void set(int cap, boolean on) {
        if (on) {
            GL11.glEnable(cap);
        } else {
            GL11.glDisable(cap);
        }
    }

    /** Прямоугольник оболочки на экране с запасом на сдвиг — в RECT; false — оболочка целиком за краем экрана. */
    private static boolean rect(Gpu g, Entry e, int w, int h) {
        float[] m = e.mvp;
        float minX = 1e9F, minY = 1e9F, maxX = -1e9F, maxY = -1e9F, near = 1e9F;
        boolean behind = false;
        for (int c = 0; c < 8; c++) {
            float x = (c & 1) == 0 ? g.x0 : g.x1, y = (c & 2) == 0 ? g.y0 : g.y1, z = (c & 4) == 0 ? g.z0 : g.z1;
            float cw = m[3] * x + m[7] * y + m[11] * z + m[15];
            if (cw < 0.1F) {
                behind = true; // угол у самой камеры или за ней: проекция не годится
                continue;
            }
            float px = ((m[0] * x + m[4] * y + m[8] * z + m[12]) / cw * 0.5F + 0.5F) * w, py = ((m[1] * x + m[5] * y + m[9] * z + m[13]) / cw * 0.5F + 0.5F) * h;
            minX = Math.min(minX, px);
            maxX = Math.max(maxX, px);
            minY = Math.min(minY, py);
            maxY = Math.max(maxY, py);
            near = Math.min(near, cw);
        }
        if (behind) {
            RECT[0] = RECT[1] = 0;
            RECT[2] = w;
            RECT[3] = h;
            return true;
        }
        float margin = (DIR_MAX * S_MAX * 1.5F * K + FRINGE) * 0.5F * Math.max(Math.abs(e.pr[0]) * w, Math.abs(e.pr[5]) * h) / near + 2;
        RECT[0] = Math.max(0, (int) Math.floor(minX - margin));
        RECT[1] = Math.max(0, (int) Math.floor(minY - margin));
        RECT[2] = Math.min(w, (int) Math.ceil(maxX + margin));
        RECT[3] = Math.min(h, (int) Math.ceil(maxY + margin));
        return RECT[2] > RECT[0] && RECT[3] > RECT[1];
    }

    // --- буферы оболочки ---

    private static void upload(FieldShell s, Gpu g) {
        FloatBuffer st = BufferUtils.createFloatBuffer(s.nv * 6);
        for (int i = 0; i < s.nv; i++) {
            st.put(s.pos[i * 3]).put(s.pos[i * 3 + 1]).put(s.pos[i * 3 + 2]).put(s.nor[i * 3]).put(s.nor[i * 3 + 1]).put(s.nor[i * 3 + 2]);
        }
        st.flip();
        int nq = s.quads.length / 4;
        IntBuffer ix = BufferUtils.createIntBuffer(nq * 6);
        for (int q = 0; q < nq; q++) {
            int a = s.quads[q * 4], b = s.quads[q * 4 + 1], c = s.quads[q * 4 + 2], d = s.quads[q * 4 + 3];
            ix.put(a).put(b).put(c).put(a).put(c).put(d);
        }
        ix.flip();
        g.indices = nq * 6;
        if (vaoOk) {
            g.vao = GL30.glGenVertexArrays();
            GL30.glBindVertexArray(g.vao);
        }
        g.vboStatic = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, g.vboStatic);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, st, GL15.GL_STATIC_DRAW);
        g.vboDyn = GL15.glGenBuffers();
        g.ibo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, g.ibo);
        GL15.glBufferData(GL15.GL_ELEMENT_ARRAY_BUFFER, ix, GL15.GL_STATIC_DRAW);
        if (vaoOk) {
            pointers(g);
        }
    }

    /** Рёбра оболочки: у каждого две вершины и две грани (вторая −1 — край сетки, силуэтом не бывает). Один раз на оболочку. */
    private static void edges(FieldShell s, Gpu g) {
        int nq = s.quads.length / 4;
        Map<Long, int[]> map = new java.util.HashMap<>(nq * 4);
        for (int q = 0; q < nq; q++) {
            for (int k = 0; k < 4; k++) {
                int a = s.quads[q * 4 + k], b = s.quads[q * 4 + (k + 1) % 4];
                if (a == b) {
                    continue;
                }
                long key = a < b ? (long) a << 32 | b : (long) b << 32 | a;
                int[] r = map.get(key);
                if (r == null) {
                    map.put(key, new int[]{a, b, q, -1});
                } else if (r[3] < 0) {
                    r[3] = q;
                }
            }
        }
        int[] out = new int[map.size() * 4];
        int n = 0;
        for (int[] r : map.values()) {
            if (r[3] >= 0) {
                System.arraycopy(r, 0, out, n, 4);
                n += 4;
            }
        }
        g.edges = java.util.Arrays.copyOf(out, n);
        g.face = new boolean[nq];
    }

    /**
     * Кайма этого кадра: полосы по рёбрам силуэта в буфере g.fin (на вершину 10 чисел: место, нормаль, расстояния до кромок
     * и рябь — как у вершины оболочки, и aFin: 0 — на контуре, 1 — внешний край). Возвращает число вершин (6 на ребро).
     */
    private static int fins(FieldShell s, Gpu g, Entry e) {
        if (g.edges == null) {
            edges(s, g);
        }
        // камера в координатах оболочки: uMv · p = 0
        float[] m = e.mv;
        float a = m[0], b = m[4], c = m[8], d = m[1], f = m[5], h = m[9], i = m[2], j = m[6], k = m[10];
        float det = a * (f * k - h * j) - b * (d * k - h * i) + c * (d * j - f * i);
        if (Math.abs(det) < 1e-12F) {
            return 0;
        }
        float tx = -m[12], ty = -m[13], tz = -m[14];
        float ex = ((f * k - h * j) * tx + (c * j - b * k) * ty + (b * h - c * f) * tz) / det;
        float ey = ((h * i - d * k) * tx + (a * k - c * i) * ty + (c * d - a * h) * tz) / det;
        float ez = ((d * j - f * i) * tx + (b * i - a * j) * ty + (a * f - b * d) * tz) / det;
        float[] p = s.pos;
        int[] qd = s.quads;
        boolean[] face = g.face;
        for (int q = 0, nq = face.length; q < nq; q++) {
            int v0 = qd[q * 4] * 3, v1 = qd[q * 4 + 1] * 3, v2 = qd[q * 4 + 2] * 3, v3 = qd[q * 4 + 3] * 3;
            float ux = p[v2] - p[v0], uy = p[v2 + 1] - p[v0 + 1], uz = p[v2 + 2] - p[v0 + 2];
            float wx = p[v3] - p[v1], wy = p[v3 + 1] - p[v1 + 1], wz = p[v3 + 2] - p[v1 + 2];
            face[q] = (uy * wz - uz * wy) * (ex - p[v0]) + (uz * wx - ux * wz) * (ey - p[v0 + 1]) + (ux * wy - uy * wx) * (ez - p[v0 + 2]) > 0;
        }
        int[] ed = g.edges;
        int n = 0;
        for (int t = 0; t < ed.length; t += 4) {
            if (face[ed[t + 2]] != face[ed[t + 3]]) {
                n++;
            }
        }
        if (n == 0) {
            return 0;
        }
        if (g.fin == null || g.fin.capacity() < n * 60) {
            g.fin = BufferUtils.createFloatBuffer(n * 60 + 6000);
        }
        FloatBuffer fb = g.fin;
        fb.clear();
        for (int t = 0; t < ed.length; t += 4) {
            if (face[ed[t + 2]] != face[ed[t + 3]]) {
                int v1 = ed[t], v2 = ed[t + 1];
                fin(fb, s, e, v1, 0);
                fin(fb, s, e, v2, 0);
                fin(fb, s, e, v1, 1);
                fin(fb, s, e, v2, 0);
                fin(fb, s, e, v2, 1);
                fin(fb, s, e, v1, 1);
            }
        }
        fb.flip();
        return n * 6;
    }

    private static void fin(FloatBuffer fb, FieldShell s, Entry e, int v, float out) {
        int o = v * 3;
        fb.put(s.pos[o]).put(s.pos[o + 1]).put(s.pos[o + 2]).put(s.nor[o]).put(s.nor[o + 1]).put(s.nor[o + 2]);
        fb.put(e.dyn.get(o)).put(e.dyn.get(o + 1)).put(e.dyn.get(o + 2)).put(out);
    }

    /** Буфер каймы залит и привязан: 0 — место, 1 — нормаль, 2 — расстояния до кромок и рябь, 3 — aFin. */
    private static void finPointers(Gpu g) {
        boolean fresh = g.finVbo == 0;
        if (fresh) {
            g.finVbo = GL15.glGenBuffers();
            if (vaoOk) {
                g.finVao = GL30.glGenVertexArrays();
            }
        }
        if (vaoOk) {
            GL30.glBindVertexArray(g.finVao);
        }
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, g.finVbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, g.fin, GL15.GL_STREAM_DRAW);
        if (fresh || !vaoOk) {
            GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 40, 0L);
            GL20.glVertexAttribPointer(1, 3, GL11.GL_FLOAT, false, 40, 12L);
            GL20.glVertexAttribPointer(2, 3, GL11.GL_FLOAT, false, 40, 24L);
            GL20.glVertexAttribPointer(3, 1, GL11.GL_FLOAT, false, 40, 36L);
            for (int a = 0; a < 3; a++) {
                GL20.glEnableVertexAttribArray(a);
            }
        }
        GL20.glEnableVertexAttribArray(3);
    }

    /** Откуда программа берёт вершины: 0 — место, 1 — нормаль (постоянный буфер), 2 — расстояния до кромок и рябь (буфер кадра). */
    private static void pointers(Gpu g) {
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, g.vboStatic);
        GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 24, 0L);
        GL20.glVertexAttribPointer(1, 3, GL11.GL_FLOAT, false, 24, 12L);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, g.vboDyn);
        GL20.glVertexAttribPointer(2, 3, GL11.GL_FLOAT, false, 12, 0L);
        for (int a = 0; a < 3; a++) {
            GL20.glEnableVertexAttribArray(a);
        }
        GL15.glBindBuffer(GL15.GL_ELEMENT_ARRAY_BUFFER, g.ibo);
    }

    // --- программа ---

    private static final String VS = "#version 120\n"
            + "attribute vec3 aPos;\nattribute vec3 aNor;\nattribute vec3 aDyn;\nattribute float aFin;\n"
            + "uniform mat4 uProj;\nuniform mat4 uMv;\nuniform vec2 uG;\nuniform float uF;\n"
            + "varying vec3 vN;\nvarying vec3 vE;\nvarying vec3 vW;\nvarying vec3 vD;\nvarying float vH;\n"
            + "void main(){\n"
            + " vec4 e=uMv*vec4(aPos,1.);\n vN=mat3(uMv)*aNor;\n"
            // шире на uG.x долей высоты кадра (на расстоянии вершины); внешний край каймы (aFin = 1) — ещё на uF блока
            + " e.xyz+=normalize(vN)*(uG.x*-e.z+aFin*uF);\n"
            + " vE=e.xyz;\n vW=aPos;\n vD=aDyn;\n vH=1.-aFin;\n"
            + " gl_Position=uProj*e;\n}\n";

    // формула — shellLensMat раскадровки: uA = (сила кромки срыва/волны, 1/ширина², сила кромки формирования, дрожь срыва),
    // uB = (бегущие волны деструктора, полоса перед фронтом, время в секундах, полоса считается от кромки формирования),
    // uM = (режим пробника, сторона оболочки: 0 — дальняя, 1 — ближняя), uG = (расширение оболочки, защита по глубине: 1 — есть)
    // at(): откуда брать цвет — со сдвигом, но если там предмет ближе самой линзы (глубина кадра меньше), то без сдвига
    // ПРАВИЛО (14.12): сдвиг задаёт НАРУЖНАЯ нормаль оболочки, одинаково для ближней и дальней стороны. На контуре стороны сходятся,
    // и сдвиг обязан совпасть: с переворотом нормали у дальней стороны он был там наибольшим и противоположным, и полоска дальней
    // стороны шириной в долю пикселя показывала по настоящему контуру чужой кусок картинки («леска», замечание Антона).
    private static final String FS = "#version 120\n"
            + "uniform sampler2D uScene;\nuniform sampler2D uDepth;\nuniform vec2 uG;\nuniform vec2 uInv;\nuniform vec4 uRect;\nuniform vec2 uK;\nuniform vec4 uA;\nuniform vec4 uB;\nuniform vec2 uM;\n"
            + "varying vec3 vN;\nvarying vec3 vE;\nvarying vec3 vW;\nvarying vec3 vD;\nvarying float vH;\n"
            + "vec2 at(vec2 uv,vec2 o){\n"
            + " vec2 p=clamp(uv+o,uRect.xy,uRect.zw);\n"
            + " return uG.y>.5&&texture2D(uDepth,p).r<gl_FragCoord.z-.00002?uv:p;\n}\n"
            + "void main(){\n"
            + " vec3 n=normalize(vN);\n"
            + " float away=dot(n,vE);\n"
            // сторона — только для порядка отрисовки; нормаль НЕ переворачивается (см. ниже); uM.y = 2 — кайма, у неё сторон нет
            + " if(uM.y<1.5&&(uM.y>.5?away>0.:away<=0.))discard;\n"
            + " float dd=vD.x,fd=vD.y;\n"
            + " if(dd<0.||fd<0.)discard;\n"
            + " vec2 uv=gl_FragCoord.xy*uInv;\n"
            + " if(uM.x>.5&&uM.x<2.5){gl_FragColor=vec4(texture2D(uScene,uv).rgb*vec3(.45,1.,.45)+vec3(0.,.1,0.),1.);return;}\n"
            + " float s=uA.w*(.6+.4*sin(vW.y*4.+uB.z*40.))+(1.-exp(-vD.z*.9))*.7;\n"
            + " s+=uA.x*exp(-dd*dd*uA.y)+uA.z*exp(-fd*fd/.3);\n"
            + " if(uB.x>0.){float w=.5+.5*sin(dd*16.-uB.z*14.);s+=uB.x*exp(-dd*dd/1.1)*w*w;}\n"
            + " if(uB.y>0.)s*=exp(-max(uB.w>.5?fd:dd,0.)/uB.y);\n"
            + " if(uM.x>2.5)s=1.;\n"
            + " if(s<.01)discard;\n"
            + " float rim=1.-abs(n.z);\n"
            + " vec2 dir=n.xy*(.35+.65*rim)+.22*vec2(sin(vW.y*3.1+uB.z*9.),cos(vW.x*2.7-uB.z*7.));\n"
            + " vec2 off=dir*s*vH*uK*gl_FragCoord.w;\n" // vH: у оболочки 1, по кайме падает до 0 у внешнего края
            + " vec3 c=vec3(texture2D(uScene,at(uv,off*1.5)).r,texture2D(uScene,at(uv,off)).g,texture2D(uScene,at(uv,off*.5)).b);\n"
            + " gl_FragColor=vec4(c,min(1.,vH*4.));\n}\n";

    /** Тот же текст для контекста без старого GLSL (core profile): версия 330. */
    static String core(String src, boolean vertex) {
        String s = src.replace("#version 120", "#version 330 core");
        if (vertex) {
            return s.replace("attribute ", "in ").replace("varying ", "out ");
        }
        return s.replace("varying ", "in ").replace("texture2D(", "texture(").replace("gl_FragColor", "fragColor").replace("void main()", "out vec4 fragColor;\nvoid main()");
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
        GL20.glBindAttribLocation(p, 0, "aPos");
        GL20.glBindAttribLocation(p, 1, "aNor");
        GL20.glBindAttribLocation(p, 2, "aDyn");
        GL20.glBindAttribLocation(p, 3, "aFin");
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

    /** Программа линзы: сначала старый GLSL 120 (обычный контекст; Actinium сам переводит его на 330), не собрался — 330 core. */
    private static void build() {
        String first;
        try {
            program = link(VS, FS);
            variant = "120";
        } catch (IllegalStateException e) {
            first = e.getMessage();
            try {
                program = link(core(VS, true), core(FS, false));
                variant = "330 core";
                RenderDebug.always(null, "field lens: GLSL 120 was refused (" + first + "), GLSL 330 core is used");
            } catch (IllegalStateException e2) {
                throw new IllegalStateException("GLSL 120: " + first + "; GLSL 330 core: " + e2.getMessage());
            }
        }
        uProj = GL20.glGetUniformLocation(program, "uProj");
        uMv = GL20.glGetUniformLocation(program, "uMv");
        uInv = GL20.glGetUniformLocation(program, "uInv");
        uRect = GL20.glGetUniformLocation(program, "uRect");
        uK = GL20.glGetUniformLocation(program, "uK");
        uA = GL20.glGetUniformLocation(program, "uA");
        uB = GL20.glGetUniformLocation(program, "uB");
        uM = GL20.glGetUniformLocation(program, "uM");
        uG = GL20.glGetUniformLocation(program, "uG");
        uF = GL20.glGetUniformLocation(program, "uF");
        GL20.glUseProgram(program);
        GL20.glUniform1i(GL20.glGetUniformLocation(program, "uScene"), 0);
        GL20.glUniform1i(GL20.glGetUniformLocation(program, "uDepth"), 1);
        RenderDebug.always(null, "field lens: program built, GLSL " + variant + ", uniforms " + uProj + " " + uMv + " " + uInv + " " + uRect + " " + uK + " " + uA + " " + uB + " " + uM + " " + uG);
    }

    // --- время видеокарты и число закрашенных пикселей ---

    private static void harvest() {
        if (qCopy == null) {
            qCopy = new int[8];
            qDraw = new int[8];
            qSamp = new int[8];
            for (int i = 0; i < 8; i++) {
                qCopy[i] = GL15.glGenQueries();
                qDraw[i] = GL15.glGenQueries();
                qSamp[i] = GL15.glGenQueries();
            }
        }
        while (qTail < qHead && GL15.glGetQueryObjecti(qSamp[qTail % 8], GL15.GL_QUERY_RESULT_AVAILABLE) != 0
                && GL15.glGetQueryObjecti(qDraw[qTail % 8], GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
            dbgCopyNs += GL33.glGetQueryObjectui64(qCopy[qTail % 8], GL15.GL_QUERY_RESULT);
            dbgDrawNs += GL33.glGetQueryObjectui64(qDraw[qTail % 8], GL15.GL_QUERY_RESULT);
            dbgSamples += GL15.glGetQueryObjecti(qSamp[qTail % 8], GL15.GL_QUERY_RESULT) & 0xFFFFFFFFL;
            dbgGpuN++;
            qTail++;
        }
    }
}
