package dlx.matterrebirth.client;

import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 5н-Т (17.12, оптимизация 11): поля с кромкой всех машин кадра — одной пачкой. Раньше каждая машина считалась по
 * очереди, её вершины делились на участки между потоками (FieldPar), и так четыре раза на машину: цвета вершин, полоса
 * кромки, счёт видимых граней, запись в буфер. Полоса кромки лежит на немногих участках подряд, поэтому её почти целиком
 * считал один поток, а остальные ждали (прогон 57: 23 машины — 3 мс расчёта, хотя по сумме работы на 8 потоков выходит
 * вдвое меньше). Здесь поток берёт машину целиком: цвета вершин (FieldShell.shade), сдвиг модели, полоса кромки
 * (bandsCut), запись видимых граней и полосы в общий запас вершин — в свои массивы, по своим уровням разреза. Машин много,
 * все потоки заняты до конца.
 *
 * Числа и их порядок те же, что у расчёта одной машины (сверка вне игры BatchCmp и в /mrtest load). Класс не знает об
 * игре: только оболочка, числа вида и запас.
 */
final class FieldBatch implements FieldPar.Job {
    /** Столько вершин полосы кромки помещается в массивы потока (в замерах полоса не длиннее 38 тыс. вершин). */
    static final int EDGE_CAP = 64000;

    /** Машина пачки: что считать и что вышло. */
    static final class Task {
        FieldShell shell;
        FieldShell.Look k;
        float camX, camY, camZ;
        boolean wave;
        int passes;
        /** Чьё это поле, куда отдать вершины и чья машина — для того, кто раздаёт пачку (расчёту не нужны). */
        Object of, to, tag;
        /** Итог: посчитано; видимых вершин оболочки; переписано вершин модели; место в запасе (вершин), вершин граней и полосы. */
        boolean ok, noRoom;
        int seen, moved, base, body, edge;
        Throwable error;
    }

    /** Массивы одного потока под одну оболочку: то же, что у оболочки на все машины держит HoldField.Mesh. */
    private static final class Scratch {
        final FieldShell shell;
        final int[] vcol, vglow, qcol, ec;
        final float[] sd, disp, had, at, ep;
        final FieldShell.Cut cut = new FieldShell.Cut();
        boolean moved;
        long used;

        Scratch(FieldShell s) {
            shell = s;
            int nv = s.nv;
            vcol = new int[nv];
            vglow = new int[nv];
            qcol = new int[s.quads.length];
            sd = new float[nv];
            disp = new float[nv];
            had = new float[nv];
            at = s.pos.clone();
            ep = new float[EDGE_CAP * 3];
            ec = new int[EDGE_CAP];
        }
    }

    private static final ThreadLocal<Scratch[]> LOCAL = new ThreadLocal<Scratch[]>() {
        @Override
        protected Scratch[] initialValue() {
            return new Scratch[3];
        }
    };
    private static final AtomicInteger CLOCK = new AtomicInteger();

    private static Scratch scratch(FieldShell s) {
        Scratch[] a = LOCAL.get();
        int pick = 0;
        for (int i = 0; i < a.length; i++) {
            if (a[i] != null && a[i].shell == s) {
                a[i].used = CLOCK.incrementAndGet();
                return a[i];
            }
            if (a[i] == null || a[pick] != null && a[i].used < a[pick].used) {
                pick = i;
            }
        }
        // оболочек немного (обычная, тонкие руки, поза погибшего); прежние (после F3+T) вытесняются
        Scratch sc = a[pick] = new Scratch(s);
        sc.used = CLOCK.incrementAndGet();
        return sc;
    }

    Task[] tasks = new Task[0];
    /** Запас вершин (по 4 числа на вершину), сколько вершин в нём помещается и где свободное место. */
    IntBuffer stage;
    int cap;
    final AtomicInteger next = new AtomicInteger();

    Task task(int i) {
        if (i >= tasks.length) {
            tasks = java.util.Arrays.copyOf(tasks, Math.max(16, i * 2));
        }
        if (tasks[i] == null) {
            tasks[i] = new Task();
        }
        return tasks[i];
    }

    @Override
    public void run(int c, int n) {
        Task t = tasks[c];
        t.ok = false;
        t.noRoom = false;
        t.error = null;
        try {
            compute(t, stage, next, cap);
        } catch (Throwable e) { // машину досчитает прежний путь, пачку решает выключить тот, кто её раздал
            t.ok = false;
            t.error = e;
        }
    }

    /** В ответе moveAt: есть сдвинутые вершины (остальные биты — сколько вершин переписано). */
    static final int ANY = 1 << 30;

    /**
     * Модель потока приводится к смещениям этой машины (wave) или к спокойной: at = место + нормаль · смещение. Пишутся
     * только вершины, у которых смещение не то, что уже лежит (had). То же, что HoldField.Mesh.moveRange, без мест по граням.
     */
    static int moveAt(FieldShell s, boolean wave, float[] disp, float[] had, float[] at) {
        float[] p = s.pos, nr = s.nor;
        int n = 0;
        boolean any = false;
        for (int i = 0, nv = s.nv; i < nv; i++) {
            float h = wave ? disp[i] : 0;
            any |= h != 0;
            if (h == had[i]) {
                continue;
            }
            had[i] = h;
            int o = i * 3;
            at[o] = p[o] + nr[o] * h;
            at[o + 1] = p[o + 1] + nr[o + 1] * h;
            at[o + 2] = p[o + 2] + nr[o + 2] * h;
            n++;
        }
        return n | (any ? ANY : 0);
    }

    /**
     * Одна машина целиком в потоке, который её взял. Поле — с кромкой (формирование, срыв, отпускание, волны деструктора).
     * Числа линзы не считаются (k.lens на время расчёта снят): машины, которым в кадре досталась линза, в пачку не идут.
     * Вершины — в stage с места, взятого из next: видимые грани, за ними полоса кромки. Не посчитано (ok = false), если
     * полоса не поместилась в массивы потока или машина — в запас.
     */
    static void compute(Task t, IntBuffer stage, AtomicInteger next, int cap) {
        FieldShell s = t.shell;
        FieldShell.Look k = t.k;
        Scratch sc = scratch(s);
        float[] kDisp = k.disp, kLens = k.lens;
        k.disp = t.wave ? sc.disp : null;
        k.lens = null;
        try {
            t.seen = s.shade(k, t.camX, t.camY, t.camZ, sc.vcol, sc.sd, sc.vglow, 0, s.nv);
        } finally {
            k.disp = kDisp;
            k.lens = kLens;
        }
        t.moved = 0;
        if (t.wave || sc.moved) {
            int r = moveAt(s, t.wave, sc.disp, sc.had, sc.at);
            t.moved = r & (ANY - 1);
            sc.moved = (r & ANY) != 0;
        }
        float w = 0.12F + k.soft * 0.5F;
        FieldShell.Cut cut = sc.cut;
        FieldShell.cutBegin(cut, w, k.stripe, k.time, k.band, t.passes);
        int nq = s.quads.length / 4;
        int edge = s.bandsCut(sc.at, sc.sd, sc.vcol, sc.vglow, sc.qcol, sc.ep, sc.ec, w, k.stripe, k.band, t.passes, 0, nq, 0, sc.ec.length,
                cut.pa, cut.pb, cut.pc, cut);
        if (edge < 0) {
            return;
        }
        int body = FieldShell.litQuads(sc.qcol, 0, nq) * 4, total = body + edge;
        int base = next.getAndAdd(total);
        if (base < 0 || base + total > cap) {
            t.noRoom = true;
            return;
        }
        s.packBody(sc.at, sc.qcol, 0, nq, stage, base);
        FieldShell.packEdge(sc.ep, sc.ec, 0, edge, stage, base + body);
        t.base = base;
        t.body = body;
        t.edge = edge;
        t.ok = true;
    }
}
