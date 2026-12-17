package dlx.matterrebirth.client;

import dlx.matterrebirth.MatterRebirth;
import dlx.matterrebirth.init.MRConfig;
import dlx.matterrebirth.tile.TileReplicator;
import net.minecraft.client.renderer.GlStateManager;
import net.minecraft.util.math.BlockPos;

import java.util.HashMap;
import java.util.Map;

/**
 * Журнал отрисовки (та же настройка debugLog, Антон 22.11: «расширь логирование, чтобы минимизировать ручную
 * проверку»): строки [MR-render x y z tN] в логе игры — что рисуется у клона на каждой стадии, проекторы (режимы,
 * рейка, рывки, лучи сквозь тело), экранчик, раскладка окна, сборка списков и время кадра. Claude проверяет по ним
 * пункты тест-плана. Строка по ключу пишется только при смене текста; всего не больше LINES_PER_SECOND в секунду.
 */
final class RenderDebug {

    private static final int LINES_PER_SECOND = 24;
    private static final Map<String, String> LAST = new HashMap<>();
    private static long second = -1;
    private static int lines, skipped;

    private RenderDebug() {
    }

    static boolean on() {
        return MRConfig.DEBUG.debugLog;
    }

    /** Строка по ключу key (у каждой машины свой): только если текст сменился. */
    static void state(TileReplicator te, String key, String text) {
        if (!on()) {
            return;
        }
        String k = where(te) + "|" + key;
        if (text.equals(LAST.get(k))) {
            return;
        }
        LAST.put(k, text);
        line(te, key + ": " + text);
    }

    /** Строка события (всегда, в пределах частоты). te может быть null — общая строка без координат. */
    static void event(TileReplicator te, String text) {
        if (on()) {
            line(te, text);
        }
    }

    /**
     * Время отрисовки (процессор, без ожидания видеокарты): what — "solid" (клон, проекторы, экранчик, подсветка) или
     * "beams"; раз в 5 с — среднее и худшее на машину за кадр.
     */
    static void time(String what, long nanos) {
        Perf q = PERF.get(what);
        if (q == null) {
            PERF.put(what, q = new Perf());
        }
        long now = System.currentTimeMillis();
        if (q.start == 0) {
            q.start = now;
        }
        q.n++;
        q.sum += nanos;
        q.max = Math.max(q.max, nanos);
        if (now - q.start >= 5000) {
            line(null, String.format("time %s: %d draws in %.1f s, avg %.3f ms, worst %.3f ms per machine, %d fps",
                    what, q.n, (now - q.start) / 1000F, q.sum / 1e6 / q.n, q.max / 1e6, fps));
            q.start = now;
            q.n = 0;
            q.sum = 0;
            q.max = 0;
        }
    }

    private static final class Perf {
        long start, sum, max;
        int n;
    }

    private static final Map<String, Perf> PERF = new HashMap<>();

    /** Кадров в секунду (Minecraft.getDebugFPS, ставит RenderReplicator): пишется в строках time. */
    static int fps;

    // --- вызовы отрисовки по источникам (Антон 23.11: «расширение логирования поможет максимально точно выявлять
    // проблемные места»): с Actinium каждый список отображения — отдельный вызов, их число и есть главная цена машины ---

    /** Источники вызовов: готовые слои, слои под мышцами, волна, светодиоды, кромка, изнанка, объём, органы, проекторы. */
    static final int LAYERS = 0, UNDER = 1, WAVE = 2, LEDS = 3, GLOW = 4, CUT = 5, INNER = 6, ORGANS = 7, PROJ = 8;
    private static final String[] SRC = {"layers", "under", "wave", "leds", "glow", "inside cut", "inner", "organs", "projectors"};
    private static int src;
    private static final int[] CALLS = new int[SRC.length];

    /** Сменить источник вызовов; вернуть прежний (восстановить им же). */
    static int src(int s) {
        int prev = src;
        src = s;
        return prev;
    }

    /** Вызов списка отображения со счётом по источнику (счёт — всегда: одно сложение, журнал читает его при debugLog). */
    static void list(int id) {
        CALLS[src]++;
        SRC_SUM[src]++;
        dbgLists++;
        GlStateManager.callList(id);
    }

    /**
     * 5н-Т: вызовы отрисовки с начала игры — списки отображения и прямые (tess.draw, glDrawArrays, glDrawElements) в
     * отрисовке машины. С шейдерпаком цена кадра при десятках машин идёт от их числа: тест делит время части на вызовы.
     */
    static long dbgLists, dbgDraws;

    /** Прямой вызов отрисовки сделан (зовётся сразу после него). */
    static void drew() {
        dbgDraws++;
    }

    /** Диапазон ключей сетки проявления нарисован одним прямым вызовом (RevealMesh.draw): счёт по источнику, как у списков. */
    static void drewRange() {
        CALLS[src]++;
        SRC_SUM[src]++;
        dbgDraws++;
    }

    /** Вызовы клона по источникам с начала игры (списки и диапазоны сеток; оба прохода): для строки теста нагрузки. */
    static final long[] SRC_SUM = new long[9];

    /** Источники вызовов клона с отметки since, на кадр: «layers 12.0, leds 30.5, …». */
    static String srcLine(long[] since, double frames) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < SRC.length; i++) {
            long d = SRC_SUM[i] - since[i];
            if (d > 0) {
                b.append(b.length() > 0 ? ", " : "").append(SRC[i]).append(' ').append(String.format(java.util.Locale.ROOT, "%.1f", d / frames));
            }
        }
        return b.length() > 0 ? b.toString() : "none";
    }

    /** Начало кадра машины: счёт с нуля. */
    static void beginCalls() {
        java.util.Arrays.fill(CALLS, 0);
        src = LAYERS;
    }

    private static final class Calls {
        long start;
        int frames, worst;
        final long[] sum = new long[SRC.length];
        String at = "";
    }

    private static final Map<String, Calls> CALLS_BY = new HashMap<>();

    /**
     * Конец кадра машины: вызовы этого кадра в сумму машины; раз в 5 с — строка «calls per frame»: среднее по
     * источникам и худший кадр, what — стадия и доля роста в худшем кадре.
     */
    static void endCalls(TileReplicator te, String what) {
        if (!on()) {
            return;
        }
        String k = where(te);
        Calls c = CALLS_BY.get(k);
        if (c == null) {
            CALLS_BY.put(k, c = new Calls());
        }
        long now = System.currentTimeMillis();
        if (c.start == 0) {
            c.start = now;
        }
        int total = 0;
        for (int i = 0; i < SRC.length; i++) {
            c.sum[i] += CALLS[i];
            total += CALLS[i];
        }
        c.frames++;
        if (total >= c.worst) {
            c.worst = total;
            c.at = what;
        }
        if (now - c.start >= 5000) {
            long all = 0;
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < SRC.length; i++) {
                all += c.sum[i];
                if (c.sum[i] > 0) {
                    b.append(b.length() > 0 ? ", " : "").append(SRC[i]).append(' ').append(String.format("%.1f", c.sum[i] / (float) c.frames));
                }
            }
            line(te, String.format("calls per frame: avg %.1f (%s), worst %d at %s, %d frames", all / (float) c.frames,
                    b.length() > 0 ? b : "none", c.worst, c.at, c.frames));
            CALLS_BY.remove(k);
        }
    }

    /** Важная строка (итог стадии, калибровка): всегда, мимо ограничения частоты. */
    /**
     * Сколько времени заняла сама запись строк журнала (12.12: долгий кадр клона совпадал по тику со строкой журнала —
     * запись в файл идёт в потоке отрисовки и попадает в замер кадра как работа мода).
     */
    static long writeNs;

    /** Идёт окно замера теста (/mrtest load): журнал отладки на это время выключен, но строки must пишутся. */
    static boolean testWindow;

    /**
     * Строка, которую нельзя потерять в окне замера: сверка быстрых путей, сбой своего буфера, сторож долгих кадров.
     * Прогон 57: сверки проекторов и строка сторожа попали в окно замера и не записались (always молчит без debugLog).
     */
    static void must(TileReplicator te, String text) {
        if (on() || testWindow) {
            put(te, text);
        }
    }

    static void always(TileReplicator te, String text) {
        if (on()) {
            put(te, text);
        }
    }

    private static void put(TileReplicator te, String text) {
        long t = te != null && te.getWorld() != null ? te.getWorld().getTotalWorldTime() : -1;
        long w0 = System.nanoTime();
        write("[MR-render " + where(te) + (t >= 0 ? " t" + t : "") + "] " + text);
        writeNs += System.nanoTime() - w0;
    }

    /** Перезагрузка ресурсов (F3+T): прежние строки по ключам — снова, чтобы было видно, что всё пересобралось. */
    static void reset() {
        LAST.clear();
    }

    private static void line(TileReplicator te, String text) {
        long now = System.currentTimeMillis() / 1000;
        if (now != second) {
            if (skipped > 0) {
                write("[MR-render] ... " + skipped + " more lines in that second skipped");
            }
            second = now;
            lines = 0;
            skipped = 0;
        }
        if (++lines > LINES_PER_SECOND) {
            skipped++;
            return;
        }
        long t = te != null && te.getWorld() != null ? te.getWorld().getTotalWorldTime() : -1;
        long w0 = System.nanoTime();
        write("[MR-render " + where(te) + (t >= 0 ? " t" + t : "") + "] " + text);
        writeNs += System.nanoTime() - w0;
    }

    /**
     * Строки пишет отдельный поток (12.12, прогон 11: запись одной строки в файл журнала заняла 10,1 мс в потоке
     * отрисовки — отладочный журнал сам давал «долгий кадр клона»). Порядок строк сохраняется: очередь и один поток.
     */
    private static final java.util.concurrent.LinkedBlockingQueue<String> QUEUE = new java.util.concurrent.LinkedBlockingQueue<>();
    private static Thread writer;

    private static void write(String text) {
        long w0 = System.nanoTime();
        if (writer == null) {
            writer = new Thread(() -> {
                while (true) {
                    try {
                        MatterRebirth.LOG.info(QUEUE.take());
                    } catch (InterruptedException e) {
                        return;
                    } catch (RuntimeException e) {
                        // строка журнала не стоит падения потока
                    }
                }
            }, "Matter Rebirth journal");
            writer.setDaemon(true);
            writer.start();
        }
        QUEUE.offer(text);
        writeNs += System.nanoTime() - w0;
    }

    private static String where(TileReplicator te) {
        if (te == null) {
            return "-";
        }
        BlockPos p = te.getPos();
        return p.getX() + " " + p.getY() + " " + p.getZ();
    }
}
