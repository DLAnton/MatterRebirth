package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.lwjgl.opengl.ContextCapabilities;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL33;
import org.lwjgl.opengl.GLContext;

/**
 * TODO(релиз): ОТЛАДКА — убрать перед выпуском вместе с HudTest.
 * Замер времени кадра HUD шлема для /mrhud (проход оптимизации после 6д-3, шаг 4г). Для каждой части — время процессора
 * (System.nanoTime вокруг отрисовки) и, где есть таймер OpenGL 3.3, время видеокарты (запрос GL_TIME_ELAPSED, результат
 * читается кадром-двумя позже, без ожидания). Пока /mrhud не идёт, замер выключен и ничего не стоит.
 */
@SideOnly(Side.CLIENT)
final class HudPerf {

    static final int HUD = 0;
    static final int ALERTS = 1;
    static final int SCREEN = 2;
    /** Внутри SCREEN: размытие мира. */
    static final int BLUR = 3;
    /** Внутри SCREEN: сборка списка карточек. */
    static final int CARDS = 4;
    /** Внутри SCREEN: карточки списка (без подписей групп и нити). */
    static final int LIST = 5;
    /** Внутри SCREEN: панель справа (сводка или сведения). */
    static final int PANEL = 6;
    /** Строки текста — во всех частях; в отчёте сумма за кадр. */
    static final int TEXT = 7;
    static final String[] NAMES = {"hud", "alerts", "screen", "blur", "cards", "list", "panel", "text"};
    /** Части внутри других: без таймера видеокарты (запросы не вкладываются). */
    private static final boolean[] NESTED = {false, false, false, true, true, true, true, true};
    private static final int N = NAMES.length;
    private static final int POOL = 4;

    static boolean on;

    // окно (от снимка до снимка) и весь прогон: сумма, максимум, число кадров — процессор и видеокарта, мкс
    private static final long[] cpuSum = new long[N], cpuMax = new long[N], gpuSum = new long[N], gpuMax = new long[N];
    private static final int[] cpuN = new int[N], gpuN = new int[N];
    private static final long[] runCpuSum = new long[N], runCpuMax = new long[N], runGpuSum = new long[N], runGpuMax = new long[N];
    private static final int[] runCpuN = new int[N], runGpuN = new int[N];
    private static final String[] runWorst = new String[N];
    private static final long[] t0 = new long[N];
    private static long frameSum, frameMax, lastFrame;
    private static int frames;

    // таймер видеокарты: по кольцу запросов на часть, только для частей верхнего уровня (запросы не вкладываются)
    private static Boolean gpuOk;
    private static int[][] queries;
    private static final int[] qHead = new int[N], qTail = new int[N];
    private static int gpuActive = -1;

    private HudPerf() {
    }

    static void reset() {
        java.util.Arrays.fill(cpuSum, 0);
        java.util.Arrays.fill(cpuMax, 0);
        java.util.Arrays.fill(gpuSum, 0);
        java.util.Arrays.fill(gpuMax, 0);
        java.util.Arrays.fill(cpuN, 0);
        java.util.Arrays.fill(gpuN, 0);
        frameSum = frameMax = 0;
        frames = 0;
    }

    static void startRun() {
        reset();
        java.util.Arrays.fill(runCpuSum, 0);
        java.util.Arrays.fill(runCpuMax, 0);
        java.util.Arrays.fill(runGpuSum, 0);
        java.util.Arrays.fill(runGpuMax, 0);
        java.util.Arrays.fill(runCpuN, 0);
        java.util.Arrays.fill(runGpuN, 0);
        java.util.Arrays.fill(runWorst, "");
        lastFrame = 0;
        on = true;
    }

    /** Начало кадра (RenderTickEvent START): промежуток между кадрами целиком. */
    static void frame() {
        if (!on) {
            return;
        }
        long now = System.nanoTime();
        if (lastFrame != 0) {
            long us = (now - lastFrame) / 1000;
            frameSum += us;
            frameMax = Math.max(frameMax, us);
            frames++;
        }
        lastFrame = now;
        for (int p = 0; p < N; p++) {
            collect(p, false);
        }
    }

    static void begin(int part) {
        if (!on) {
            return;
        }
        t0[part] = System.nanoTime();
        if (gpuActive < 0 && !NESTED[part] && gpu() && qHead[part] - qTail[part] < POOL) {
            try {
                GL15.glBeginQuery(GL33.GL_TIME_ELAPSED, queries[part][qHead[part] % POOL]);
                gpuActive = part;
            } catch (Throwable e) {
                gpuOff(e);
            }
        }
    }

    static void end(int part) {
        if (!on) {
            return;
        }
        long us = (System.nanoTime() - t0[part]) / 1000;
        cpuSum[part] += us;
        cpuMax[part] = Math.max(cpuMax[part], us);
        cpuN[part]++;
        if (gpuActive == part) {
            gpuActive = -1;
            try {
                GL15.glEndQuery(GL33.GL_TIME_ELAPSED);
                qHead[part]++;
            } catch (Throwable e) {
                gpuOff(e);
            }
        }
    }

    private static boolean gpu() {
        if (gpuOk == null) {
            try {
                ContextCapabilities c = GLContext.getCapabilities();
                gpuOk = c.OpenGL33;
                if (gpuOk) {
                    int[][] q = new int[N][POOL];
                    for (int p = 0; p < N; p++) {
                        for (int i = 0; i < POOL; i++) {
                            q[p][i] = GL15.glGenQueries();
                        }
                    }
                    queries = q;
                }
            } catch (Throwable e) {
                gpuOff(e);
            }
            MatterRebirth.LOG.info("[MR-hud] perf: GPU timer {}", gpuOk ? "on" : "off (CPU time only)");
        }
        return gpuOk;
    }

    /** Таймер видеокарты недоступен (нет функции в этой сборке LWJGL и т. п.) — дальше только время процессора. */
    private static void gpuOff(Throwable e) {
        gpuOk = false;
        queries = null;
        MatterRebirth.LOG.info("[MR-hud] perf: GPU timer unavailable, CPU time only ({})", e.toString());
    }

    /** Забрать готовые результаты видеокарты; wait — дождаться всех (перед отчётом). */
    private static void collect(int p, boolean wait) {
        if (queries == null) {
            return;
        }
        try {
            while (qTail[p] < qHead[p]) {
                int id = queries[p][qTail[p] % POOL];
                if (!wait && GL15.glGetQueryObjecti(id, GL15.GL_QUERY_RESULT_AVAILABLE) == 0) {
                    return;
                }
                long us = GL33.glGetQueryObjectui64(id, GL15.GL_QUERY_RESULT) / 1000;
                gpuSum[p] += us;
                gpuMax[p] = Math.max(gpuMax[p], us);
                gpuN[p]++;
                qTail[p]++;
            }
        } catch (Throwable e) {
            gpuOff(e);
        }
    }

    /** Начать окно заново, не засчитывая прошедшее (перед замером в покое). */
    static void discard() {
        for (int p = 0; p < N; p++) {
            collect(p, true);
        }
        reset();
    }

    /** Строка отчёта за окно (с прошлого снимка) и сброс окна; окно идёт и в итог прогона. */
    static String window(String name) {
        StringBuilder s = new StringBuilder();
        for (int p = 0; p < N; p++) {
            collect(p, true);
            if (cpuN[p] == 0) {
                continue;
            }
            if (p == TEXT) { // сотни строк в кадр: сумма за кадр, не за строку
                s.append("text ").append(frames > 0 ? ms(cpuSum[p] / frames) : "-").append(" per frame, ").append(cpuN[p] / Math.max(1, frames))
                        .append(" strings per frame, ");
                runCpuSum[p] += cpuSum[p];
                runCpuN[p] += frames;
                continue;
            }
            s.append(NAMES[p]).append(' ').append(ms(cpuSum[p] / cpuN[p])).append('/').append(ms(cpuMax[p]));
            if (gpuN[p] > 0) {
                s.append(" gpu ").append(ms(gpuSum[p] / gpuN[p])).append('/').append(ms(gpuMax[p]));
            }
            s.append(" ×").append(cpuN[p]).append(", ");
            runCpuSum[p] += cpuSum[p];
            runCpuN[p] += cpuN[p];
            runGpuSum[p] += gpuSum[p];
            runGpuN[p] += gpuN[p];
            if (cpuMax[p] > runCpuMax[p]) {
                runCpuMax[p] = cpuMax[p];
                runWorst[p] = name;
            }
            runGpuMax[p] = Math.max(runGpuMax[p], gpuMax[p]);
        }
        if (frames > 0) {
            s.append("frame ").append(ms(frameSum / frames)).append('/').append(ms(frameMax));
        }
        reset();
        return s.toString();
    }

    /** Итог прогона по частям: среднее/худшее процессора и видеокарты, где был худший кадр. */
    static String total() {
        on = false;
        StringBuilder s = new StringBuilder();
        for (int p = 0; p < N; p++) {
            if (runCpuN[p] == 0) {
                continue;
            }
            if (p == TEXT) {
                s.append("text ").append(ms(runCpuSum[p] / runCpuN[p])).append(" per frame; ");
                continue;
            }
            s.append(NAMES[p]).append(" cpu ").append(ms(runCpuSum[p] / runCpuN[p])).append(" avg, ").append(ms(runCpuMax[p]))
                    .append(" worst (").append(runWorst[p]).append(')');
            if (runGpuN[p] > 0) {
                s.append(", gpu ").append(ms(runGpuSum[p] / runGpuN[p])).append(" avg, ").append(ms(runGpuMax[p])).append(" worst");
            }
            s.append(", ").append(runCpuN[p]).append(" frames; ");
        }
        return s.toString();
    }

    private static String ms(long us) {
        return String.format(java.util.Locale.ROOT, "%.2f", us / 1000.0);
    }
}
