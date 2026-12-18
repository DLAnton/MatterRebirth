package dlx.matterrebirth.client;

import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.client.renderer.OpenGlHelper;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.BufferUtils;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GLContext;

import java.nio.FloatBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Не рисовать то, чего камера видеть не может (Антон 18.12: «что не в кадре — не отрисовывается вовсе»). Машину вне поля
 * зрения игра и так не рисует (проверка коробки блочной сущности). Здесь — два случая, когда машина в поле зрения:
 *
 * 1. Камера за глухой задней стенкой. Стенка (z 14,5..16 модели) закрывает нутро капсулы целиком, если все лучи из
 *    камеры в нутро проходят через неё: углы нутра (x 0,5..15,5, y 2..30, z 0,5) из камеры проецируются на плоскость
 *    стенки внутрь её прямоугольника. Сбоку нутро видно через боковые стёкла — тогда рисуется. Считается на процессоре,
 *    без задержки. Не при развёртывании (ламели снаружи) и не в проходе теней шейдерпака (там «камера» — солнце).
 *
 * 2. Машина закрыта блоками (подземная база, стена). В точке линзы кадра (FieldOrder), когда непрозрачная часть кадра
 *    уже нарисована, видеокарта проверяет коробку машины, раздутую на 3 px: рисуется без записи цвета и глубины внутри
 *    запроса GL_SAMPLES_PASSED. Ответ читается в начале следующего кадра; «ни одной точки» — нутро машины не рисуется, пока
 *    ответ свеж (не старше трёх кадров). Нет свежего ответа — рисовать. Камера внутри коробки — видна без запроса.
 *    Запас в 3 px показывает коробку чуть раньше самой машины, когда та выходит из-за угла.
 *
 * Сбой запросов — они выключены до перезапуска игры, машины рисуются как раньше.
 */
@SideOnly(Side.CLIENT)
final class MachineCull {

    private MachineCull() {
    }

    static final int SHOWN = 0, BEHIND_BACK = 1, COVERED = 2;
    /** Для /mrtest load: выключить одно из отсечений (сравнение кадрами по очереди). */
    static boolean backOff, queryOff;
    private static final float GROW = 3F, NEAR = 2F;
    private static final int FRESH = 3;

    private static final class Rec {
        TileReplicator te;
        int query;
        boolean waiting, visible = true, inside;
        long asked = -1, answered = -1, listed = -1, seen;
        final float[] mv = new float[16];
    }

    private static final Map<TileReplicator, Rec> RECS = new HashMap<>();
    private static final List<Rec> FRAME = new ArrayList<>();
    private static long frameOf = -1, swept;
    private static final int[] FREE = new int[256];
    private static int freeN;
    private static boolean staged, failed, capsRead, capsOk;
    private static int program, uMvp, vao, vbo;
    private static final FloatBuffer MV = BufferUtils.createFloatBuffer(16), FB16 = BufferUtils.createFloatBuffer(16);
    private static final float[] PR = new float[16], MVP = new float[16];

    /** Для журнала теста: заходов отрисовщика — нарисовано / за задней стенкой / закрыто блоками; запросов, время. */
    static long dbgShown, dbgBack, dbgCovered, dbgQueries, dbgAnswers, dbgNs;

    /** Сбой общего состояния OpenGL в точке линзы (EmitterLens.gl): запросы выключить. */
    static void off(Throwable t) {
        if (!failed) {
            failed = true;
            RenderDebug.always(null, "machine visibility queries are off until the game restarts (machines are drawn as before): " + t);
        }
    }

    static String status() {
        return !MRConfig.PERFORMANCE.skipHidden ? "skipHidden is off: every machine in view is drawn"
                : failed ? "visibility queries are OFF until the game restarts; the back wall check works" : "back wall check and visibility queries ok";
    }

    private static boolean queriesOk() {
        if (!capsRead) {
            capsRead = true;
            capsOk = GLContext.getCapabilities().OpenGL30;
        }
        return capsOk && !failed;
    }

    /**
     * Заход отрисовщика машины, матрица вида стоит на её модели (px); не в проходе теней. note — основной проход: машина
     * записывается на запрос видимости этого кадра. Ответ: рисовать, за задней стенкой или закрыта блоками.
     */
    static int check(TileReplicator te, float deploy, boolean note) {
        if (!MRConfig.PERFORMANCE.skipHidden) {
            return SHOWN;
        }
        MV.clear();
        GlStateManager.getFloat(GL11.GL_MODELVIEW_MATRIX, MV);
        float tx = MV.get(12), ty = MV.get(13), tz = MV.get(14);
        float cx = -col(0, tx, ty, tz), cy = -col(4, tx, ty, tz), cz = -col(8, tx, ty, tz);
        if (!backOff && deploy < 0 && behind(cx, cy, cz)) {
            dbgBack++;
            return BEHIND_BACK; // запрос такой машине не нужен: вернётся в кадр — свежего ответа нет, нарисуется
        }
        if (!queryOff && queriesOk()) {
            long f = FieldOrder.frame();
            Rec r = RECS.get(te);
            if (note) {
                if (f != frameOf || staged) { // новый кадр или мир в этом кадре рисуют ещё раз
                    answers(); // ответы на запросы прошлого кадра — до первой машины этого: задержка ровно в кадр
                    FRAME.clear();
                    frameOf = f;
                    staged = false;
                }
                if (r == null) {
                    r = new Rec();
                    r.te = te;
                    RECS.put(te, r);
                }
                if (r.listed != f) {
                    r.listed = f;
                    FRAME.add(r);
                }
                r.seen = f;
                MV.rewind();
                MV.get(r.mv);
                r.inside = cx > -GROW - NEAR && cx < 16 + GROW + NEAR && cy > -GROW - NEAR && cy < 32 + GROW + NEAR && cz > -GROW - NEAR && cz < 16 + GROW + NEAR;
            }
            // при развёртывании машина рисуется всегда: её отрисовщик считает кадры смены модели (TileReplicator.deployFrame)
            if (deploy < 0 && r != null && !r.visible && !r.inside && r.answered >= f - FRESH) {
                dbgCovered++;
                return COVERED;
            }
        }
        dbgShown++;
        return SHOWN;
    }

    /** Готовые ответы на запросы машин списка кадра (не готов — подождёт точки линзы или следующего кадра). */
    private static void answers() {
        try {
            for (int i = 0, n = FRAME.size(); i < n; i++) {
                answer(FRAME.get(i));
            }
        } catch (Throwable t) {
            off(t);
        }
    }

    private static void answer(Rec r) {
        if (r.waiting && GL15.glGetQueryObjecti(r.query, GL15.GL_QUERY_RESULT_AVAILABLE) != 0) {
            r.visible = GL15.glGetQueryObjecti(r.query, GL15.GL_QUERY_RESULT) != 0;
            r.answered = r.asked;
            r.waiting = false;
            dbgAnswers++;
        }
    }

    private static float col(int at, float tx, float ty, float tz) {
        float a = MV.get(at), b = MV.get(at + 1), c = MV.get(at + 2);
        return (a * tx + b * ty + c * tz) / (a * a + b * b + c * c);
    }

    /** Камера (px модели) за задней стенкой так, что нутро капсулы закрыто стенкой целиком. */
    private static boolean behind(float cx, float cy, float cz) {
        if (cz < 16.5F) {
            return false;
        }
        float t = (cz - 14.5F) / (cz - 0.5F); // доля пути от камеры до ближних к лицу углов нутра, на которой плоскость стенки
        float xa = cx + (0.5F - cx) * t, xb = cx + (15.5F - cx) * t, ya = cy + (2F - cy) * t, yb = cy + (30F - cy) * t;
        return xa > 0.1F && xa < 15.9F && xb > 0.1F && xb < 15.9F && ya > 0.1F && ya < 31.9F && yb > 0.1F && yb < 31.9F;
    }

    /** Есть ли машины этого кадра, ждущие запроса (точка линзы ещё не пройдена). */
    static boolean waiting() {
        return !FRAME.isEmpty() && frameOf == FieldOrder.frame() && !staged && MRConfig.PERFORMANCE.skipHidden && queriesOk();
    }

    /**
     * Точка линзы кадра: ответы прошлых запросов и новые запросы машинам кадра. Вызывает EmitterLens.gl — он запомнил и
     * вернёт программу, массив вершин, буфер, проверку и запись глубины, отсечение граней; запись цвета возвращается
     * здесь (через GlStateManager: его кэш должен знать о смене). Рисуется в текущий буфер кадра — с его глубиной.
     */
    static void queries() {
        long t0 = System.nanoTime();
        staged = true;
        boolean masked = false;
        try {
            if (program == 0) {
                build();
            }
            FB16.clear();
            GlStateManager.getFloat(GL11.GL_PROJECTION_MATRIX, FB16);
            FB16.get(PR);
            GlStateManager.colorMask(false, false, false, false);
            masked = true;
            GL11.glEnable(GL11.GL_DEPTH_TEST);
            GL11.glDepthFunc(GL11.GL_LEQUAL);
            GL11.glDepthMask(false);
            GL11.glDisable(GL11.GL_CULL_FACE);
            GL20.glUseProgram(program);
            GL30.glBindVertexArray(vao);
            long f = frameOf;
            for (int i = 0, n = FRAME.size(); i < n; i++) {
                Rec r = FRAME.get(i);
                answer(r);
                if (r.inside) {
                    r.visible = true;
                    r.answered = f;
                    continue;
                }
                if (r.waiting) {
                    continue; // прошлый ответ ещё не готов: второй запрос тем же объектом задавать нельзя
                }
                if (r.query == 0) {
                    r.query = freeN > 0 ? FREE[--freeN] : GL15.glGenQueries();
                }
                mul(PR, r.mv, MVP);
                FB16.clear();
                FB16.put(MVP).flip();
                OpenGlHelper.glUniformMatrix4(uMvp, false, FB16);
                GL15.glBeginQuery(GL15.GL_SAMPLES_PASSED, r.query);
                GL11.glDrawArrays(GL11.GL_TRIANGLES, 0, 36);
                GL15.glEndQuery(GL15.GL_SAMPLES_PASSED);
                RenderDebug.drew();
                r.asked = f;
                r.waiting = true;
                dbgQueries++;
            }
            if (f - swept > 1200) {
                sweep(f);
            }
        } catch (Throwable t) {
            failed = true;
            RenderDebug.always(null, "machine visibility queries are off until the game restarts (machines are drawn as before): " + t);
        } finally {
            if (masked) {
                GlStateManager.colorMask(true, true, true, true);
            }
            dbgNs += System.nanoTime() - t0;
        }
    }

    /** Машины, которых давно нет в кадре и нет в мире: запись убрать, объект запроса — в запас. */
    private static void sweep(long f) {
        swept = f;
        for (Iterator<Rec> it = RECS.values().iterator(); it.hasNext(); ) {
            Rec r = it.next();
            if (f - r.seen > 1200 && (r.te.isInvalid() || r.te.getWorld() != net.minecraft.client.Minecraft.getMinecraft().world)) {
                if (r.query != 0 && !r.waiting && freeN < FREE.length) {
                    FREE[freeN++] = r.query; // объект запроса достанется следующей новой машине
                }
                it.remove();
            }
        }
    }

    /** out = a · b (матрицы OpenGL по столбцам). */
    private static void mul(float[] a, float[] b, float[] out) {
        for (int c = 0; c < 4; c++) {
            for (int r = 0; r < 4; r++) {
                out[c * 4 + r] = a[r] * b[c * 4] + a[4 + r] * b[c * 4 + 1] + a[8 + r] * b[c * 4 + 2] + a[12 + r] * b[c * 4 + 3];
            }
        }
    }

    private static final String VS = "#version 120\nattribute vec3 aPos;\nuniform mat4 uMvp;\nvoid main(){\n gl_Position=uMvp*vec4(aPos,1.);\n}\n";
    private static final String FS = "#version 120\nvoid main(){\n gl_FragColor=vec4(1.);\n}\n";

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

    /** Программа коробки и её 12 треугольников (px модели, раздута на GROW). Привязки вернёт EmitterLens.gl. */
    private static void build() {
        int p;
        String variant = "120";
        try {
            p = link(VS, FS);
        } catch (IllegalStateException e) {
            p = link(FieldLens.core(VS, true), FieldLens.core(FS, false));
            variant = "330 core";
        }
        uMvp = GL20.glGetUniformLocation(p, "uMvp");
        float x0 = -GROW, x1 = 16 + GROW, y0 = -GROW, y1 = 32 + GROW, z0 = -GROW, z1 = 16 + GROW;
        float[][] q = {
                {x0, y0, z0, x1, y0, z0, x1, y1, z0, x0, y1, z0}, {x0, y0, z1, x1, y0, z1, x1, y1, z1, x0, y1, z1},
                {x0, y0, z0, x0, y0, z1, x0, y1, z1, x0, y1, z0}, {x1, y0, z0, x1, y0, z1, x1, y1, z1, x1, y1, z0},
                {x0, y0, z0, x1, y0, z0, x1, y0, z1, x0, y0, z1}, {x0, y1, z0, x1, y1, z0, x1, y1, z1, x0, y1, z1}};
        FloatBuffer b = BufferUtils.createFloatBuffer(36 * 3);
        int[] tri = {0, 1, 2, 0, 2, 3};
        for (float[] face : q) {
            for (int k : tri) {
                b.put(face, k * 3, 3);
            }
        }
        b.flip();
        vao = GL30.glGenVertexArrays();
        GL30.glBindVertexArray(vao);
        vbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, b, GL15.GL_STATIC_DRAW);
        GL20.glEnableVertexAttribArray(0);
        GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, 12, 0L);
        program = p;
        RenderDebug.always(null, "machine visibility queries: program built, GLSL " + variant + ", matrix uniform " + uMvp);
    }
}
