package dlx.matterrebirth.client;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.LockSupport;

/**
 * 5н-Т, оптимизация поля удержания: расчёт по вершинам оболочки (цвета, смещения, цвета граней) — участками на
 * нескольких ядрах. Вершины друг от друга не зависят, результат тот же до бита, что на одном потоке.
 *
 * Поток отрисовки отдаёт работу из n участков и сам же их берёт; помощники разбирают остальные. После работы помощник
 * ещё SPIN_NS ждёт следующую в цикле, не засыпая: поля машин рисуются подряд, а пробуждение потока стоит десятки
 * микросекунд — столько же, сколько сама работа по одной машине. Дальше он спит и ядро не занимает. У каждой работы свои
 * счётчики участков (Work): помощник, опоздавший к прошлой работе, в новую по старым данным не попадёт. Любой сбой
 * помощника — расчёт навсегда уходит на один поток (как было до этого класса).
 */
final class FieldPar {

    private FieldPar() {
    }

    /** Работа по участку номер c из n. */
    interface Job {
        void run(int c, int n);
    }

    private static final class Work {
        final Job job;
        final int n;
        final AtomicInteger next = new AtomicInteger(), done = new AtomicInteger();

        Work(Job job, int n) {
            this.job = job;
            this.n = n;
        }
    }

    /** Помощников заведено: половина логических ядер без одного, не больше 15. В работе из них — первые limit. */
    static final int HELPERS = Math.max(0, Math.min(15, Runtime.getRuntime().availableProcessors() / 2 - 1));
    /**
     * Сколько помощников берут работу (поток отрисовки — ещё один): 7 — для работ, где машина делится на участки
     * (частицы, расчёт поля по одной машине). Остальные заведены и спят; пачка полей кадра (HoldField.batch), где поток
     * берёт машину целиком, на время своей раздачи пускает всех: прогон 59 — на 11–14 % быстрее, чем на 8 потоках.
     */
    static final int LIMIT_DEFAULT = 7;
    static volatile int limit = LIMIT_DEFAULT;
    /** Выключатель для замера «один поток / несколько» (/mrtest load). */
    static volatile boolean enabled = true;
    private static final long SPIN_NS = 300000;

    private static final class Helper extends Thread {
        volatile boolean parked;
        final int id;

        Helper(int i) {
            super("Matter Rebirth field " + (i + 1));
            id = i;
            setDaemon(true);
        }

        @Override
        public void run() {
            Work seen = null;
            long since = System.nanoTime();
            int spins = 0;
            while (true) {
                Work w = work;
                if (w == seen || w == null) {
                    seen = w;
                    if ((++spins & 63) == 0 && System.nanoTime() - since > SPIN_NS) {
                        parked = true;
                        if (work == seen) { // работу могли выложить между проверкой и флажком — тогда не спать
                            LockSupport.park(this);
                        }
                        parked = false;
                        since = System.nanoTime();
                    } else {
                        spinWait();
                    }
                    continue;
                }
                seen = w;
                if (id < limit) {
                    take(w, true);
                }
                since = System.nanoTime();
            }
        }
    }

    /**
     * Пауза в цикле ожидания: Thread.onSpinWait (Java 9+; игра идёт на новой Java) — ядро в цикле не греется и не мешает
     * соседнему потоку того же ядра. Мод собирается под Java 8, где этого метода нет, поэтому он ищется при загрузке
     * класса; не нашёлся — пустой шаг (чтения volatile в цикле есть).
     */
    private static final java.lang.invoke.MethodHandle SPIN = spinHandle();

    private static java.lang.invoke.MethodHandle spinHandle() {
        try {
            return java.lang.invoke.MethodHandles.publicLookup().findStatic(Thread.class, "onSpinWait", java.lang.invoke.MethodType.methodType(void.class));
        } catch (Throwable t) {
            return null;
        }
    }

    private static void spinWait() {
        if (SPIN != null) {
            try {
                SPIN.invokeExact();
            } catch (Throwable t) {
                // пауза необязательна
            }
        }
    }

    private static Helper[] helpers;
    private static volatile boolean failed;
    private static volatile Work work;

    static boolean on() {
        return enabled && !failed && HELPERS > 0;
    }

    /** Сколько потоков считает работу (с потоком отрисовки). */
    static int threads() {
        return on() ? Math.min(HELPERS, Math.max(1, limit)) + 1 : 1;
    }

    private static void take(Work w, boolean helper) {
        for (int c; (c = w.next.getAndIncrement()) < w.n; ) {
            try {
                w.job.run(c, w.n);
            } catch (Throwable t) {
                if (!failed) {
                    failed = true;
                    warn(t);
                }
                if (!helper) {
                    w.done.incrementAndGet();
                    throw t;
                }
            }
            w.done.incrementAndGet();
        }
    }

    private static void warn(Throwable t) {
        dlx.matterrebirth.MatterRebirth.LOG.warn("holding field: computing on several threads failed, one thread from now on: {}", t.toString());
    }

    /** Выполнить работу из n участков; возвращается, когда все участки сделаны. Только из потока отрисовки. */
    static void run(Job j, int n) {
        run(j, n, true);
    }

    /** То же; par = false — участки подряд в потоке отрисовки (прогрев нового пути кода, см. HoldField.warmed). */
    static void run(Job j, int n, boolean par) {
        if (n < 2 || !par || !on()) {
            for (int c = 0; c < n; c++) {
                j.run(c, n);
            }
            return;
        }
        if (helpers == null) {
            Helper[] h = new Helper[HELPERS];
            for (int i = 0; i < h.length; i++) {
                h[i] = new Helper(i);
                h[i].start();
            }
            helpers = h;
        }
        Work w = new Work(j, n);
        work = w;
        int lim = limit;
        for (Helper h : helpers) {
            if (h.id < lim && h.parked) {
                LockSupport.unpark(h);
            }
        }
        try {
            take(w, false);
        } finally {
            while (w.done.get() < n) { // участки, взятые помощниками, досчитываются (микросекунды)
                spinWait();
            }
            work = null;
        }
    }
}
